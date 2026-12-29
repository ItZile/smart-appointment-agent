package com.itzile.demo2.common.result;

import lombok.Getter;

/**
 * 统一返回码。
 *
 * <p>★ 抢号相关的码单独占 1001+ 段：Agent 工具需要靠它决定"下一步怎么说话"，
 * 不能所有失败都塞一个 500，否则模型无法区分"约满了"和"系统崩了"。
 */
@Getter
public enum ResultCode {

    SUCCESS(0, "ok"),
    PARAM_ERROR(400, "参数不合法"),
    UNAUTHORIZED(401, "未登录或身份已过期"),

    /** 号源已被抢完 / 排期停诊 */
    SOLD_OUT(1001, "该时段号源已约满"),
    /** 该用户已抢到该排期（重复请求，属正常业务态，不是错误） */
    DUPLICATE_REQUEST(1002, "您已预约该时段，请勿重复提交"),

    REQUEST_KEY_CONFLICT(1003, "该请求键已用于其他排期"),
    REQUEST_NOT_FOUND(1004, "暂未查到已提交的预约，请使用原请求键重试"),

    APPOINTMENT_NOT_FOUND(1005, "未找到该预约"),
    APPOINTMENT_STATE_CONFLICT(1006, "当前状态或时间不允许该操作"),
    SELECTION_INVALID(1007, "排期选择已失效，请重新查号并核对"),

    /** 触发限流（HTTP 语义对应 429 Too Many Requests） */
    RATE_LIMITED(429, "操作过于频繁，请稍后再试"),

    SYSTEM_ERROR(500, "系统繁忙，请稍后重试");

    private final int code;
    private final String msg;

    ResultCode(int code, String msg) {
        this.code = code;
        this.msg = msg;
    }
}
