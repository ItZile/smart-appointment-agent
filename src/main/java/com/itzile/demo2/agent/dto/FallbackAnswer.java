package com.itzile.demo2.agent.dto;

/**
 * 降级兜底结果。
 *
 * @param message          直接展示给用户的兜底话术
 * @param showManualEntry  是否引导用户走"手动挂号"（几乎所有 AI 降级场景都应为 true）
 * @param reason           降级原因（用于埋点统计，不展示给用户）
 */
public record FallbackAnswer(String message, boolean showManualEntry, String reason) {
}
