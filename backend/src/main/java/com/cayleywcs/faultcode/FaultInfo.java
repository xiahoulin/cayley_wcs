package com.cayleywcs.faultcode;

/**
 * 故障解析结果。{@code known=false} 表示未维护，走统一兜底信息（需求 6）。
 */
public record FaultInfo(
        long code,
        String level,
        String name,
        String message,
        String suggestion,
        boolean known
) {
    public static FaultInfo unknown(long code) {
        return new FaultInfo(code, "info", "未配置设备码",
                "设备反馈码尚未配置：" + code, "请在该应用的故障码模块中维护", false);
    }
}
