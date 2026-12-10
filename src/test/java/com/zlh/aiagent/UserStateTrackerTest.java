package com.zlh.aiagent;

import com.zlh.aiagent.service.common.UserStateTracker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UserStateTrackerTest {
    private final UserStateTracker tracker = new UserStateTracker();

    @Test
    @DisplayName("'用 Java 实现' 不应被误认为状态变更")
    void shouldNotRecordFalsePositive() {
        tracker.recordState("s1", "用 Java 实现一个方法");
        // 当前实现会记录 "Java"，这是 bug；正确行为应不记录
        // 先断言 null，跑红后改正则
        assertNull(tracker.resolveReference("s1", "用原来的"));
    }

    @Test
    @DisplayName("明确的'改成X'应被记录，并能被'原来的'回查")
    void recordAndResolve() {
        tracker.recordState("s2", "把实现改成 Redis");
        tracker.recordState("s2", "把实现改成 MySQL");
        String ref = tracker.resolveReference("s2", "用原来的实现");
        assertEquals("Redis", ref);
    }

    @Test
    @DisplayName("'第二个'应解析为第 2 条记录")
    void resolveOrdinal() {
        tracker.recordState("s3", "改成 A方案");
        tracker.recordState("s3", "改成 B方案");
        tracker.recordState("s3", "改成 C方案");
        assertEquals("B方案", tracker.resolveReference("s3", "用第二个"));
    }
}
