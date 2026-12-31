package com.itzile.demo2.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.itzile.demo2.agent.dto.ChatReply;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** 只有对话使用这个有界线程池。选择、占号、确认、取消都不经过模型。 */
@Component
@Slf4j
final class AgentChatIsolation {
    private final MeterRegistry meters;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor deadlines;
    private final CircuitBreaker breaker;
    private final int timeoutMs;

    AgentChatIsolation(MeterRegistry meters,
                       @Value("${demo2.agent.max-concurrent:8}") int concurrency,
                       @Value("${demo2.agent.model-timeout-ms:12000}") int timeoutMs,
                       @Value("${demo2.agent.breaker-window:10}") int window,
                       @Value("${demo2.agent.open-wait-ms:30000}") int waitMs) {
        if (concurrency < 1 || timeoutMs < 1 || window < 1 || waitMs < 1) {
            throw new IllegalArgumentException("Agent 并发数、模型超时、熔断窗口和等待时间必须为正数");
        }
        this.meters = meters;
        this.timeoutMs = timeoutMs;
        workers = new ThreadPoolExecutor(concurrency, concurrency, 0, MILLISECONDS,
                new SynchronousQueue<>(), new CustomizableThreadFactory("agent-chat-"),
                new ThreadPoolExecutor.AbortPolicy());
        deadlines = new ScheduledThreadPoolExecutor(1, new CustomizableThreadFactory("agent-deadline-"));
        deadlines.setRemoveOnCancelPolicy(true);
        breaker = CircuitBreaker.of("triage", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(window).minimumNumberOfCalls(window).failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofMillis(waitMs))
                .permittedNumberOfCallsInHalfOpenState(1).build());
        meters.gauge("agent.model.active", workers, ThreadPoolExecutor::getActiveCount);
    }

    @FunctionalInterface
    interface Work {
        void run(Turn turn) throws JsonProcessingException;
    }

    CompletionStage<ChatReply> submit(String cid, Work work) {
        var turn = new Turn(cid);
        try {
            workers.execute(() -> {
                try {
                    work.run(turn);
                } catch (RuntimeException | JsonProcessingException ex) {
                    log.warn("对话处理失败 type={}", ex.getClass().getSimpleName());
                    turn.fail("processing_error");
                }
            });
        } catch (RejectedExecutionException busy) {
            turn.fail("busy");
        }
        return turn.answer;
    }

    CompletionStage<ChatReply> disabled(String cid) {
        count("disabled");
        return CompletableFuture.completedFuture(unavailable(cid));
    }

    private void count(String outcome) {
        meters.counter("agent.chat.requests", "outcome", outcome).increment();
    }

    private static ChatReply unavailable(String cid) {
        return new ChatReply(cid, ChatReply.Kind.UNAVAILABLE,
                "智能对话暂不可用，请通过排期查询入口手动选择号源。", List.of(), null);
    }

    final class Turn {
        private final String cid;
        private final CompletableFuture<ChatReply> answer = new CompletableFuture<>();

        private Turn(String cid) { this.cid = cid; }

        void success(ChatReply reply) {
            count("success");
            answer.complete(reply);
        }

        private void fail(String outcome) {
            count(outcome);
            answer.complete(unavailable(cid));
        }

        @FunctionalInterface
        interface Interpret {
            ChatReply apply(AssistantMessage output) throws JsonProcessingException;
        }

        // 只有拿到有效模型回复且抢在超时之前的工作线程才可继续查库、提交会话。
        void invoke(Supplier<AssistantMessage> request, Interpret interpret) throws JsonProcessingException {
            if (!breaker.tryAcquirePermission()) {
                fail("open");
                return;
            }
            long start = System.nanoTime();
            var decided = new AtomicBoolean();
            Runnable timeout = () -> {
                if (decided.compareAndSet(false, true)) {
                    breaker.onError(System.nanoTime() - start, NANOSECONDS, new TimeoutException());
                    fail("timeout");
                }
            };
            var timer = deadlines.schedule(timeout, timeoutMs, MILLISECONDS);
            AssistantMessage message = null;
            RuntimeException failure = null;
            try {
                message = request.get();
                if (message == null || (!message.hasToolCalls() &&
                        (message.getText() == null || message.getText().isBlank()))) {
                    failure = new IllegalStateException("模型返回为空");
                }
            } catch (RuntimeException ex) {
                failure = ex;
            } finally {
                timer.cancel(false);
            }
            long elapsed = System.nanoTime() - start;
            if (elapsed >= MILLISECONDS.toNanos(timeoutMs)) timeout.run();
            // 底层 HTTP 可能在截止时间后才结束。此时只释放本线程，不解析、不再计数。
            if (!decided.compareAndSet(false, true)) return;
            if (failure != null) {
                breaker.onError(elapsed, NANOSECONDS, failure);
                fail("model_error");
                return;
            }
            breaker.onSuccess(elapsed, NANOSECONDS);
            success(interpret.apply(message));
        }
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
        deadlines.shutdownNow();
    }
}
