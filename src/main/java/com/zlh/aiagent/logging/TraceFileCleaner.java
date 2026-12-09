package com.zlh.aiagent.logging;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * review 按 traceId 分片的单文件清理器。
 *
 * <p>REVIEW_SIFT 会为每次咨询生成一个 {@code logs/review/{traceId}.jsonl}，
 * logback 的滚动策略管不到这些散文件，长期运行会累积海量小文件。
 * 这里每天凌晨按修改时间清理超过保留期的 trace 文件；
 * {@code review-all*.jsonl}（汇总滚动文件，滚动策略已管）与
 * {@code _no_trace.jsonl}（FileAppender 常驻写入）不清理。</p>
 */
@Slf4j
@Component
public class TraceFileCleaner {

    /** review 分片目录，与 logback 配置保持一致。 */
    @Value("${agent.trace.dir:logs/review}")
    private String traceDir;

    /** 单 trace 文件保留天数。 */
    @Value("${agent.trace.retention-days:7}")
    private int retentionDays;

    /** 每天 03:30 清理一次；应用未运行到该时间点则无任何开销。 */
    @Scheduled(cron = "0 30 3 * * ?")
    public void cleanExpiredTraceFiles() {
        Path dir = Path.of(traceDir);
        if (!Files.isDirectory(dir)) {
            return;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(Math.max(1, retentionDays)));
        int deleted = 0;
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> candidates = files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith(".jsonl")
                                && !name.startsWith("review-all")
                                && !"_no_trace.jsonl".equals(name);
                    })
                    .toList();
            for (Path p : candidates) {
                try {
                    FileTime mtime = Files.getLastModifiedTime(p);
                    if (mtime.toInstant().isBefore(cutoff)) {
                        Files.delete(p);
                        deleted++;
                    }
                } catch (IOException e) {
                    // Windows 下 logback 可能仍持有句柄；跳过，下个周期再试
                    log.debug("trace 文件删除跳过: {}", p.getFileName());
                }
            }
        } catch (IOException e) {
            log.warn("trace 目录清理失败: dir={}", dir, e);
            return;
        }
        if (deleted > 0) {
            log.info("已清理过期 trace 文件 {} 个（保留 {} 天）: dir={}", deleted, retentionDays, dir);
        }
    }
}
