package com.itzile.demo2.booking.service;

import com.itzile.demo2.config.properties.BookingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.concurrent.RejectedExecutionException;

/**
 * 通知服务（短信/推送等慢 I/O）。
 *
 * <p>★ 全部方法 {@code @Async("notifyExecutor")}：
 * 慢 I/O 绝不能出现在抢号主线程或 Kafka 消费线程上，
 * 否则一个短信网关超时就能把整条链路拖住。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotifyService {

    private final BookingProperties props;

    /** 抢号成功通知 */
    @Async("notifyExecutor")
    public void notifyGrabSuccess(String appointmentNo, Long userId) {
        send("抢号成功", appointmentNo, userId);
    }

    /** 超时取消通知 */
    @Async("notifyExecutor")
    public void notifyExpired(String appointmentNo, Long userId) {
        send("预约超时已取消", appointmentNo, userId);
    }

    private void send(String scene, String appointmentNo, Long userId) {
        if (!props.isNotifyEnabled()) {
            return;
        }
        try {
            long start = System.currentTimeMillis();
            // 这里替换成真实短信网关调用；用 sleep 模拟 200ms 的慢 I/O
            Thread.sleep(200);
            log.info("[通知] {} 单号={} userId={} 耗时={}ms 线程={}",
                    scene, appointmentNo, userId,
                    System.currentTimeMillis() - start, Thread.currentThread().getName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[通知] 被中断 单号={}", appointmentNo);
        } catch (RejectedExecutionException e) {
            // 池满被拒：通知可丢，但不能反压到业务线程
            log.warn("[通知] 线程池已满，丢弃 单号={}", appointmentNo);
        } catch (Exception e) {
            // ★ 通知失败绝不能让上游感知：号已经抢到了，短信没发出去是次要问题
            log.error("[通知] 发送失败 单号={}", appointmentNo, e);
        }
    }
}
