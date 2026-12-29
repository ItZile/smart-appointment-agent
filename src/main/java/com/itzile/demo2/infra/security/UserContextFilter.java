package com.itzile.demo2.infra.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 请求级身份注入（JWT 优先，兼容占位头）。
 *
 * <p>★ 终检补上的缺口：原来只有 {@code DemoController} 会往 {@code UserContext} 里塞身份，
 * 生产链路（Controller → Agent Tool → AOP 鉴权）**根本没人填这个上下文**，
 * 结果是所有 Tool 都返回"请先登录"。这不是安全加固，是功能缺陷。
 *
 * <p>★ 身份来源收敛到<b>这一个类</b>：
 * <ol>
 *   <li>优先解析 {@code Authorization: Bearer <jwt>}（生产路径）；</li>
 *   <li>JWT 缺失且 {@code trust-header-identity=true} 时，退化到 {@code X-User-Id} 头
 *       （仅本地演示，避免每次改请求都去签 token）。</li>
 * </ol>
 *
 * <p>⚠️ 生产必须把 {@code demo2.security.trust-header-identity} 置 false，
 * 否则任何人伪造一个 X-User-Id 就能冒充别人。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)   // 必须在业务与切面之前填充上下文
@RequiredArgsConstructor
public class UserContextFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    /** 是否允许退化为信任客户端头（默认 false；demo profile 打开） */
    @Value("${demo2.security.trust-header-identity:false}")
    private boolean trustHeaderIdentity;

    private static final String HEADER_AUTH = "Authorization";
    private static final String BEARER = "Bearer ";
    private static final String HEADER_USER = "X-User-Id";
    private static final String HEADER_ROLE = "X-User-Role";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        try {
            LoginUser user = fromJwt(request);
            if (user == null && trustHeaderIdentity) {
                user = fromHeader(request);
            }
            if (user != null) {
                UserContext.set(user);
            }
            filterChain.doFilter(request, response);
        } finally {
            // ★ 必须清：Tomcat 线程复用，不清会把上一个请求的用户带给下一个请求（越权）
            UserContext.clear();
        }
    }

    private LoginUser fromJwt(HttpServletRequest request) {
        String auth = request.getHeader(HEADER_AUTH);
        if (auth == null || !auth.startsWith(BEARER)) {
            return null;
        }
        return jwtTokenProvider.parse(auth.substring(BEARER.length()).trim());
    }

    private LoginUser fromHeader(HttpServletRequest request) {
        String rawUserId = request.getHeader(HEADER_USER);
        if (rawUserId == null || rawUserId.isBlank()) {
            return null;
        }
        try {
            Long userId = Long.valueOf(rawUserId.trim());
            String role = request.getHeader(HEADER_ROLE);
            return new LoginUser(userId, (role == null || role.isBlank()) ? "USER" : role.trim(), null);
        } catch (NumberFormatException e) {
            log.debug("X-User-Id 非法，按未登录处理: {}", rawUserId);
            return null;
        }
    }
}
