package com.zlh.aiagent;

import com.zlh.aiagent.data.entity.law.CaseEvidence;
import com.zlh.aiagent.data.entity.law.CaseInfo;
import com.zlh.aiagent.jpa.law.CaseEvidenceRepository;
import com.zlh.aiagent.jpa.law.CaseInfoRepository;
import com.zlh.aiagent.service.law.CaseEvidenceService;
import com.zlh.aiagent.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 证据清单单测：默认值、序号生成、字段校验与跨案件保护。
 */
@ExtendWith(MockitoExtension.class)
class CaseEvidenceServiceTest {

    @Mock
    private CaseEvidenceRepository evidenceRepository;

    @Mock
    private CaseInfoRepository caseRepository;

    @InjectMocks
    private CaseEvidenceService service;

    @BeforeEach
    void setUp() {
        UserContext.set(1L, "tester", "ADMIN", "default");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void 新建证据_自动生成序号与默认值() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(evidenceRepository.maxSeqNo(1L)).thenReturn(2);
        when(evidenceRepository.save(any(CaseEvidence.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseEvidence saved = service.create(1L, Map.of(
                "name", " 购销合同原件 ",
                "provingPurpose", "证明双方存在合同关系"));

        assertEquals("购销合同原件", saved.getName());
        assertEquals(3, saved.getSeqNo());
        assertEquals("DOCUMENT", saved.getEvidenceType());
        assertEquals("COPY", saved.getOriginalFlag());
        assertFalse(saved.getSubmitted());
        assertNotNull(saved.getCreatedAt());
    }

    @Test
    void 新建证据_显式序号优先() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(evidenceRepository.save(any(CaseEvidence.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseEvidence saved = service.create(1L, Map.of("name", "转账记录", "seqNo", "5"));

        assertEquals(5, saved.getSeqNo());
        verify(evidenceRepository, never()).maxSeqNo(any());
    }

    @Test
    void 新建证据_缺少名称拒绝() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));

        assertThrows(IllegalArgumentException.class,
                () -> service.create(1L, Map.of("name", "  ")));
        verify(evidenceRepository, never()).save(any());
    }

    @Test
    void 新建证据_非法类型拒绝() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));

        assertThrows(IllegalArgumentException.class,
                () -> service.create(1L, Map.of("name", "录音", "evidenceType", "VIDEO")));
        verify(evidenceRepository, never()).save(any());
    }

    @Test
    void 新建证据_页数为负拒绝() {
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));

        assertThrows(IllegalArgumentException.class,
                () -> service.create(1L, Map.of("name", "合同", "pages", "-1")));
        verify(evidenceRepository, never()).save(any());
    }

    @Test
    void 更新证据_归一字段与提交状态() {
        CaseEvidence evidence = evidence(5L, 1L);
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(evidenceRepository.findById(5L)).thenReturn(Optional.of(evidence));
        when(evidenceRepository.save(any(CaseEvidence.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        CaseEvidence updated = service.update(1L, 5L, Map.of(
                "evidenceType", "electronic",
                "originalFlag", "original",
                "submitted", "true",
                "pages", "3",
                "copies", "2"));

        assertEquals("ELECTRONIC", updated.getEvidenceType());
        assertEquals("ORIGINAL", updated.getOriginalFlag());
        assertTrue(updated.getSubmitted());
        assertEquals(3, updated.getPages());
        assertEquals(2, updated.getCopies());
        assertNotNull(updated.getUpdatedAt());
    }

    @Test
    void 更新证据_跨案件拒绝() {
        CaseEvidence evidence = evidence(5L, 2L);
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(evidenceRepository.findById(5L)).thenReturn(Optional.of(evidence));

        assertThrows(IllegalArgumentException.class,
                () -> service.update(1L, 5L, Map.of("name", "改名称")));
        verify(evidenceRepository, never()).save(any());
    }

    @Test
    void 删除证据_跨案件拒绝() {
        CaseEvidence evidence = evidence(5L, 2L);
        when(caseRepository.findByIdAndTenantId(1L, "default")).thenReturn(Optional.of(caseInfo(1L)));
        when(evidenceRepository.findById(5L)).thenReturn(Optional.of(evidence));

        assertThrows(IllegalArgumentException.class, () -> service.delete(1L, 5L));
        verify(evidenceRepository, never()).delete(any());
    }

    private static CaseInfo caseInfo(Long id) {
        CaseInfo info = new CaseInfo();
        info.setId(id);
        info.setCaseName("案件" + id);
        return info;
    }

    private static CaseEvidence evidence(Long id, Long caseId) {
        CaseEvidence evidence = new CaseEvidence();
        evidence.setId(id);
        evidence.setCaseId(caseId);
        evidence.setName("证据" + id);
        evidence.setEvidenceType("DOCUMENT");
        evidence.setOriginalFlag("COPY");
        evidence.setSubmitted(false);
        evidence.setSeqNo(1);
        return evidence;
    }
}
