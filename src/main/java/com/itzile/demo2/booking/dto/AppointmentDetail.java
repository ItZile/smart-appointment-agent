package com.itzile.demo2.booking.dto;

import com.itzile.demo2.booking.domain.AppointmentStatus;
import java.time.OffsetDateTime;

public record AppointmentDetail(String appointmentNo, Long scheduleId, String departmentName,
                                String doctorName, OffsetDateTime slotStart, AppointmentStatus status,
                                OffsetDateTime confirmDeadline, OffsetDateTime confirmedAt,
                                OffsetDateTime cancelTime, String cancelReason, OffsetDateTime serverTime,
                                boolean canConfirm, boolean canCancel) {}
