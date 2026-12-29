package com.itzile.demo2.config;

import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步线程池配置。
 *
 * <p>★ 为什么要独立线程池而不复用默认的：
 * `@Async` 不指定执行器时会用 Spring Boot 的默认 `applicationTaskExecutor`，
 * 那个池子是给「所有异步任务」共用的。一旦短信服务超时（每个任务卡 5s），
 * 池子被占满，**抢号成功后的落库、缓存刷新等任务也会一起被饿死** ——
 * 这就是典型的「一个慢依赖拖垮整条链路」。
 * 给慢 I/O 单独一个池 + 独立队列，故障就被关在这个池子里（舱壁隔离）。
 */
@Slf4j
@Configuration
public class AsyncConfig {

    /**
     * 通知专用线程池（发短信/推送等慢 I/O）。
     *
     * <p>★ 拒绝策略刻意用 {@link ThreadPoolExecutor.AbortPolicy}，<b>不能用 CallerRunsPolicy</b>：
     * CallerRuns 会把任务退回「调用线程」执行 —— 而调用线程正是抢号请求线程，
     * 于是隔离当场失效，还顺便把主线程阻塞住，正好违背"严禁占用主线程"的要求。
     * 宁可丢弃通知（可补偿）也不能拖慢抢号。
     */
    @Bean("notifyExecutor")
    public ThreadPoolTaskExecutor notifyExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // 慢 I/O 池不用太大：线程多只会把下游（短信网关）打挂，反而放大超时
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(200);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("notify-");
        executor.setTaskDecorator(mdcTaskDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // 优雅停机：等待在途通知跑完，避免关服时丢一堆短信
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    /**
     * MDC 上下文传递。
     *
     * <p>★ MDC 底层是 ThreadLocal，**不会跨线程自动传递**。
     * 不装饰的话，异步任务日志里的 traceId 全是空的，链路直接断掉、线上没法排查。
     * 执行完必须 {@code MDC.clear()}：线程池会复用线程，不清就会把上一个任务的 traceId 串给下一个。
     */
    @Bean
    public TaskDecorator mdcTaskDecorator() {
        return runnable -> {
            Map<String, String> context = MDC.getCopyOfContextMap();
            // ★ 终检修复：只传 MDC 不够，**登录身份也必须一起传**。
            //   UserContext 同样是 ThreadLocal，异步线程里默认是空的；
            //   一旦有人在异步任务里调用 @Tool 或依赖身份的校验，会静默变成"未登录"。
            LoginUser user = UserContext.get();
            return () -> {
                try {
                    if (context != null) {
                        MDC.setContextMap(context);
                    }
                    if (user != null) {
                        UserContext.set(user);
                    }
                    runnable.run();
                } finally {
                    // ★ 线程池复用：两个 ThreadLocal 都必须清，
                    //   否则会把上一个任务的 traceId 和登录用户"串"给下一个任务（越权事故的经典来源）
                    MDC.clear();
                    UserContext.clear();
                }
            };
        };
    }
}
