package com.itzile.demo2.booking.event;

/**
 * 预约创建成功事件。
 *
 * <p>★ 用 record 而不是 class：事件是**不可变的消息载体**，
 * 一旦发出就不该被修改，也不需要 setter。顺带省掉几十行 getter/setter 样板。
 *
 * <p>★ 事件里只放「下游重构数据所需的最小信息」，不放整个实体对象：
 * 事件是长期契约，塞进整个实体后，实体改字段就会连带破坏所有消费者。
 *
 * @param eventId        事件唯一 id（消费端幂等键，重投时必须不变）
 * @param appointmentNo  业务单号（Kafka key，保证同单落到同一分区 → 有序）
 * @param userId         就诊人
 * @param scheduleId     排期 id
 * @param idempotencyKey 落库用的幂等键（写进 t_appointment.uk_idem）
 * @param source         来源：1 小程序 2 窗口 3 Agent 4 电话
 * @param occurredAt     事件发生时间戳（毫秒）
 */
public record AppointmentCreatedEvent(
        String eventId,
        String appointmentNo,
        Long userId,
        Long scheduleId,
        String idempotencyKey,
        int source,
        long occurredAt) {

    public static AppointmentCreatedEvent of(String eventId, String appointmentNo, Long userId,
                                             Long scheduleId, String idempotencyKey, int source) {
        return new AppointmentCreatedEvent(eventId, appointmentNo, userId, scheduleId,
                idempotencyKey, source, System.currentTimeMillis());
    }
}
