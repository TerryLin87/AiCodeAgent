package com.zlh.aiagent;

import com.zlh.aiagent.config.CodeIndexConfig;
import com.zlh.aiagent.data.ParseResult;
import com.zlh.aiagent.data.code.CallRelation;
import com.zlh.aiagent.data.code.CodeSegment;
import com.zlh.aiagent.data.code.FilePath;
import com.zlh.aiagent.data.common.ProjectInfo;
import com.zlh.aiagent.data.common.Segment;
import com.zlh.aiagent.service.code.CallRelationService;
import com.zlh.aiagent.service.code.JavaCodeParser;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.filter.Filter;
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder;
import dev.langchain4j.store.embedding.milvus.v2.MilvusV2EmbeddingStore;
import io.milvus.param.collection.FlushParam;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.service.utility.request.FlushReq;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

@Slf4j
@Component
// 建索引是一次性运维动作：默认不激活（run 方法体也保持注释），需要时打开 codebase.index-on-startup 并解除注释
@ConditionalOnProperty(name = "codebase.index-on-startup", havingValue = "true")
public class MainRunner implements CommandLineRunner {

    //region 依赖注入

    @Autowired
    private CodeIndexConfig indexConfig;

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    @Qualifier("milvusEmbeddingStore")
    private MilvusV2EmbeddingStore embeddingStore;

    @Autowired(required = false)
    private JavaCodeParser javaCodeParser;

    @Autowired
    private MilvusClientV2 milvusClient;

    @Autowired
    private CallRelationService callRelationService;

    //endregion

    //region 主入口

    @Override
    public void run(String... args) {
        // 原有逻辑保持注释状态，需要索引时打开

//        log.info("========== 开始构建代码知识库 ==========");
//
//        List<ProjectInfo> projectsToUpdate = collectProjects();
//        if (projectsToUpdate.isEmpty()) {
//            log.warn("没有找到任何项目配置");
//            return;
//        }
//
//        for (ProjectInfo project : projectsToUpdate) {
//            updateProject(project);
//        }
//        log.info("========== 所有项目处理完成 ==========");
    }

    //endregion

    //region 项目收集

    /**
     * 收集所有需要更新的项目。
     */
    private List<ProjectInfo> collectProjects() {
        List<ProjectInfo> projects = new ArrayList<>();

        // 1. 基础项目（framework）
        String basePath = indexConfig.getSubProjectsPath();
        if (basePath != null && !basePath.isBlank()) {
            projects.add(new ProjectInfo("democode", basePath));
        }

        // 2. 单独配置的子项目列表
        List<Map<String, String>> subProjectPaths = indexConfig.getSubProjectPaths();
        if (subProjectPaths != null && !subProjectPaths.isEmpty()) {
            for (Map<String, String> subProject : subProjectPaths) {
                String projectName = subProject.get("pname");
                String projectPath = subProject.get("path");
                if (projectName != null && projectPath != null) {
                    projects.add(new ProjectInfo(projectName, projectPath));
                }
            }
        }

        return projects;
    }

    //endregion

    //region 单项目更新

    /**
     * 更新单个项目：扫描 → 删旧数据 → 插新数据 → 加载调用关系。
     */
    private void updateProject(ProjectInfo project) {
        log.info("========================================");
        log.info("开始处理项目: {} ({})", project.getName(), project.getPath());
        log.info("========================================");

        try {
            // 1. 扫描项目（返回通用 ParseResult）
            ParseResult scanResult = scanProjectWithRelations(project.getPath(), project.getName());

            if (CollectionUtils.isEmpty(scanResult.getSegments())) {
                log.warn("项目 {} 没有找到任何代码片段", project.getName());
                return;
            }

            // 2. 删除该项目的所有旧数据
            deleteProjectData(project.getName());

            // 3. 插入新数据（强转成 List<CodeSegment>，因为 insertProjectData 需要 CodeSegment 特有字段）
            List<CodeSegment> codeSegments = scanResult.getSegments().stream()
                    .filter(s -> s instanceof CodeSegment)
                    .map(s -> (CodeSegment) s)
                    .toList();
            insertProjectData(codeSegments);

            // 4. 插入调用关系到调用关系服务（通用关系 → CallRelationService 内部过滤）
            if (!scanResult.getRelations().isEmpty()) {
                callRelationService.addRelations(scanResult.getRelations());
                log.info("项目 {} 的 {} 条调用关系已加载",
                        project.getName(), scanResult.getRelations().size());
            }

            log.info("项目 {} 更新完成，共 {} 个代码片段",
                    project.getName(), codeSegments.size());

        } catch (Exception e) {
            log.error("更新项目 {} 失败", project.getName(), e);
        }
    }

