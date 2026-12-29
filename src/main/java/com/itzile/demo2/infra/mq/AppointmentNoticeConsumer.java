package com.itzile.demo2.infra.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class AppointmentNoticeConsumer {
    private final NoticeWriter writer;
    private final ObjectMapper json;

    @KafkaListener(topics=AppointmentEvent.TOPIC, groupId=AppointmentEvent.GROUP)
    public void consume(ConsumerRecord<String,String> record, Acknowledgment ack) throws JsonProcessingException {
        var event = json.readValue(record.value(), AppointmentEvent.class);
        if (event == null || record.key() == null || !record.key().equals(event.appointmentNo())) {
            throw new IllegalArgumentException("消息键与预约单号不匹配");
        }
        writer.accept(event);
        ack.acknowledge();
    }
}
