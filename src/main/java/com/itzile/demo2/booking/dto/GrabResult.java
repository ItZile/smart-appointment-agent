package com.itzile.demo2.booking.dto;

import com.itzile.demo2.booking.domain.AppointmentStatus;
import java.time.OffsetDateTime;

public record GrabResult(String appointmentNo, Long scheduleId, AppointmentStatus status,
                         OffsetDateTime confirmDeadline, OffsetDateTime serverTime, boolean replayed) {}
