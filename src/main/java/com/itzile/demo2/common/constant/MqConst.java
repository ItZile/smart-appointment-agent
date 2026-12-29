package com.itzile.demo2.common.constant;

import java.time.Duration;

/**
 * Kafka 相关常量。
 */
public final class MqConst {

    private MqConst() {
    }

    /** 预约创建成功事件。★ 单分区数 >= 3，key 用 appointmentNo 保证同单有序 */
    public static final String TOPIC_APPOINTMENT_CREATED = "demo2.appointment.created";

    /**
     * 死信 topic。
     *
     * <p>★ 终检补上：原实现重试 3 次后由 error handler 兜住并**静默丢弃**，
     * 毒消息既不重试也不落盘，事后无从查证。有 DLT 至少能保住消息本体，供人工排查与重放。
     */
    public static final String TOPIC_APPOINTMENT_CREATED_DLT = "demo2.appointment.created.DLT";

    /** 消费组 */
    public static final String CONSUMER_GROUP = "demo2-appointment";

    /** 消费幂等键前缀：demo2:mq:idem:{eventId} */
    public static final String IDEM_KEY_PREFIX = "demo2:mq:idem:";

    /**
     * 幂等键 TTL：24h。
     *
     * <p>★ 必须显著大于「消息可能被重投的时间窗口」。
     * 若 TTL 比 Kafka 的 retention/重复投递窗口还短，重复消息在 key 过期后又能被处理一次 → 幂等失效。
     */
    public static final Duration IDEM_TTL = Duration.ofHours(24);
}
