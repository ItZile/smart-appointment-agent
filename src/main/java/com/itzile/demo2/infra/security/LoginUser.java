package com.itzile.demo2.infra.security;

/**
 * 当前登录用户（由 JWT 解析后放入请求上下文）。
 *
 * <p>★ 这是 Agent 层唯一可信的身份来源。
 * 大模型给出的任何 userId 都<b>不是</b>身份，它只是字符串。
 */
public record LoginUser(Long userId, String role, String agentSessionId) {

    public boolean hasRole(String expected) {
        return role != null && role.equalsIgnoreCase(expected);
    }

    public boolean isAdmin() {
        return hasRole("ADMIN");
    }
}
