package com.zlh.aiagent.service.law.response;

import com.zlh.aiagent.service.common.CitationStore;
import com.zlh.aiagent.service.common.response.AbstractCitationResponsePostProcessor;
import com.zlh.aiagent.service.common.response.DomainResponsePostProcessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 法务领域后处理：在通用引用处理之上，增加“法名白名单”清洗。
 *
 * <p>回答里出现的《法律名称》必须来自本次检索结果；否则去掉书名号降级为普通文本，
 * 避免模型凭常识编造法名。代码/其他领域不会加载本类。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.domain.name", havingValue = "law")
public class LawResponsePostProcessor extends AbstractCitationResponsePostProcessor
        implements DomainResponsePostProcessor {

    private static final Pattern LAW_PATTERN = Pattern.compile("《([^》]{2,40})》");

    public LawResponsePostProcessor(CitationStore citationStore) {
        super(citationStore);
    }

    @Override
    public String domain() {
        return "law";
    }

    @Override
    protected String sanitize(String sessionId, String answer) {
        if (answer == null || answer.isBlank()) return answer;

        Set<String> validLaws = citationStore.findAll(sessionId).values().stream()
                .map(r -> r.getMetadata("lawName"))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        if (validLaws.isEmpty()) {
            return answer.replaceAll("《([^》]{2,40})》", "$1");
        }

        Matcher matcher = LAW_PATTERN.matcher(answer);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String mentionedLaw = matcher.group(1).replace("〈", "(").replace("〉", ")").trim();
            boolean isValid = validLaws.stream().anyMatch(valid -> {
                String cleanValid = valid.replaceAll("[^\\u4e00-\\u9fa5]", "");
                String cleanMentioned = mentionedLaw.replaceAll("[^\\u4e00-\\u9fa5]", "");
                return cleanValid.contains(cleanMentioned) || cleanMentioned.contains(cleanValid);
            });
            if (isValid) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
            } else {
                log.warn("[物理清洗] 拦截幻觉法名：《{}》", mentionedLaw);
                matcher.appendReplacement(sb, Matcher.quoteReplacement(mentionedLaw));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
