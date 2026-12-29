package com.itzile.demo2.booking.domain;

import java.time.LocalDateTime;
import java.util.Objects;

/** 编号与 t_appointment.status 对齐。状态判断使用行锁获取后的数据库时间。 */
public enum AppointmentStatus {
    CONFIRMED(1), COMPLETED(2), CANCELLED(3), NO_SHOW(4), EXPIRED(5), PENDING(6);

    private final int code;

    AppointmentStatus(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static AppointmentStatus fromCode(int code) {
        for (var status : values()) {
            if (status.code == code) return status;
        }
        throw new IllegalArgumentException("未知预约状态 " + code);
    }

    public boolean occupiesSlot() {
        return this != CANCELLED && this != EXPIRED;
    }

    /** 只判断状态和时间，归属校验、幂等返回和条件更新由交易服务负责。 */
    public boolean canTransitionTo(AppointmentStatus target, LocalDateTime now,
                                   LocalDateTime deadline, LocalDateTime slotStart) {
        Objects.requireNonNull(target);
        Objects.requireNonNull(now);
        Objects.requireNonNull(slotStart);
        return switch (this) {
            case PENDING -> {
                if (deadline == null || deadline.isAfter(slotStart)) {
                    throw new IllegalArgumentException("待确认订单的截止时间无效");
                }
                yield now.isBefore(deadline)
                        ? target == CONFIRMED || target == CANCELLED
                        : target == EXPIRED;
            }
            case CONFIRMED -> now.isBefore(slotStart)
                    ? target == CANCELLED
                    : target == COMPLETED || target == NO_SHOW;
            case COMPLETED, CANCELLED, NO_SHOW, EXPIRED -> false;
        };
    }
}
