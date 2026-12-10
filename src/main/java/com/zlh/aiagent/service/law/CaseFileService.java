package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.CaseFile;
import com.zlh.aiagent.jpa.law.CaseFileRepository;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.utils.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 案卷文件：元数据入库，文件本体存本地目录。
 * 与合同审查的 agentmcp 存储解耦，支持删除和任意常见案卷格式。
 */
@Slf4j
@Service
public class CaseFileService {

    private static final Set<String> ALLOWED_EXTS = Set.of(
            ".docx", ".doc", ".pdf", ".txt",
            ".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp",
            ".xlsx", ".xls", ".csv",
            ".zip", ".rar", ".7z",
            ".mp3", ".mp4", ".wav", ".ofd");
    private static final Set<String> CATEGORIES = Set.of(
            "CONTRACT", "PLEADING", "EVIDENCE", "COURT",
            "IDENTITY", "AUTHORIZATION", "CORRESPONDENCE", "OTHER");
    private static final long MAX_FILE_SIZE = 50L * 1024 * 1024;

    @Value("${agent.case.file-dir:I:/law_case_files}")
    private String fileDir;

    @Autowired
    private CaseFileRepository fileRepository;

    @Autowired
    private CaseInfoRepository caseRepository;

    public CaseFile upload(Long caseId, MultipartFile file, String category,
                           String note, String uploadedBy) {
        requireCase(caseId);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件为空");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            throw new IllegalArgumentException("文件名缺失");
        }
        String ext = extensionOf(originalName);
        if (!ALLOWED_EXTS.contains(ext)) {
            throw new IllegalArgumentException("不支持的文件类型: " + (ext.isEmpty() ? "无扩展名" : ext));
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("文件不能超过 50MB");
        }

        String storedName = UUID.randomUUID().toString().substring(0, 8)
                + "_" + sanitize(originalName);
        Path target = resolve(storedName);
        try {
            Files.createDirectories(basePath());
            try (InputStream in = file.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.error("案卷文件保存失败: caseId={}, name={}", caseId, originalName, e);
            throw new IllegalStateException("文件保存失败: " + e.getMessage());
        }

        CaseFile meta = new CaseFile();
        meta.setCaseId(caseId);
        meta.setOriginalName(originalName);
        meta.setStoredName(storedName);
        meta.setCategory(normalizeCategory(category));
        meta.setContentType(file.getContentType());
        meta.setFileSize(file.getSize());
        meta.setUploadedBy(trimToNull(uploadedBy));
        meta.setNote(trimToNull(note));
        meta.setCreatedAt(LocalDateTime.now());
        CaseFile saved = fileRepository.save(meta);
        log.info("案卷文件已归档: caseId={}, fileId={}, name={}, size={}B",
                caseId, saved.getId(), originalName, file.getSize());
        return saved;
    }

    public CaseFile requireFile(Long caseId, Long fileId) {
        requireCase(caseId);
        CaseFile file = fileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("文件不存在: " + fileId));
        if (!Objects.equals(caseId, file.getCaseId())) {
            throw new IllegalArgumentException("文件不属于该案件");
        }
        return file;
    }

    public Path pathOf(CaseFile file) {
        return resolve(file.getStoredName());
    }

    @Transactional
    public void delete(Long caseId, Long fileId) {
        CaseFile file = requireFile(caseId, fileId);
        fileRepository.delete(file);
        try {
            Files.deleteIfExists(pathOf(file));
        } catch (IOException e) {
            // 元数据已删除，物理文件残留只记日志，不影响业务
            log.warn("案卷文件物理删除失败: fileId={}, name={}", fileId, file.getStoredName(), e);
        }
    }

    private void requireCase(Long caseId) {
        if (caseId == null
                || caseRepository.findByIdAndTenantId(caseId, TenantContext.current()).isEmpty()) {
            throw new IllegalArgumentException("案件不存在: " + caseId);
        }
    }

    private Path basePath() {
        return Paths.get(fileDir).toAbsolutePath().normalize();
    }

    private Path resolve(String storedName) {
        Path base = basePath();
        Path target = base.resolve(storedName).normalize();
        if (!target.startsWith(base)) {
            throw new IllegalArgumentException("文件名非法");
        }
        return target;
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String sanitize(String originalName) {
        String safe = originalName.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if (safe.length() > 180) {
            safe = safe.substring(safe.length() - 180);
        }
        return safe;
    }

    private static String normalizeCategory(String category) {
        String normalized = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return "OTHER";
        }
        if (!CATEGORIES.contains(normalized)) {
            throw new IllegalArgumentException("非法文件分类: " + category);
        }
        return normalized;
    }

    private static String trimToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }
}
