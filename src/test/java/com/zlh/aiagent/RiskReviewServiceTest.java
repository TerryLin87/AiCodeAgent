package com.zlh.aiagent;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.data.entity.law.RiskItem;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.jpa.law.RiskItemRepository;
import com.zlh.aiagent.service.law.RiskReviewService;
import com.zlh.aiagent.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 风险复核服务单测：状态机、审计字段、批量归属校验与进度汇总。
 */
@ExtendWith(MockitoExtension.class)
class RiskReviewServiceTest {

    @Mock
    private RiskItemRepository riskItemRepository;

    @Mock
    private ContractInfoRepository contractInfoRepository;

    @InjectMocks
    private RiskReviewService service;

    private RiskItem risk;

    @BeforeEach
    void setUp() {
        UserContext.set(1L, "tester", "ADMIN", "default");
        risk = new RiskItem();
        risk.setId(11L);
        risk.setContractId(29L);
        risk.setTenantId("default");
        risk.setTitle("违约金过低");
        risk.setReviewStatus(RiskItem.STATUS_PENDING);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void 采纳_小写状态归一_写入复核人意见与时间() {
        when(riskItemRepository.findById(11L)).thenReturn(Optional.of(risk));

        RiskItem updated = service.review(11L, " accepted ", " 张三 ", " 按建议调整违约金 ");

        assertEquals(RiskItem.STATUS_ACCEPTED, updated.getReviewStatus());
        assertEquals("张三", updated.getReviewer());
        assertEquals("按建议调整违约金", updated.getReviewComment());
        assertNotNull(updated.getReviewTime());
        verify(riskItemRepository).save(risk);
    }

    @Test
    void 打回待复核_清空复核人时间与意见() {
        risk.setReviewStatus(RiskItem.STATUS_ACCEPTED);
        risk.setReviewer("李四");
        risk.setReviewComment("已处理");
        risk.setReviewTime(LocalDateTime.now().minusDays(1));
        when(riskItemRepository.findById(11L)).thenReturn(Optional.of(risk));

        RiskItem updated = service.review(11L, "PENDING", null, null);

        assertEquals(RiskItem.STATUS_PENDING, updated.getReviewStatus());
        assertNull(updated.getReviewer());
        assertNull(updated.getReviewComment());
        assertNull(updated.getReviewTime());
    }

    @Test
    void 非法状态_直接拒绝且不落库() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.review(11L, "DONE", "张三", null));

