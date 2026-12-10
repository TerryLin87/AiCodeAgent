package com.zlh.aiagent.service.law;

import java.util.Map;

/**
 * 立案冲突阻断：硬冲突禁止立案，软冲突需人工确认后再提交。
 */
public class ConflictException extends RuntimeException {

    private final String code;
    private final Map<String, Object> check;

    public ConflictException(String code, String message, Map<String, Object> check) {
        super(message);
        this.code = code;
        this.check = check;
    }

    public String getCode() {
        return code;
    }

    public Map<String, Object> getCheck() {
        return check;
    }
}
