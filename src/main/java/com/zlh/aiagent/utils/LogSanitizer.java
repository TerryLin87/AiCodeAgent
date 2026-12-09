package com.zlh.aiagent.utils;

import java.util.regex.Pattern;

/**
 * 日志脱敏工具：对落盘日志中的个人敏感信息做掩码，保留排障所需的语义结构。
 *
 * <p>覆盖常见 PII：身份证号（18 位）、手机号（11 位）、银行卡号（16-19 位）、邮箱。
 * 掩码只遮盖中间关键位、保留首尾便于比对；对 JSON 文本直接做字符串替换，
 * 不解析结构，因此调用方需在截断/序列化之后使用。</p>
 */
public final class LogSanitizer {

    /** 18 位身份证：保留前 6（地区码）与后 4（含校验位） */
    private static final Pattern ID_CARD =
            Pattern.compile("(?<!\\d)(\\d{6})\\d{8}(\\d{3}[\\dXx])(?!\\d)");

    /** 11 位手机号：保留前 3 后 4 */
    private static final Pattern PHONE =
            Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");

    /** 16-19 位银行卡号：保留前 4 后 4 */
    private static final Pattern BANK_CARD =
            Pattern.compile("(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)");

    /** 邮箱：保留前 1-3 个字符与域名 */
    private static final Pattern EMAIL =
            Pattern.compile("([\\w.+-]{1,3})[\\w.+-]*(@[\\w.-]+\\.[A-Za-z]{2,})");

    private LogSanitizer() {
    }

    /** 掩码脱敏；null/空串原样返回。先处理长数字（身份证）再处理短数字，避免相互误匹配。 */
    public static String mask(String text) {
        if (text == null || text.isEmpty()) return text;
        String s = ID_CARD.matcher(text).replaceAll("$1********$2");
        s = PHONE.matcher(s).replaceAll("$1****$2");
        s = BANK_CARD.matcher(s).replaceAll("$1********$2");
        s = EMAIL.matcher(s).replaceAll("$1***$2");
        return s;
    }
}
