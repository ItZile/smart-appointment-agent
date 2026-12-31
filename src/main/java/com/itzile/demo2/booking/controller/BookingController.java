package com.itzile.demo2.booking.controller;

import com.itzile.demo2.booking.dto.GrabRequest;
import com.itzile.demo2.booking.dto.AppointmentDetail;
import com.itzile.demo2.booking.domain.AppointmentStatus;
import com.itzile.demo2.booking.service.BookingService;
import com.itzile.demo2.booking.dto.GrabResult;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.infra.ratelimit.RateLimiter;
import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.UserContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 抢号接口。
 */
@RestController
@RequestMapping("/api/booking")
@RequiredArgsConstructor
public class BookingController {

    private final BookingService bookingService;

    @RateLimiter(name = "bookingGrab", limit = 1, windowMs = 1000L)
    @PostMapping("/grab")
    public R<GrabResult> grab(@Valid @RequestBody GrabRequest request,
                              @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        LoginUser user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        return R.ok(bookingService.grab(user.userId(), request.getScheduleId(), key, 1, request.getPreviewVersion()));
    }

    /** 写请求响应丢失时，按本人请求键查询，不重新提交抢号。 */
    @GetMapping("/grab/result")
    @RateLimiter(name = "bookingResult", limit = 5, windowMs = 1000L)
    public R<GrabResult> result(@RequestHeader(value = "Idempotency-Key", required = false) String key) {
        LoginUser user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        var prior = bookingService.lookup(user.userId(), key);
        return prior == null ? R.fail(ResultCode.REQUEST_NOT_FOUND) : R.ok(prior);
    }

    @GetMapping("/appointments/{no}")
    public R<AppointmentDetail> detail(@PathVariable("no") String no) {
        return R.ok(bookingService.detail(currentUserId(), no));
    }

    @PostMapping("/appointments/{no}/confirm")
    public R<AppointmentDetail> confirm(@PathVariable("no") String no) {
        return outcome(bookingService.confirm(currentUserId(), no), AppointmentStatus.CONFIRMED);
    }

    @PostMapping("/appointments/{no}/cancel")
    public R<AppointmentDetail> cancel(@PathVariable("no") String no) {
        return outcome(bookingService.cancel(currentUserId(), no), AppointmentStatus.CANCELLED);
    }

    private Long currentUserId() {
        LoginUser user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        return user.userId();
    }

    // 到期释放已经提交，返回冲突时携带真实状态，避免把过期误报为确认成功。
    private R<AppointmentDetail> outcome(AppointmentDetail detail, AppointmentStatus requested) {
        if (detail.status() == requested) return R.ok(detail);
        R<AppointmentDetail> conflict = R.fail(ResultCode.APPOINTMENT_STATE_CONFLICT);
        conflict.setData(detail);
        return conflict;
    }

    @PostMapping("/admin/preheat/{scheduleId}")
    public R<Void> preheat(@PathVariable Long scheduleId) {
        bookingService.preheat(scheduleId);
        return R.ok();
    }
}
