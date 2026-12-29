package com.itzile.demo2.booking.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itzile.demo2.booking.controller.NoticeController;
import com.itzile.demo2.common.exception.GlobalExceptionHandler;
import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.UserContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import com.itzile.demo2.infra.mq.*;
import com.itzile.demo2.infra.mq.mapper.OutboxMapper;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.springframework.kafka.test.utils.KafkaTestUtils;

import java.time.Duration;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.awaitility.Awaitility.await;

final class OutboxChecks {
    static void verify(JdbcTemplate db, AnnotationConfigApplicationContext parent) throws Exception {
        var mapper = parent.getBean(OutboxMapper.class);
        var first = mapper.due(1).get(0);
        String id = first.eventId();
        assertEquals(1,mapper.claim(id,"old"));
        assertEquals(0,mapper.claim(id,"other"));
        db.update("UPDATE t_outbox_event SET next_retry_at=NOW(3) WHERE event_id=?",id);
        assertEquals(1,mapper.claim(id,"new"));
        assertEquals(0,mapper.sent(id,"old"));
        assertEquals(0,mapper.failed(id,"old","stale"));
        assertEquals(1,mapper.failed(id,"new","test"));

        var broker = new EmbeddedKafkaKraftBroker(1,3,AppointmentEvent.TOPIC,AppointmentEvent.TOPIC+".DLT");
        broker.afterPropertiesSet();
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.setParent(parent);
            var yaml = new YamlPropertiesFactoryBean();
            yaml.setResources(new ClassPathResource("application.yml"));
            var props = yaml.getObject();
            props.put("spring.kafka.bootstrap-servers",broker.getBrokersAsString());
            ctx.getEnvironment().getPropertySources().addFirst(new PropertiesPropertySource("isolated",props));
            ctx.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            ctx.register(KafkaConfig.class, KafkaAutoConfiguration.class, AppointmentEventProducer.class,
                    AppointmentNoticeConsumer.class);
            ctx.refresh();
            KafkaTemplate<Object,Object> kafka = ctx.getBean(KafkaTemplate.class);
            var broken = new KafkaTemplate<Object,Object>(kafka.getProducerFactory()) {
                @Override public CompletableFuture<SendResult<Object,Object>> send(String topic,Object key,Object value) {
                    return CompletableFuture.failedFuture(new IllegalStateException("simulated outage"));
                }
            };
            var failedSender = new AppointmentEventProducer(mapper,broken,new ObjectMapper());
            for (int i=0;i<5;i++) {
                db.update("UPDATE t_outbox_event SET next_retry_at=NOW(3) WHERE event_id=?",id);
                failedSender.deliver(first);
            }
            assertEquals(2,mapper.status(id));
            assertFalse(mapper.due(100).contains(first));
            db.update("UPDATE t_outbox_event SET status=0,retry_count=0,next_retry_at=NOW(3) WHERE event_id=?",id);
            var sender = ctx.getBean(AppointmentEventProducer.class);
            int total = db.queryForObject("SELECT COUNT(*) FROM t_outbox_event",Integer.class);
            for (int i=0;i<10 && !mapper.due(1).isEmpty();i++) sender.poll();
            assertEquals(total,db.queryForObject("SELECT COUNT(*) FROM t_outbox_event WHERE status=1",Integer.class));
            await().atMost(Duration.ofSeconds(35)).untilAsserted(() ->
                    assertEquals(total,db.queryForObject("SELECT COUNT(*) FROM t_appointment_notice",Integer.class)));
            assertTrue(db.queryForObject("SELECT COUNT(*) FROM t_appointment_notice WHERE visible=0",Integer.class)>0);
            var mvc = MockMvcBuilders.standaloneSetup(new NoticeController(mapper))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            String url = "/api/booking/notices";
            try {
                mvc.perform(get(url)).andExpect(jsonPath("$.code").value(401));
                UserContext.set(new LoginUser(980L,"USER","test"));
                mvc.perform(get(url)).andExpect(jsonPath("$.data.length()").value(1))
                        .andExpect(jsonPath("$.data[0].eventType").value("EXPIRED"));
                UserContext.set(new LoginUser(99999L,"USER","test"));
                mvc.perform(get(url)).andExpect(jsonPath("$.data.length()").value(0));
            } finally {
                UserContext.clear();
            }

            // 同一分区先重放再投递坏消息，读到 DLT 后验证前面的重放没有新增通知。
            kafka.send(AppointmentEvent.TOPIC,first.appointmentNo(),new ObjectMapper().writeValueAsString(first)).get(10,TimeUnit.SECONDS);
            kafka.send(AppointmentEvent.TOPIC,first.appointmentNo(),"bad-json").get(10,TimeUnit.SECONDS);
            var readerProps = KafkaTestUtils.consumerProps("test-dlt","false",broker);
            try (var reader = new KafkaConsumer<>(readerProps,new StringDeserializer(),new StringDeserializer())) {
                broker.consumeFromAnEmbeddedTopic(reader,AppointmentEvent.TOPIC+".DLT");
                var dead = KafkaTestUtils.getSingleRecord(reader,AppointmentEvent.TOPIC+".DLT",Duration.ofSeconds(30));
                assertEquals("bad-json",dead.value());
            }
            assertEquals(total,db.queryForObject("SELECT COUNT(*) FROM t_appointment_notice",Integer.class));
            System.out.println("Outbox verified: sent="+total+" receipts="+total+" DLT=1");
        } finally {
            broker.destroy();
        }
    }
}
