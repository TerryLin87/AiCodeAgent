package com.zlh.aiagent.data.common.execeptions;

/**
 * 会话不属于当前用户/租户时抛出，由 Controller 转成 403。
 */
public class SessionAccessDeniedException extends RuntimeException {
    public SessionAccessDeniedException(String message) {
        super(message);
    }
}
