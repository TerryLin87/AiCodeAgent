package com.zlh.aiagent.data.law;

import lombok.Data;

import java.util.List;

@Data
public class ConflictCheckRequest {
    /** 已存在的案件 id；立案前检索为空 */
    private Long caseId;
    private String checkedBy;
    private List<PartyInput> parties;
}
