package com.itzile.demo2.booking.task;

import com.itzile.demo2.booking.service.DelayTaskService;
import com.itzile.demo2.config.properties.BookingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 延时取消轮询任务。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "demo2.booking.delay-cancel", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class AppointmentTimeoutTask {

    private final DelayTaskService delayTaskService;
    private final BookingProperties props;

    /**
     * 轮询 ZSet 中已到期的任务。
     *
     * <p>★ 用 {@code fixedDelay} 而不是 {@code fixedRate}：
     * fixedRate 是「按固定频率触发」，上一轮还没跑完就再起一轮，
     * 一旦某轮变慢就会任务堆积、多个轮询并发抢同一批数据。
     * fixedDelay 是「上一轮结束后再等 N 毫秒」，天然不会重叠。
     *
     * <p>★ 整个方法必须自己 try-catch：Spring 的定时任务线程一旦抛出未捕获异常，
     * 后续调度可能被取消，表面现象就是「定时任务莫名其妙不跑了」。
     */
    @Scheduled(fixedDelayString = "${demo2.booking.delay-cancel.poll-interval-ms:1000}",
            initialDelayString = "${demo2.booking.delay-cancel.initial-delay-ms:5000}")
    public void poll() {
        try {
            int cancelled = delayTaskService.pollAndCancel(props.getDelayCancelBatchSize());
            if (cancelled > 0) {
                log.info("本轮超时取消 {} 单", cancelled);
            }
        } catch (Exception e) {
            log.error("延时取消轮询异常（已捕获，不影响后续调度）", e);
        }
    }
}
