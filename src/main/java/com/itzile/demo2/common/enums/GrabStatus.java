package com.itzile.demo2.common.enums;

/**
 * 抢号结果。
 *
 * <p>★ 刻意用枚举而不是 boolean：
 * 抢号只有 3 种终态，"成功/失败"两态会把"约满"和"你已约过"混成一个 false，
 * 前端与 Agent 工具都得再猜一次。
 */
public enum GrabStatus {

    /** 抢到号源 */
    SUCCESS,

    /** 号源已满 / 排期停诊 */
    SOLD_OUT,

    /** 该用户已抢到该排期，本次是重复请求（幂等语义，非错误） */
    DUPLICATE
}
