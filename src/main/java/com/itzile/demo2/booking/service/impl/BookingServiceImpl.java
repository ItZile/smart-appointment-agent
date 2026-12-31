package com.itzile.demo2.booking.service.impl;

import com.itzile.demo2.booking.domain.AppointmentStatus;
import com.itzile.demo2.booking.dto.AppointmentDetail;
import com.itzile.demo2.booking.dto.GrabResult;
import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.itzile.demo2.booking.mapper.ScheduleMapper;
import com.itzile.demo2.booking.service.BookingService;
import com.itzile.demo2.booking.service.DelayTaskService;
import com.itzile.demo2.booking.service.impl.SlotAdmission.Permit;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.config.properties.BookingProperties;
import com.itzile.demo2.config.properties.BookingProperties.Admission;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class BookingServiceImpl implements BookingService {
    private final SlotAdmission admission;
    private final ScheduleMapper scheduleMapper;
    private final BookingTransactions transactions;
    private final DelayTaskService delayTaskService;
    private final BookingProperties props;

    @Override
    public AppointmentDetail detail(Long userId, String no) {
        return transactions.detail(userId, no);
    }

    @Override
    public AppointmentDetail confirm(Long userId, String no) {
        return change(userId, no, AppointmentStatus.CONFIRMED);
    }

    @Override
    public AppointmentDetail cancel(Long userId, String no) {
        return change(userId, no, AppointmentStatus.CANCELLED);
    }

    private AppointmentDetail change(Long uid, String no, AppointmentStatus requested) {
        var result = transactions.change(uid, no, requested);
        if (props.getAdmission() == Admission.LUA && !result.status().occupiesSlot()) {
            admission.release(result.scheduleId(), uid, result.appointmentNo());
        }
        if (props.isAsyncSideEffectsEnabled() && result.status() != AppointmentStatus.PENDING) {
            try {
                delayTaskService.remove(result.appointmentNo(), result.scheduleId(), uid);
            } catch (RuntimeException ex) {
                log.warn("预约状态已提交，旧任务将按状态跳过 appointmentNo={}", no, ex);
            }
        }
        return result;
    }

    private static String normalize(String key) {
        if (key == null || !key.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new BizException(ResultCode.PARAM_ERROR, "请求键格式不正确");
        }
        // 与现有 MySQL 不区分大小写的唯一索引保持一致。
        return key.toLowerCase(Locale.ROOT);
    }

    @Override
    public GrabResult lookup(Long userId, String requestKey) {
        return transactions.lookup(userId, normalizeSelectionOrClientKey(requestKey));
    }

    // 冒号不属于普通抢号幂等键字符集，只有查询和服务端已校验的选择可以使用该命名空间。
    private static String normalizeSelectionOrClientKey(String key) {
        if (key != null && key.matches("agent:[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) return key;
        return normalize(key);
    }

    @Override
    public GrabResult grab(Long userId, Long scheduleId, String requestKey, int source, String previewVersion) {
        return doGrab(userId, scheduleId, requestKey == null ? null : normalize(requestKey), source, previewVersion);
    }

    @Override
    public GrabResult grabSelected(Long userId, ScheduleCandidate expected, String requestKey) {
        String key = normalizeSelectionOrClientKey(requestKey);
        if (expected.getPreviewVersion() == null) {
            // 旧会话的快照缺少版本，只允许重放已提交订单。
            var prior = transactions.replay(userId, expected.getScheduleId(), key);
            if (prior != null) return prior;
            throw new BizException(ResultCode.SELECTION_INVALID);
        }
        return doGrab(userId, expected.getScheduleId(), key, 3, expected.getPreviewVersion());
    }

    private GrabResult doGrab(Long userId, Long scheduleId, String requestKey, int source, String previewVersion) {
        String key = requestKey == null ? UUID.randomUUID().toString() : requestKey;
        if (props.getAdmission() == Admission.MYSQL && requestKey != null) {
            var prior = transactions.replay(userId, scheduleId, key);
            if (prior != null) return prior;
        }
        String no = UUID.randomUUID().toString().replace("-", "");
        Permit permit = props.getAdmission() == Admission.LUA
                ? admission.reserve(scheduleId,userId,key,no) : null;
        GrabResult result;
        try {
            if ((props.getAdmission() == Admission.READ_FIRST || permit == Permit.CHECK_DB
                    || permit == Permit.DEGRADED) && scheduleMapper.definitelyFull(scheduleId, userId, key, previewVersion)) {
                throw new BizException(ResultCode.SOLD_OUT);
            }
            result = transactions.hold(userId, scheduleId, key, source, no, previewVersion);
        } catch (DuplicateKeyException collision) {
            if (permit == Permit.RESERVED) admission.release(scheduleId,userId,no);
            var prior = transactions.replay(userId, scheduleId, key);
            if (prior != null) return prior;
            throw collision;
        } catch (BizException rejected) {
            if (permit == Permit.RESERVED) admission.release(scheduleId,userId,no);
            throw rejected;
        } catch (RuntimeException failure) {
            // 连接中断时提交结果可能未知，不直接加库存。下次从主库重新生成快照。
            if (permit == Permit.RESERVED) admission.invalidate(scheduleId,userId,no);
            throw failure;
        } finally {
            if (permit == Permit.DEGRADED) admission.finish(permit);
        }
        if (result.replayed()) {
            if (permit == Permit.RESERVED) admission.release(scheduleId,userId,no);
            return result;
        }
        // 独立 Bean 的事务已提交。即使 ZSet 不可用，数据库扫描仍可恢复。
        if (props.isAsyncSideEffectsEnabled() && result.status() == AppointmentStatus.PENDING) {
            try {
                delayTaskService.scheduleCancel(result.appointmentNo(), scheduleId, userId,
                        Duration.between(result.serverTime(), result.confirmDeadline()));
            } catch (RuntimeException ex) {
                log.warn("登记超时任务失败，等待数据库扫描 appointmentNo={}", result.appointmentNo(), ex);
            }
        }
        return result;
    }

    @Override
    public List<ScheduleCandidate> queryAvailable(String deptName, String doctorName,
                                                  LocalDate visitDate, int timePeriod) {
        // 查询逻辑本身很简单，值得说明的是它"查什么、不查什么"：
        // 只在可约的排期里找（status=1 且未约满），并且不返回 null 而是返回空列表，
        // 这样调用方可以直接 for 循环，不用到处判空。
        return scheduleMapper.findAvailable(deptName, doctorName, visitDate, timePeriod);
    }

    @Override
    public void preheat(Long scheduleId) {
        Integer left = scheduleMapper.remaining(scheduleId);
        if (left == null) throw new BizException(ResultCode.PARAM_ERROR, "排期不存在");
        admission.warm(scheduleId, left);
    }
}
