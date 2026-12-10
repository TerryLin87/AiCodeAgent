package com.zlh.aiagent.data.law;

import lombok.Data;

/**
 * 冲突检索/立案登记中的当事人输入。
 */
@Data
public class PartyInput {

    private Long clientId;
    private String partyName;
    /** CLIENT / OPPOSING / RELATED */
    private String role;
    /** ENTERPRISE / INDIVIDUAL / GOVERNMENT / OTHER */
    private String partyType;
    private String creditCode;
    private String legalRepresentative;
    private String idNumber;
    private String contactPhone;
    private String remark;
}
