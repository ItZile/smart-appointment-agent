package com.itzile.demo2.infra.mq;

import com.itzile.demo2.common.constant.MqConst;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/** 使用 Boot 的生产者和监听容器，统一读取 spring.kafka 配置。 */
@Configuration
public class KafkaConfig {
    @Bean
    public DefaultErrorHandler appointmentErrors(KafkaTemplate<Object,Object> kafka) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka,
                (record, ex) -> new TopicPartition(record.topic()+".DLT",record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        var handler = new DefaultErrorHandler(recoverer,new FixedBackOff(1000L,3));
        handler.setCommitRecovered(true);
        return handler;
    }

    @Bean
    public KafkaAdmin.NewTopics appointmentTopics() {
        return new KafkaAdmin.NewTopics(
                new NewTopic(AppointmentEvent.TOPIC,3,(short)1),
                new NewTopic(AppointmentEvent.TOPIC+".DLT",3,(short)1),
                new NewTopic(MqConst.TOPIC_APPOINTMENT_CREATED,3,(short)1),
                new NewTopic(MqConst.TOPIC_APPOINTMENT_CREATED_DLT,3,(short)1));
    }
}
