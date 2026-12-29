package com.itzile.demo2.agent.service;

import com.itzile.demo2.agent.dto.FallbackAnswer;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Agent 降级兜底。
 *
 * <p>★ 核心原则：**AI 可以不可用，挂号不能停。**
 * 任何一次大模型失败，都必须给用户一条明确的"下一步动作"，
 * 而不是一句"服务异常请稍后再试"——那等于把用户赶走。
 *
 * <p>★ 为什么按异常类型分别给话术，而不是统一一句话：
 * 用户可感知的原因不同，引导也不同：
 * 限流 → 让他稍等（还能继续用 AI）；
 * 熔断/超时 → 直接引导手动挂号（别让他干等）。
 */
@Slf4j
@Service
public class AgentFallbackService {

    /** 手动挂号入口的文案，统一从这里取，便于全局改口径 */
    public static final String MANUAL_ENTRY = "点击下方「手动挂号」自行选择科室与医生";

    private static final String MSG_RATE_LIMIT =
            "您的问题有点快，我这边需要缓一下，请稍等几秒再问。也可以" + MANUAL_ENTRY + "。";

    private static final String MSG_TIMEOUT =
            "AI 响应超时了，为避免耽误您就诊，" + MANUAL_ENTRY + "，号源是实时同步的。";

    private static final String MSG_CIRCUIT_OPEN =
            "AI 服务正在恢复中，" + MANUAL_ENTRY + "，不影响您正常挂号。";

    private static final String MSG_OVERLOAD =
            "当前咨询人数较多，" + MANUAL_ENTRY + "，或稍后再来问我。";

    private static final String MSG_UNKNOWN =
            "系统开小差了，" + MANUAL_ENTRY + "，给您添麻烦了。";

    /**
     * 把异常翻译成兜底话术。
     *
     * <p>★ 这个方法就是 Resilience4j {@code fallbackMethod} 的落点：
     * <pre>{@code
     * @RateLimiter(name = "agentChat", fallbackMethod = "chatFallback")
     * @CircuitBreaker(name = "agentChat", fallbackMethod = "chatFallback")
     * @TimeLimiter(name = "agentChat", fallbackMethod = "chatFallback")
     * public String chat(String question) { ... }
     *
     * public String chatFallback(String question, Throwable ex) {
     *     return agentFallbackService.fallback(ex).message();
     * }
     * }</pre>
     * 注意 fallbackMethod 的签名必须与原方法一致并在最后多一个 Throwable 参数，
     * 写错了不会报错，只会在真正熔断时抛 NoSuchMethod —— 属于上线才发现的坑。
     */
    public FallbackAnswer fallback(Throwable ex) {
        if (ex == null) {
            return new FallbackAnswer(MSG_UNKNOWN, true, "NULL");
        }
        // 限流：Retry 之后常见，说明用户/全局 QPS 超阈值
        if (ex instanceof RequestNotPermitted) {
            log.warn("[Agent降级] 触发限流", ex);
            return new FallbackAnswer(MSG_RATE_LIMIT, true, "RATE_LIMITED");
        }
        // 熔断打开：下游持续失败，直接快速失败，别再把请求压过去
        if (ex instanceof CallNotPermittedException) {
            log.warn("[Agent降级] 熔断已打开", ex);
            return new FallbackAnswer(MSG_CIRCUIT_OPEN, true, "CIRCUIT_OPEN");
        }
        // 舱壁满：并发槽被占满
        if (ex instanceof BulkheadFullException) {
            log.warn("[Agent降级] 舱壁已满", ex);
            return new FallbackAnswer(MSG_OVERLOAD, true, "BULKHEAD_FULL");
        }
        // 超时：TimeLimiter / HTTP 客户端超时
        if (ex instanceof TimeoutException
                || ex.getClass().getSimpleName().contains("Timeout")) {
            log.warn("[Agent降级] 调用超时", ex);
            return new FallbackAnswer(MSG_TIMEOUT, true, "TIMEOUT");
        }
        // 线程池拒绝：说明通知/推理线程池已满
        if (ex instanceof TaskRejectedException) {
            log.warn("[Agent降级] 线程池拒绝", ex);
            return new FallbackAnswer(MSG_OVERLOAD, true, "REJECTED");
        }
        log.error("[Agent降级] 未分类异常", ex);
        return new FallbackAnswer(MSG_UNKNOWN, true, "UNKNOWN");
    }

    /**
     * 通用的"带兜底执行"包装：把大模型调用塞进来，失败自动降级。
     *
     * <p>★ 注意只吞"可降级的失败"（限流/超时/熔断/过载），
     * 其它异常仍然要往外抛 —— 否则真正的代码 bug 会被降级话术掩盖，
     * 表现成"AI 永远在说系统开小差"，永远查不到根因。
     *
     * <p>★ 实现上不能直接 multi-catch {@code TimeoutException}：
     * 它是**检查型异常**，而 {@link Supplier#get()} 不声明任何检查型异常，
     * 编译器会判定"这个 catch 分支永远不可能进入"而报错。
     * 所以这里统一 catch {@code RuntimeException}，再用类型判断筛。
     */
    public String callWithFallback(Supplier<String> llmCall) {
        try {
            return llmCall.get();
        } catch (RuntimeException e) {
            if (isDegradable(e)) {
                return fallback(e).message();
            }
            throw e;
        }
    }

    /** 判断这个异常是否属于"可以给用户兜底话术"的那一类 */
    public boolean isDegradable(Throwable e) {
        return e instanceof RequestNotPermitted
                || e instanceof CallNotPermittedException
                || e instanceof BulkheadFullException
                || e instanceof TimeoutException
                || e instanceof TaskRejectedException
                || e.getClass().getSimpleName().contains("Timeout");
    }
}
