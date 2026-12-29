package com.itzile.demo2.infra.security;

/**
 * 请求级用户上下文（ThreadLocal）。
 *
 * <p>★ 为什么用 ThreadLocal 而不是把 userId 当 Tool 参数传：
 * {@code @Tool} 方法的参数会**全部暴露给大模型**，模型能看到、也能改写。
 * 一旦把 userId 做成参数，Prompt 注入就可能让模型传一个别人的 id —— 直接越权。
 * 身份必须走"模型看不见的通道"，所以放在线程上下文里。
 *
 * <p>★ 注意两个约束：
 * <ol>
 *   <li>Tool 由模型回调，**与 Agent 请求同一个线程**，所以 ThreadLocal 能取到值；</li>
 *   <li>若将来把 Tool 丢进线程池执行，ThreadLocal 会丢 —— 那时必须改用
 *       Spring AI 的 {@code ToolContext} 显式传递（它是唯一不进 prompt 的传参通道）。</li>
 * </ol>
 */
public final class UserContext {

    private static final ThreadLocal<LoginUser> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(LoginUser user) {
        HOLDER.set(user);
    }

    public static LoginUser get() {
        return HOLDER.get();
    }

    public static void clear() {
        HOLDER.remove();
    }

    /** 未登录直接抛 401；Tool 内部调用它做最后一道校验 */
    public static LoginUser require() {
        LoginUser user = HOLDER.get();
        if (user == null || user.userId() == null) {
            throw new IllegalStateException("未登录或登录态已失效");
        }
        return user;
    }

    public static Long requireUserId() {
        return require().userId();
    }
}