    //endregion

    //region 项目扫描

    /**
     * 扫描项目，获取所有代码片段 + 调用关系。
     *
     * <p>返回通用 {@link ParseResult}（segments / relations 都是通用接口）。
     */
    private ParseResult scanProjectWithRelations(String projectPath, String projectName) throws IOException {
        Path startPath = Paths.get(projectPath);

        if (!Files.exists(startPath)) {
            log.warn("项目路径不存在: {}", projectPath);
            return ParseResult.builder()
                    .segments(List.of())
                    .relations(List.of())
                    .domain("code")
                    .success(false)
                    .errorMessage("项目路径不存在: " + projectPath)
                    .build();
        }

        // 用具体类型收集，最后填到通用字段
        List<CodeSegment> segments = new ArrayList<>();
        List<CallRelation> allRelations = new ArrayList<>();
        IndexStats stats = new IndexStats();

        Files.walkFileTree(startPath, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.toString().endsWith(".java")) {
                    stats.totalFiles++;
                    try {
                        String content = Files.readString(file);
                        String relativePath = startPath.relativize(file).toString();

                        if (shouldExclude(relativePath)) {
                            return FileVisitResult.CONTINUE;
                        }

                        FilePath filePath = new FilePath(
                                file.toString(), relativePath, projectName
                        );

                        // ✅ 解析文件，拿到通用 ParseResult
                        ParseResult parseResult = javaCodeParser.parseWithRelations(filePath, content);

                        // ✅ 强转成具体类型（因为 CodeSegment/CallRelation 是 code 领域专用）
                        for (Segment seg : parseResult.getSegments()) {
                            if (seg instanceof CodeSegment codeSeg) {
                                segments.add(codeSeg);
                            }
                        }
                        for (var rel : parseResult.getRelations()) {
                            if (rel instanceof CallRelation callRel) {
                                allRelations.add(callRel);
                            }
                        }

                        if (stats.totalFiles % 100 == 0) {
                            log.info("已扫描 {} 个文件，提取 {} 个代码片段，{} 条调用关系",
                                    stats.totalFiles, segments.size(), allRelations.size());
                        }

                    } catch (Exception e) {
                        log.error("处理文件失败: {}", file, e);
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String dirName = dir.getFileName().toString();
                List<String> excludeDirs = indexConfig.getExcludeDirs();
                if (excludeDirs != null && excludeDirs.contains(dirName)) {
                    log.debug("跳过目录: {}", dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
        });

        log.info("项目 {} 扫描完成: {} 个文件, {} 个代码片段, {} 条调用关系",
                projectName, stats.totalFiles, segments.size(), allRelations.size());

        // ✅ 返回通用 ParseResult（List<CodeSegment> 可以赋给 List<? extends Segment>）
        return ParseResult.builder()
                .segments(segments)
                .relations(allRelations)
                .domain("code")
                .success(true)
                .build();
    }

    //endregion

    //region Milvus 数据操作

    /**
     * 删除指定项目的所有数据。
     */
    private void deleteProjectData(String projectName) {
        try {
            Filter filter = MetadataFilterBuilder.metadataKey("projectName").isEqualTo(projectName);
            embeddingStore.removeAll(filter);
            log.info("已删除项目 {} 的旧数据", projectName);
        } catch (Exception e) {
            log.error("删除项目 {} 数据失败", projectName, e);
        }
    }

    /**
     * 插入项目的所有数据（分批，失败降级单条）。
     */
    private void insertProjectData(List<CodeSegment> segments) {
        log.info("开始插入 {} 个代码片段", segments.size());

        int batchSize = 100;
        int successCount = 0;

        for (int i = 0; i < segments.size(); i += batchSize) {
            int end = Math.min(i + batchSize, segments.size());
            List<CodeSegment> batch = segments.subList(i, end);

            // 1. 构建文本片段
            List<dev.langchain4j.data.segment.TextSegment> textSegments = new ArrayList<>();
            for (CodeSegment segment : batch) {
                String content = segment.getContent();
                if (content.length() > 60000) {
                    content = content.substring(0, 60000) + "\n... [截断]";
                }
                textSegments.add(
                        dev.langchain4j.data.segment.TextSegment.from(content, buildMetadata(segment))
                );
            }

            // 2. 批量向量化
            var embeddingResponse = embeddingModel.embedAll(textSegments);
            List<Embedding> embeddings = embeddingResponse.content();

            // 3. 优先批量入库，失败降级单条 add
            try {
                embeddingStore.addAll(embeddings, textSegments);
                successCount += batch.size();
                log.info("进度: {}/{}", successCount, segments.size());
            } catch (Exception e) {
                log.error("批次 addAll 失败，降级单条插入", e);
                for (int j = 0; j < embeddings.size(); j++) {
                    try {
                        embeddingStore.add(embeddings.get(j), textSegments.get(j));
                        successCount++;
                    } catch (Exception se) {
                        log.error("单条 add 插入失败", se);
                    }
                }
            }

            // 批次短休眠
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            // 每满 1000 条，休眠 3 秒回收系统 socket/端口资源
            if (successCount > 0 && successCount % 1000 == 0) {
                log.info("已处理 {} 条，休眠 3 秒释放 TCP 缓冲区与端口", successCount);
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        log.info("插入完成: 成功 {} / 总共 {}", successCount, segments.size());

        // Milvus flush
        try {
            log.info("正在执行 flush，将数据刷入磁盘...");
            FlushReq flushReq = FlushReq.builder()
                    .collectionNames(List.of("bf_novel_code"))
                    .build();
            milvusClient.flush(flushReq);
            log.info("flush 完成，数据现在应该已可见。");
        } catch (Exception e) {
            log.error("flush 操作失败: {}", e.getMessage());
        }
    }

    //endregion

    //region 元数据与过滤

    /**
     * 构建元数据（code 领域特有字段）。
     */
    private Metadata buildMetadata(CodeSegment segment) {
        Metadata metadata = new Metadata();
        metadata.put("projectName", segment.getProjectName());
        metadata.put("className", segment.getClassName());
        metadata.put("packageName", segment.getPackageName());
        metadata.put("segmentType", segment.getSegmentType());
        metadata.put("filePath", segment.getFilePath());

        if (segment.getMethodName() != null) {
            metadata.put("methodName", segment.getMethodName());
        }
        if (segment.getTypeKind() != null) {
            metadata.put("typeKind", segment.getTypeKind());
        }

        return metadata;
    }

    /**
     * 判断文件是否应该排除。
     */
    private boolean shouldExclude(String relativePath) {
        if (relativePath.contains("/test/") || relativePath.contains("\\test\\")) {
            return true;
        }

        List<String> excludeFiles = indexConfig.getExcludeFiles();
        if (excludeFiles != null) {
            for (String excludeFile : excludeFiles) {
                if (relativePath.endsWith(excludeFile)) {
                    return true;
                }
            }
        }

        return false;
    }

    //endregion

    //region 辅助

    /**
     * 测试 embedding 模型连接。
     */
    private void testEmbedding() {
        try {
            var result = embeddingModel.embed("测试中文代码片段");
            log.info("Embedding 测试成功，向量维度: {}", result.content().dimension());
        } catch (Exception e) {
            log.error("Embedding 模型连接失败，请检查 Ollama 服务", e);
            throw new RuntimeException("Embedding 模型连接失败", e);
        }
    }

    private static class IndexStats {
        int totalFiles = 0;
        int totalSegments = 0;
    }

    //endregion
}