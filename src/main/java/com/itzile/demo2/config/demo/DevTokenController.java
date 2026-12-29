package com.itzile.demo2.config.demo;

import com.itzile.demo2.infra.security.JwtTokenProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【演示专用】签发测试用 JWT。
 *
 * <p>★ 真实项目这里应该是"校验账号密码 → 签发 token"，但那需要完整用户体系与 BCrypt。
 * 当前阶段做的是一件更聚焦的事：**把 JWT 的签发与校验链路真正跑通**，
 * 这样后面接真实登录时，只需要把"校验密码"这一步补上，其余（过滤器、上下文、切面）全部复用。
 *
 * <p>⛔ 仅在 {@code demo2.jwt.dev-token-enabled=true} 时注册，生产必须关闭。
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "demo2.jwt.dev-token-enabled", havingValue = "true")
public class DevTokenController {

    private final JwtTokenProvider jwtTokenProvider;

    @PostMapping("/dev-token")
    public Map<String, Object> devToken(@RequestParam Long userId,
                                       @RequestParam(defaultValue = "USER") String role) {
        String token = jwtTokenProvider.issue(userId, role);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("userId", userId);
        resp.put("role", role);
        resp.put("token", token);
        resp.put("tip", "在后续请求里加请求头 Authorization: Bearer <token>");
        return resp;
    }
}