        assertEquals("status 仅支持 PENDING / ACCEPTED / IGNORED", ex.getMessage());
        verify(riskItemRepository, never()).save(any());
    }

    @Test
    void 采纳缺少复核人_拒绝以满足审计追溯() {
        when(riskItemRepository.findById(11L)).thenReturn(Optional.of(risk));

        assertThrows(IllegalArgumentException.class,
                () -> service.review(11L, "ACCEPTED", "   ", null));
        verify(riskItemRepository, never()).save(any());
    }

    @Test
    void 风险项不存在_抛NoSuchElement() {
        when(riskItemRepository.findById(99L)).thenReturn(Optional.empty());

        assertThrows(NoSuchElementException.class,
                () -> service.review(99L, "ACCEPTED", "张三", null));
    }

    @Test
    void 批量复核_存在跨合同风险项时整体拒绝() {
        RiskItem other = new RiskItem();
        other.setId(12L);
        other.setContractId(99L);
        other.setTenantId("default");
        when(riskItemRepository.findAllById(List.of(11L, 12L))).thenReturn(List.of(risk, other));

        assertThrows(IllegalArgumentException.class,
                () -> service.reviewBatch(29L, List.of(11L, 12L), "ACCEPTED", "张三", null));
        verify(riskItemRepository, never()).saveAll(any());
    }

    @Test
    void 忽略并标记误报_写入误报标记() {
        when(riskItemRepository.findById(11L)).thenReturn(Optional.of(risk));

        RiskItem updated = service.review(11L, "IGNORED", "张三", "AI 误检", true);

        assertEquals(RiskItem.STATUS_IGNORED, updated.getReviewStatus());
        assertEquals(Boolean.TRUE, updated.getFalsePositive());
        verify(riskItemRepository).save(risk);
    }

    @Test
    void 忽略但未标记误报_按业务可接受处理() {
        when(riskItemRepository.findById(11L)).thenReturn(Optional.of(risk));

        RiskItem updated = service.review(11L, "IGNORED", "张三", "业务上可接受", false);

        assertEquals(Boolean.FALSE, updated.getFalsePositive());
    }

    @Test
    void 采纳_不保留历史误报标记() {
        risk.setFalsePositive(true);
        when(riskItemRepository.findById(11L)).thenReturn(Optional.of(risk));

        RiskItem updated = service.review(11L, "ACCEPTED", "张三", "按建议修改", true);

        assertEquals(Boolean.FALSE, updated.getFalsePositive());
    }

    @Test
    void 质量统计_误报与业务豁免分开计算() {
        when(riskItemRepository.countByTenantId("default")).thenReturn(10L);
        when(riskItemRepository.countAllPending("default")).thenReturn(4L);
        when(riskItemRepository.countByTenantIdAndReviewStatus("default", RiskItem.STATUS_ACCEPTED)).thenReturn(3L);
        when(riskItemRepository.countByTenantIdAndReviewStatus("default", RiskItem.STATUS_IGNORED)).thenReturn(3L);
        when(riskItemRepository.countFalsePositiveByTenantId("default")).thenReturn(1L);
        when(riskItemRepository.qualityByLevel("default")).thenReturn(List.of());

        Map<String, Object> stats = service.qualityStats();

        assertEquals(6L, stats.get("reviewed"));
        assertEquals(1L, stats.get("falsePositive"));
        assertEquals(2L, stats.get("ignoredBusiness"));
        assertEquals(5L, stats.get("truePositive"));
        assertEquals(60.0, stats.get("reviewCoveragePercent"));
        assertEquals(83.3, stats.get("precisionPercent"));
        assertEquals(16.7, stats.get("falsePositiveRatePercent"));
    }

    @Test
    void 汇总_历史空状态按待复核且完成度正确() {
        RiskItem accepted = new RiskItem();
        accepted.setReviewStatus(RiskItem.STATUS_ACCEPTED);
        RiskItem ignored = new RiskItem();
        ignored.setReviewStatus(RiskItem.STATUS_IGNORED);
        RiskItem legacy = new RiskItem();
        legacy.setReviewStatus(null);

        Map<String, Object> summary = service.summarize(List.of(accepted, ignored, legacy));

        assertEquals(3L, summary.get("total"));
        assertEquals(1L, summary.get("pending"));
        assertEquals(1L, summary.get("accepted"));
        assertEquals(1L, summary.get("ignored"));
        assertEquals(66.7, summary.get("progressPercent"));
    }

    @Test
    void 汇总_空清单完成度为0() {
        Map<String, Object> summary = service.summarize(List.of());

        assertEquals(0L, summary.get("total"));
        assertEquals(0.0, summary.get("progressPercent"));
    }

    @Test
    void 待复核收件箱_补齐合同摘要并附带分级统计() {
        RiskItem legacy = new RiskItem();
        legacy.setId(13L);
        legacy.setContractId(30L);
        legacy.setTenantId("default");
        legacy.setRiskLevel("HIGH");
        legacy.setReviewStatus(null);

        when(riskItemRepository.findPendingInbox(eq("default"), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(risk, legacy), PageRequest.of(0, 20), 2));

        ContractInfo info = new ContractInfo();
        info.setId(29L);
        info.setFilePath("采购合同_20261209.docx");
        info.setPartyA("甲公司");
        when(contractInfoRepository.findAllById(any())).thenReturn(List.of(info));

        when(riskItemRepository.countPending("default", null)).thenReturn(2L);
        when(riskItemRepository.countPending("default", "HIGH")).thenReturn(1L);
        when(riskItemRepository.countPending("default", "MEDIUM")).thenReturn(1L);
        when(riskItemRepository.countPending("default", "LOW")).thenReturn(0L);

        Map<String, Object> inbox = service.pendingInbox(1, 20, null);

        assertEquals(2L, inbox.get("total"));
        List<?> list = (List<?>) inbox.get("list");
        assertEquals(2, list.size());
        Map<?, ?> first = (Map<?, ?>) list.get(0);
        Map<?, ?> contract = (Map<?, ?>) first.get("contract");
        assertEquals("采购合同_20261209.docx", contract.get("filePath"));
        assertEquals("甲公司", contract.get("partyA"));

        Map<?, ?> stats = (Map<?, ?>) inbox.get("stats");
        assertEquals(2L, stats.get("total"));
        assertEquals(1L, stats.get("high"));
    }

    @Test
    void 待复核收件箱_等级非法时按原值过滤但不报错() {
        // 小写会被归一化；未知值只会查不到数据，不应抛异常，保证看板可用性
        when(riskItemRepository.findPendingInbox(eq("default"), eq("HIGH"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));
        when(riskItemRepository.countPending("default", null)).thenReturn(0L);
        when(riskItemRepository.countPending("default", "HIGH")).thenReturn(0L);
        when(riskItemRepository.countPending("default", "MEDIUM")).thenReturn(0L);
        when(riskItemRepository.countPending("default", "LOW")).thenReturn(0L);

        Map<String, Object> inbox = service.pendingInbox(1, 20, "high");

        assertEquals("HIGH", inbox.get("filterRiskLevel"));
        assertEquals(0L, inbox.get("total"));
    }
}
