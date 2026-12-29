package com.itzile.demo2.infra.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/**
 * JWT 签发与校验。
 *
 * <p>★ 版本坑（jjwt 0.12.x 与 0.11.x 不兼容，网上教程大多是 0.11 的）：
 * <ul>
 *   <li>0.11：{@code Jwts.parser().setSigningKey(String)}</li>
 *   <li>0.12：{@code Jwts.parser().verifyWith(SecretKey).build().parseSignedClaims(token)}</li>
 *   <li>0.11：{@code signWith(Key, SignatureAlgorithm.HS256)}（要显式传算法）</li>
 *   <li>0.12：{@code signWith(key)}（由 key 长度自动选算法）</li>
 * </ul>
 * 照抄老教程会直接编译不过。
 *
 * <p>★ 另一个必踩的坑：HS256 要求密钥 **≥ 256 bit（32 字节）**，
 * 否则启动或签发时抛 {@code WeakKeyException}。这里对配置做了长度校验。
 */
@Slf4j
@Component
public class JwtTokenProvider {

    private final SecretKey key;
    private final Duration ttl;

    public JwtTokenProvider(
            @Value("${demo2.jwt.secret}") String secret,
            @Value("${demo2.jwt.ttl-minutes:120}") long ttlMinutes) {

        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            // 明确失败而不是静默降级：弱密钥的 JWT 等于没有签名
            throw new IllegalStateException(
                    "demo2.jwt.secret 至少需要 32 字节（当前 " + bytes.length + " 字节），"
                            + "HS256 会抛 WeakKeyException");
        }
        this.key = Keys.hmacShaKeyFor(bytes);
        this.ttl = Duration.ofMinutes(ttlMinutes);
        log.info("JWT 初始化完成 ttl={} 分钟 密钥长度={} 字节", ttlMinutes, bytes.length);
    }

    /**
     * 签发 token。
     *
     * @param userId 用户 id（放进 subject）
     * @param role   角色 claim（用于工具级权限校验）
     */
    public String issue(Long userId, String role) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key)
                .compact();
    }

    /**
     * 校验并解析 token。
     *
     * @return 解析出的登录用户；token 非法/过期/签名为空时返回 {@code null}
     *         —— 由调用方决定"当作未登录"还是"返回 401"，本方法不抛异常
     */
    public LoginUser parse(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            Long userId = Long.valueOf(claims.getSubject());
            String role = claims.get("role", String.class);
            return new LoginUser(userId, (role == null || role.isBlank()) ? "USER" : role, null);
        } catch (Exception e) {
            // 过期、签名错、格式错都归为"未登录"，不把细节抛给前端（避免探测）
            log.debug("JWT 校验失败: {}", e.getMessage());
            return null;
        }
    }
}
