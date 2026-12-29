package com.itzile.demo2.infra.mq;

/** 只传事件标识，通知归属由数据库中的预约单决定。 */
public record AppointmentEvent(String eventId, String appointmentNo, String eventType) {
    public static final String TOPIC = "demo2.appointment.lifecycle.v1";
    public static final String GROUP = "demo2-appointment-notices-v1";
}
