package com.itzile.demo2.agent.dto;

import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;

/**
 * 预约工具的参数对象（**已规范化之后**的参数，不是模型给的原始字符串）。
 *
 * <p>★ 为什么要有这个中间对象：
 * 模型给的是自然语言（"明天上午"），直接拿去查库一定查不到。
 * 必须先由 {@code TimeExpressionParser} 转成日期 + 时段，
 * 再用 Hibernate Validator 统一校验一遍业务边界 ——
 * 校验的对象应该是"准备执行的真实参数"，而不是"模型的原话"。
 */
public record MakeAppointmentCommand(

        @NotBlank(message = "科室名称不能为空")
        String deptName,

        @NotBlank(message = "医生姓名不能为空")
        String doctorName,

        @NotNull(message = "就诊日期不能为空")
        @FutureOrPresent(message = "就诊日期不能早于今天")
        LocalDate visitDate,

        /** 1 上午 2 下午 3 夜间 0 不限 */
        @Min(value = 0, message = "时段取值非法")
        @Max(value = 3, message = "时段取值非法")
        int timePeriod) {
}
