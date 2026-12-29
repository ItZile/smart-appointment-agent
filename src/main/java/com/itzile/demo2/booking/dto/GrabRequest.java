package com.itzile.demo2.booking.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Data;

/**
 * 抢号请求。
 *
 * <p>★ 这个 DTO 里【故意没有 userId】。
 * 身份必须来自登录态（后续是 JWT 里的 subject），
 * 绝不能由请求体传入 —— 否则就是"谁都能替别人挂号"，
 * 且将来封装成 Agent Tool 时，模型幻觉/被注入一个别人的 userId 会直接造成越权。
 */
@Data
public class GrabRequest {

    @NotNull(message = "scheduleId 不能为空")
    @Positive(message = "scheduleId 必须为正整数")
    private Long scheduleId;
}
