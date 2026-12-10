package com.zlh.aiagent.data.law;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 立案登记请求：案件基本信息 + 当事人 + 是否接受软冲突。
 */
@Data
public class CaseIntakeRequest {

    private String caseName;
    private String caseType;
    private String cause;
    private Long clientId;
    private String clientName;
    private String court;
    private BigDecimal caseAmount;
    private Long leadUserId;
    private String leadUserName;
    private String deptName;
    private LocalDate filingDate;
    private String description;

    private List<PartyInput> parties;
    private String checkedBy;

    /** 前端在用户确认软冲突后置为 true，二次提交 */
    private Boolean acceptSoftConflict;
}
