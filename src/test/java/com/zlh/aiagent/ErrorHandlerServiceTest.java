package com.zlh.aiagent;

import com.zlh.aiagent.enums.ErrorType;
import com.zlh.aiagent.service.common.ErrorHandlerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("错误处理器测试")
class ErrorHandlerServiceTest {

    private final ErrorHandlerService service = new ErrorHandlerService();

    @Test
    void classifyNetworkError() {
        var r = service.analyzeException(new ConnectException("connection refused"));
        assertEquals(ErrorType.NETWORK_ERROR, r.getErrorType());
        assertTrue(r.isRecoverable());
    }

    @Test
    void classifyTimeout() {
        var r = service.analyzeException(new SocketTimeoutException("timeout"));
        assertEquals(ErrorType.TIMEOUT, r.getErrorType());
    }

    @Test
    void classifyPermission() {
        var r = service.analyzeException(
                new java.nio.file.AccessDeniedException("/etc/passwd"));
        assertEquals(ErrorType.PERMISSION_DENIED, r.getErrorType());
        assertFalse(r.isRecoverable());
    }

    @Test
    void unknownException() {
        var r = service.analyzeException(new IllegalStateException("boom"));
        assertEquals(ErrorType.UNKNOWN, r.getErrorType());
    }

    @Test
    @DisplayName("可恢复错误应重试 3 次后抛异常")
    void executeWithRetryExhausts() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(Exception.class, () -> service.executeWithRetry(() -> {
            calls.incrementAndGet();
            throw new RuntimeException("connection error");
        }, "test"));
        assertEquals(3, calls.get());
    }

    @Test
    @DisplayName("不可恢复错误应立即失败，不重试")
    void nonRecoverableStopsImmediately() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(Exception.class, () -> service.executeWithRetry(() -> {
            calls.incrementAndGet();
            try {
                throw new java.nio.file.AccessDeniedException("/x");
            } catch (AccessDeniedException e) {
                throw new RuntimeException(e);
            }
        }, "test"));
        assertEquals(1, calls.get());
    }
}