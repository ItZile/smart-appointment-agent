package com.itzile.demo2.infra.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 工具权限声明。
 *
 * <p>★ 只放在 {@code @Tool} 方法上，由 {@link ToolSecurityAspect} 拦截。
 * 语义：<b>没有显式声明权限的 Tool 一律视为"仅需登录"</b>，
 * 而需要管理员能力（如改价、停诊、代他人取消）的 Tool 必须显式写 {@code roles = "ADMIN"}。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RequireToolPermission {

    /** 允许的角色；为空 = 只要登录即可 */
    String[] roles() default {};

    /**
     * 是否记录审计日志。
     *
     * <p>★ 所有"写操作"的 Tool 都应置 true：
     * 一旦出现 Prompt 注入导致误下单，需要能复原"哪个用户、什么参数、什么时候"调用的。
     */
    boolean audit() default false;
}
