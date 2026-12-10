package com.zlh.aiagent.service.law;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 知识库正文分块：优先按段落聚合，超长段落强制切分，块间保留尾部重叠。
 */
@Component
public class KnowledgeTextChunker {

    public List<String> chunk(String text, int maxChars, int overlapChars) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return chunks;
        }
        int size = Math.max(200, maxChars);
        int overlap = Math.max(0, Math.min(overlapChars, size / 2));

        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] paragraphs = normalized.split("\n\\s*\n");

        StringBuilder current = new StringBuilder();
        for (String raw : paragraphs) {
            String paragraph = raw.trim();
            if (paragraph.isEmpty()) {
                continue;
            }
            for (String line : splitLong(paragraph, size)) {
                if (current.length() > 0 && current.length() + line.length() + 1 > size) {
                    String finished = current.toString().trim();
                    if (!finished.isEmpty()) {
                        chunks.add(finished);
                    }
                    String tail = tailOf(finished, overlap);
                    current.setLength(0);
                    if (!tail.isEmpty()) {
                        current.append(tail).append('\n');
                    }
                }
                if (current.length() > 0) {
                    current.append('\n');
                }
                current.append(line);
            }
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) {
            chunks.add(last);
        }
        return chunks;
    }

    /** 超过 maxChars 的段落按窗口硬切，避免单段塞爆嵌入模型 */
    private List<String> splitLong(String paragraph, int maxChars) {
        List<String> parts = new ArrayList<>();
        if (paragraph.length() <= maxChars) {
            parts.add(paragraph);
            return parts;
        }
        int start = 0;
        while (start < paragraph.length()) {
            int end = Math.min(start + maxChars, paragraph.length());
            parts.add(paragraph.substring(start, end));
            start = end;
        }
        return parts;
    }

    private String tailOf(String text, int overlapChars) {
        if (text == null || text.isEmpty() || overlapChars <= 0) {
            return "";
        }
        return text.substring(Math.max(0, text.length() - overlapChars));
    }
}
