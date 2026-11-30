package com.zlh.aiagent.data.common;

import lombok.Builder;
import lombok.Data;

/**
 * 意图处理结果。
 *
 * <p>三种状态：</p>
 * <ul>
 *   <li>{@code handled=true, content=xxx}：命中并处理完成，直接返回 content 给用户。</li>
 *   <li>{@code handled=false}：命中但处理不了（比如参数缺失），交给下一个 Handler。</li>
 *   <li>{@code handled=true, content=null}：命中并处理完成，但无内容返回（少见，比如静默落库）。</li>
 * </ul>
 */
@Data
@Builder
public class CommonIntentResult {

    /** 是否已处理完成 */
    private boolean handled;

    /** 返回给用户的内容（handled=true 时有效） */
    private String content;

    public static CommonIntentResult reply(String content) {
        return CommonIntentResult.builder().handled(true).content(content).build();
    }

    public static CommonIntentResult skip() {
        return CommonIntentResult.builder().handled(false).build();
    }
}