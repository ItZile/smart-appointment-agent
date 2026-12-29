package com.itzile.demo2.infra.mq;

import com.itzile.demo2.booking.event.AppointmentCreatedEvent;
import com.itzile.demo2.booking.mapper.AppointmentMapper;
import com.itzile.demo2.common.constant.MqConst;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/** 旧主题仅用于核对迁移前的消息。切换前必须先由旧版本排空，禁止在这里建单。 */
@Component
@ConditionalOnProperty(name = "demo2.booking.legacy-audit-enabled", havingValue = "true")
@RequiredArgsConstructor
public class AppointmentCreatedConsumer {
    private final AppointmentMapper orders;
    private final ObjectMapper json;

    @KafkaListener(topics = MqConst.TOPIC_APPOINTMENT_CREATED, groupId = MqConst.CONSUMER_GROUP)
    public void onMessage(String value, Acknowledgment ack) throws JsonProcessingException {
        var event = json.readValue(value, AppointmentCreatedEvent.class);
        var order = orders.findRequest(event.userId(), event.idempotencyKey());
        if (order == null || !order.appointmentNo().equals(event.appointmentNo())) {
            throw new IllegalStateException("待核对旧建单事件 " + event.eventId());
        }
        ack.acknowledge();
    }
}
