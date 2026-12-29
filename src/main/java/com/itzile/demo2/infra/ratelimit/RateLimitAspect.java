package com.itzile.demo2.infra.ratelimit;

import com.itzile.demo2.common.constant.RedisKeyConst;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 滑动窗口限流切面。
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class RateLimitAspect {

    private final StringRedisTemplate redis;

    /**
     * ★ 脚本在类加载期加载一次：每次请求都 new 会重复读文件、重复算 SHA1。
     * 返回类型 Long —— 0 放行，>0 需要等待的毫秒数。
     */
    private static final DefaultRedisScript<Long> SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>();

    static {
        SLIDING_WINDOW_SCRIPT.setLocation(new ClassPathResource("lua/sliding_window.lua"));
        SLIDING_WINDOW_SCRIPT.setResultType(Long.class);
    }

    @Around("@annotation(limiter)")
    public Object around(ProceedingJoinPoint pjp, RateLimiter limiter) throws Throwable {
        String identity = resolveIdentity();
        if (identity == null) {
            // 拿不到身份就别拦：真正的未登录校验由业务/鉴权层负责，
            // 限流层不该变成"因为没登录所以全拒绝"的错误入口
            log.debug("[限流] 无法识别身份，跳过限流 method={}", pjp.getSignature().getName());
            return pjp.proceed();
        }

        String name = limiter.name().isEmpty() ? pjp.getSignature().getName() : limiter.name();
        String key = RedisKeyConst.rateLimitKey(name, identity);
        long now = System.currentTimeMillis();
        // ★ member 必须全局唯一，否则同一用户的第 2 次请求只会更新 score，计数永远不涨
        String member = now + ":" + ThreadLocalRandom.current().nextInt(1_000_000);

        long waitMs;
        try {
            Long r = redis.execute(SLIDING_WINDOW_SCRIPT, List.of(key),
                    String.valueOf(now),
                    String.valueOf(limiter.windowMs()),
                    String.valueOf(limiter.limit()),
                    member);
            waitMs = (r == null) ? 0L : r;
        } catch (Exception e) {
            // ★ 限流是"保护措施"，不是业务正确性的一环。
            //   Redis 故障时放行（fail-open）：宁可短时失去保护，也不能把正常用户全拒掉。
            //   若业务要求"宁可拒绝也不超发"，这里应改成 fail-close —— 这是必须显式做的取舍。
            log.error("[限流] Redis 异常，本次放行（fail-open）key={}", key, e);
            return pjp.proceed();
        }

        if (waitMs > 0) {
            String msg = limiter.message().isEmpty()
                    ? "操作过于频繁，请 " + Math.max(1, (waitMs + 999) / 1000) + " 秒后再试"
                    : limiter.message();
            log.warn("[限流] 拒绝 identity={} method={} waitMs={}", identity, name, waitMs);
            throw new BizException(ResultCode.RATE_LIMITED, msg);
        }

        return pjp.proceed();
    }

    /**
     * 身份解析优先级：
     * <ol>
     *   <li>{@code UserContext} —— 由 {@code UserContextFilter} 统一填充（接 JWT 后唯一可信来源）；</li>
     *   <li>客户端 IP —— 未登录流量也要限，否则换个身份头就能无限刷。</li>
     * </ol>
     *
     * <p>★ 终检修复：原实现自己读 {@code X-User-Id} 头。
     * 那样"身份从哪来"的逻辑散落在两处（限流切面 + 业务），
     * 而且等于默认信任一个**客户端可随意篡改**的头 —— 攻击者每次换一个 id 就能绕过限流。
     * 现在只认 {@code UserContext}，头部信任收敛到 Filter 一处，将来换 JWT 只改 Filter。
     */
    private String resolveIdentity() {
        LoginUser user = UserContext.get();
        if (user != null && user.userId() != null) {
            return "u:" + user.userId();
        }
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return null;
        }
        return "ip:" + clientIp(request);
    }

    private HttpServletRequest currentRequest() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            return sra.getRequest();
        }
        return null;
    }

    /** 取真实客户端 IP：经过 Nginx 时 getRemoteAddr() 只会拿到代理地址 */
    private String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }
}
