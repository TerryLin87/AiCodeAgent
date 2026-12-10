package com.zlh.aiagent.service.common.response;

import com.zlh.aiagent.data.common.Citation;
import com.zlh.aiagent.data.common.RetrievalResult;
import com.zlh.aiagent.service.common.CitationStore;
import com.zlh.aiagent.utils.ReviewTrace;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 领域无关的引用后处理基类：剥离 {@code [ref:...]}、按 sourceId 反查引用。
 *
 * <p>子类只覆盖 {@link #sanitize(String, String)} 做领域校验（如法名白名单），
 * 不需要重复实现引用提取逻辑。</p>
 */
@Slf4j
public abstract class AbstractCitationResponsePostProcessor implements ResponsePostProcessor {

    private static final Pattern REF_PATTERN = Pattern.compile("\\[ref:([^\\]]+)]");

    protected final CitationStore citationStore;

    protected AbstractCitationResponsePostProcessor(CitationStore citationStore) {
        this.citationStore = citationStore;
    }

    @Override
    public Processed process(String sessionId, String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return new Processed("", List.of(), false);
        }
        List<Citation> citations = extractCitations(sessionId, rawContent);
        String stripped = stripRefTags(rawContent);
        String clean = sanitize(sessionId, stripped);
        boolean corrected = !Objects.equals(clean, stripped);
        return new Processed(clean, citations, corrected);
    }

    /** 领域校验钩子；默认原样返回。 */
    protected String sanitize(String sessionId, String content) {
        return content;
    }

    public String stripRefTags(String content) {
        if (content == null) return "";
        return content.replaceAll("\\n?\\[ref:[^\\]]*\\]", "").trim();
    }

    public List<Citation> extractCitations(String sessionId, String content) {
        if (content == null || content.isBlank()) return List.of();
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = REF_PATTERN.matcher(content);
        while (m.find()) {
            for (String id : m.group(1).split(",")) {
                String trimmed = id.trim();
                if (!trimmed.isEmpty()) ids.add(trimmed);
            }
        }
        var cache = citationStore.findAll(sessionId);
        List<Citation> citations = new ArrayList<>();
        for (String id : ids) {
            RetrievalResult r = cache.get(id);
            if (r != null) {
                Citation c = Citation.from(r);
                if (c != null) citations.add(c);
            }
        }
        List<String> labels = citations.stream()
                .map(c -> c.getTitle() == null ? c.getId() : c.getTitle())
                .collect(Collectors.toList());
        log.info("[CITATION] session={} requested={} resolved={} refs={}",
                sessionId, ids.size(), citations.size(), labels);
        ReviewTrace.event("引用·提取", "session", sessionId,
                "requested", ids.size(), "resolved", citations.size(),
                "refs", String.join("|", labels));
        return citations;
    }
}
