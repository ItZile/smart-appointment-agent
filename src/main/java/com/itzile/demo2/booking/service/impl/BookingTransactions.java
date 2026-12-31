package com.itzile.demo2.booking.service.impl;

import com.itzile.demo2.booking.domain.AppointmentStatus;
import com.itzile.demo2.booking.dto.GrabResult;
import com.itzile.demo2.booking.mapper.AppointmentMapper;
import com.itzile.demo2.booking.mapper.ScheduleMapper;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.config.properties.BookingProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.itzile.demo2.booking.dto.AppointmentDetail;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import static com.itzile.demo2.booking.domain.AppointmentStatus.*;
import java.util.List;
import java.util.UUID;

/** 占号和释放都先锁排期，再修改订单。事务内只访问 MySQL。 */
@Service
@RequiredArgsConstructor
public class BookingTransactions {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final ScheduleMapper schedules;
    private final AppointmentMapper orders;
    private final BookingProperties props;

    /** 仅重放已提交的订单，包含已取消和过期的历史记录。 */
    public GrabResult lookup(Long userId, String key) {
        var prior = orders.findRequest(userId, key);
        if (prior == null) return null;
        return new GrabResult(prior.appointmentNo(), prior.scheduleId(), AppointmentStatus.fromCode(prior.status()),
                prior.confirmDeadline() == null ? null : prior.confirmDeadline().atZone(ZONE).toOffsetDateTime(),
                orders.databaseTime().atZone(ZONE).toOffsetDateTime(), true);
    }

    public GrabResult replay(Long userId, Long sid, String key) {
        var result = lookup(userId, key);
        if (result != null && !sid.equals(result.scheduleId())) {
            throw new BizException(ResultCode.REQUEST_KEY_CONFLICT);
        }
        return result;
    }

    // 等待排期行锁后须能看见前一个事务刚提交的预约。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public GrabResult hold(Long userId, Long sid, String key, int source) {
        return hold(userId, sid, key, source, UUID.randomUUID().toString().replace("-", ""));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public GrabResult hold(Long userId, Long sid, String key, int source, String no) {
        return hold(userId, sid, key, source, no, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public GrabResult hold(Long userId, Long sid, String key, int source, String no, String previewVersion) {
        var slot = schedules.lockSlot(sid);
        var prior = replay(userId, sid, key);
        if (prior != null) return prior;
        if (slot == null) {
            if (previewVersion != null) throw new BizException(ResultCode.SELECTION_INVALID);
            throw new BizException(ResultCode.PARAM_ERROR, "排期不存在");
        }
        Boolean valid = schedules.lockAndCheckSelection(sid, previewVersion);
        if (valid == null && previewVersion == null) throw new IllegalStateException("排期关联的医生或科室缺失");
        if (!Boolean.TRUE.equals(valid)) throw new BizException(ResultCode.SELECTION_INVALID);
        var now = orders.databaseTime();
        if (orders.occupied(userId, sid)) throw new BizException(ResultCode.DUPLICATE_REQUEST);
        if (!slot.isAfter(now)) {
            if (previewVersion != null) throw new BizException(ResultCode.SELECTION_INVALID);
            throw new BizException(ResultCode.PARAM_ERROR, "该时段已经开始");
        }
        if (schedules.decreaseStock(sid) != 1) throw new BizException(ResultCode.SOLD_OUT);

        var deadline = now.plusMinutes(props.getConfirmTimeoutMinutes());
        if (deadline.isAfter(slot)) deadline = slot;
        requireOne(orders.insertPending(no, userId, sid, deadline, source, key), "预约快照写入失败");
        requireOne(orders.appendEvent(no, sid, userId, "HELD"), "占号事件写入失败");
        return new GrabResult(no, sid, AppointmentStatus.PENDING,
                deadline.atZone(ZONE).toOffsetDateTime(), now.atZone(ZONE).toOffsetDateTime(), false);
    }

    public List<AppointmentDetail> recent(Long uid) {
        var rows = orders.recent(uid);
        var now = orders.databaseTime();
        return rows.stream().map(row -> view(row, now)).toList();
    }

    public AppointmentDetail detail(Long uid, String no) {
        var row = owned(uid, no);
        return view(row, orders.databaseTime());
    }

    private AppointmentMapper.Detail owned(Long uid, String no) {
        var row = orders.detail(uid, no);
        if (row == null) throw new BizException(ResultCode.APPOINTMENT_NOT_FOUND);
        return row;
    }

    /** 确认也可能发现已超时，统一按排期、订单顺序加锁，以便当场归还。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppointmentDetail change(Long uid, String no, AppointmentStatus requested) {
        if (requested != CONFIRMED && requested != CANCELLED) throw new IllegalArgumentException();
        var original = owned(uid, no);
        var row = lock(uid, original.no(), original.sid());
        if (row == null) throw new BizException(ResultCode.APPOINTMENT_NOT_FOUND);
        // 必须在锁等待结束之后取时。SQL 与状态机共享这一个数据库时间。
        var now = orders.databaseTime();
        var status = fromCode(row.status());
        if (status == PENDING && !now.isBefore(row.deadline())) {
            transition(uid, row, now, EXPIRED);
        } else if (status.canTransitionTo(requested, now, row.deadline(), row.start())) {
            transition(uid, row, now, requested);
        } else {
            return view(row, now);
        }
        return view(owned(uid, row.no()), now);
    }

    @Transactional
    public boolean expire(String no, Long sid, Long userId) {
        return expireClaimed(no, sid, userId, null);
    }

    @Transactional
    public boolean expireClaimed(String no, Long sid, Long userId, String token) {
        var row = lock(userId, no, sid);
        if (row == null || row.status() != PENDING.code() || !java.util.Objects.equals(token, row.expiryToken())) return false;
        var now = orders.databaseTime();
        if (!now.isBefore(row.deadline())) return transition(userId, row, now, EXPIRED);
        return false;
    }

    private AppointmentMapper.Detail lock(Long uid, String no, Long sid) {
        if (schedules.lockSlot(sid) == null) throw new IllegalStateException("排期缺失");
        var row = orders.lockOrder(uid, no);
        return row != null && sid.equals(row.sid()) ? row : null;
    }

    private boolean transition(Long uid, AppointmentMapper.Detail row, LocalDateTime now,
                               AppointmentStatus target) {
        if (target == CONFIRMED) {
            requireOne(orders.confirm(uid, row.no(), now), "确认状态更新失败");
        } else {
            requireOne(orders.release(uid, row.no(), now, row.status(), target.code()), "释放状态更新失败");
            requireOne(schedules.restoreStock(row.sid()), "号源归还失败");
        }
        requireOne(orders.appendEvent(row.no(), row.sid(), uid, target.name()), "状态事件写入失败");
        return true;
    }

    private AppointmentDetail view(AppointmentMapper.Detail row, LocalDateTime now) {
        var status = fromCode(row.status());
        return new AppointmentDetail(row.no(), row.sid(), row.department(), row.doctor(), offset(row.start()),
                status, offset(row.deadline()), offset(row.confirmedAt()), offset(row.cancelledAt()),
                row.reason(), offset(now), status.canTransitionTo(CONFIRMED, now, row.deadline(), row.start()),
                status.canTransitionTo(CANCELLED, now, row.deadline(), row.start()));
    }

    private static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : time.atZone(ZONE).toOffsetDateTime();
    }

    private static void requireOne(int rows, String message) {
        if (rows != 1) throw new IllegalStateException(message);
    }
}
