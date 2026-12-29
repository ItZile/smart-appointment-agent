package com.itzile.demo2.infra.security;

import com.itzile.demo2.agent.tool.ToolReplies;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/**
 * Tool 安全切面：校验登录态与角色，拦截越权调用。
 *
 * <p>★ 为什么拦截点在 Tool 而不是 Controller：
 * Agent 的入口是对话，攻击面在于"模型被诱导去调某个工具"。
 * 所以校验必须贴着工具本身，而不是假设所有调用都经过某个 HTTP 路由。
 *
 * <p>★ 为什么返回话术而不是抛异常：
 * 抛异常会中断模型的这一轮推理，用户只会看到一条 500 或空回复；
 * 返回一段文字则让模型有机会向用户解释"需要登录 / 无权限"，
 * 体验和可观测性都更好。真正的鉴权失败语义由 HTTP 层决定，这里只做工具级防线。
 */
@Slf4j
@Aspect
@Component
public class ToolSecurityAspect {

    @Around("@annotation(permission)")
    public Object guard(ProceedingJoinPoint pjp, RequireToolPermission permission) throws Throwable {
        String tool = pjp.getSignature().getName();
        LoginUser user = UserContext.get();

        // ① 登录态校验
        if (user == null || user.userId() == null) {
            log.warn("[工具拦截] 未登录调用 tool={}", tool);
            return ToolReplies.NEED_LOGIN;
        }

        // ② 角色校验（防 Prompt 注入诱导普通用户调用管理员能力）
        if (!allowed(user, permission.roles())) {
            log.warn("[工具拦截] 越权调用 tool={} userId={} role={} required={}",
                    tool, user.userId(), user.role(), Arrays.toString(permission.roles()));
            return ToolReplies.FORBIDDEN;
        }

        // ③ 写操作审计：埋点"谁在什么时候用什么参数调了写工具"
        if (permission.audit()) {
            log.info("[工具审计] tool={} userId={} args={}", tool, user.userId(), brief(pjp.getArgs()));
        }

        return pjp.proceed();
    }

    private boolean allowed(LoginUser user, String[] roles) {
        if (roles == null || roles.length == 0) {
            return true;
        }
        for (String role : roles) {
            if (user.hasRole(role)) {
                return true;
            }
        }
        return false;
    }

    /** 参数可能很长（模型会塞整段文本），截断避免日志爆炸 */
    private String brief(Object[] args) {
        String s = Arrays.toString(args);
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }
}
