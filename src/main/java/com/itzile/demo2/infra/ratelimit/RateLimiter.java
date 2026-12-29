package com.itzile.demo2.infra.ratelimit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 滑动窗口限流注解。
 *
 * <p>★ 与 Resilience4j 的 {@code @RateLimiter} 的区别（别搞混）：
 * 那个是**单机内存**信号量、固定周期补充令牌；这个是**基于 Redis ZSet 的分布式滑动窗口**，
 * 多实例部署时共享同一份计数。抢号场景必须用后者，否则 3 台机器 = 3 倍实际放行量。
 *
 * <p>★ 本注解按 <b>userId</b> 维度限流（登录态优先，其次 X-User-Id，最后退化为 IP），
 * 目的是"防单个用户脚本刷单"，不是"保护服务器总容量"——
 * 全局限流应该放在网关/入口过滤器层，两者解决不同问题。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimiter {

    /** 限流命名空间，用于拼 Redis key；默认取方法名 */
    String name() default "";

    /** 窗口内允许的最大请求数 */
    int limit() default 1;

    /** 窗口长度（毫秒） */
    long windowMs() default 1000L;

    /** 自定义超限提示；为空时使用默认文案 */
    String message() default "";
}
