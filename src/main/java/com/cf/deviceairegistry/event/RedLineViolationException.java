package com.cf.deviceairegistry.event;

import java.util.List;

/**
 * 字段红线违规异常 —— 推过来的 JSON 含患者姓名 / 身份证 / 电话 / 住院号 / 门诊号任一字段时抛出。
 *
 * <p>由 {@link RedLineValidator} 扫描入站 JSON 触发；控制器捕获后写 DLQ 日志并返回 400。</p>
 */
public class RedLineViolationException extends RuntimeException {

    private final List<String> violatedFields;

    public RedLineViolationException(List<String> violatedFields) {
        super("字段红线违规：" + String.join(",", violatedFields));
        this.violatedFields = List.copyOf(violatedFields);
    }

    public List<String> getViolatedFields() {
        return violatedFields;
    }
}