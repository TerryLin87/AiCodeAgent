package com.zlh.aiagent.data.law;

import lombok.Data;

import java.util.List;

@Data
public class ClientRequest {
    private String name;
    private String shortName;
    private String clientType;
    private String creditCode;
    private String legalRepresentative;
    private String contactName;
    private String contactPhone;
    private String address;
    private String ownerDept;
    private String ownerUser;
    private String status;
    private String remark;
    /** 简称、曾用名等，保存到 client_alias 供冲突检索使用 */
    private List<String> aliases;
}
