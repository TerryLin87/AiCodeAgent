package com.zlh.aiagent.service.common.response;

import com.zlh.aiagent.service.common.CitationStore;
import org.springframework.stereotype.Service;

/**
 * 默认后处理：只做通用的引用提取与 [ref] 剥离，不做任何领域校验。
 */
@Service
public class DefaultResponsePostProcessor extends AbstractCitationResponsePostProcessor {

    public DefaultResponsePostProcessor(CitationStore citationStore) {
        super(citationStore);
    }
}
