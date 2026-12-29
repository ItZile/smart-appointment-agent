package com.itzile.demo2.infra.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itzile.demo2.infra.mq.mapper.OutboxMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 领取、发送、回写分开执行，等待 Kafka 时不持有数据库连接或行锁。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name="demo2.booking.outbox.enabled", havingValue="true", matchIfMissing=true)
public class AppointmentEventProducer {
    private final OutboxMapper outbox;
    private final KafkaTemplate<Object,Object> kafka;
    private final ObjectMapper json;

    @Scheduled(fixedDelayString="${demo2.booking.outbox.poll-ms:1000}")
    public void poll() {
        for (var event : outbox.due(50)) {
            try {
                deliver(event);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                log.error("投递状态写入失败，待租期恢复 eventId={}",event.eventId(),ex);
            }
        }
    }

    public void deliver(AppointmentEvent event) throws InterruptedException {
        String id = event.eventId();
        String token = UUID.randomUUID().toString().replace("-","");
        if (outbox.claim(id,token) != 1) return;
        try {
            kafka.send(AppointmentEvent.TOPIC,event.appointmentNo(),json.writeValueAsString(event))
                    .get(20, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            throw ex;
        } catch (Exception ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (outbox.failed(id,token,cause.getClass().getSimpleName()) == 1) {
                if (outbox.status(id) == 2) log.error("Outbox 重试耗尽 eventId={}",id,ex);
                else log.warn("Outbox 投递失败，等待退避 eventId={} error={}",id,cause.toString());
            }
            return;
        }
        if (outbox.sent(id,token) != 1) log.warn("Broker 已确认，领取令牌已失效 eventId={}",id);
    }
}
