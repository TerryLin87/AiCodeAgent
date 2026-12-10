package com.zlh.aiagent;

import com.zlh.aiagent.data.code.RetrievedCode;
import com.zlh.aiagent.service.code.HybridSearchService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HybridSearchServiceTest {

    @Test
    @DisplayName("RRF 融合：两路都命中的应排第一")
    void rrfFusion() throws Exception {
        var svc = new HybridSearchService();
        inject(svc, "semanticWeight", 0.6);
        inject(svc, "keywordWeight", 0.4);

        var m = HybridSearchService.class.getDeclaredMethod(
                "rrfMerge", List.class, List.class, int.class);
        m.setAccessible(true);

        RetrievedCode a = code("A"), b = code("B"), c = code("C");
        // 语义: A, B ; 关键词: B, C  → B 两路都中，应排第一
        List<RetrievedCode> result = (List<RetrievedCode>) m.invoke(svc,
                List.of(a, b), List.of(b, c), 3);

        assertEquals("B", result.get(0).getClassName());
    }

    @Test
    @DisplayName("rrfMerge: 两路都为空时返回空列表")
    void rrfMergeEmptyInput() throws Exception {
        var svc = new HybridSearchService();
        inject(svc, "semanticWeight", 0.6);
        inject(svc, "keywordWeight", 0.4);

        var m = HybridSearchService.class.getDeclaredMethod(
                "rrfMerge", List.class, List.class, int.class);
        m.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<RetrievedCode> result = (List<RetrievedCode>) m.invoke(
                svc, List.of(), List.of(), 5);

        assertTrue(result.isEmpty());
    }

    private void inject(Object target, String field, Object value) {
        try {
            var f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
    private RetrievedCode code(String name) {
        return new RetrievedCode("c", name, "pkg", "proj", 0.9, "f.java", "class", null);
    }
}
