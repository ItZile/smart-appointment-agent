package com.itzile.demo2.booking.service;

import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.itzile.demo2.booking.dto.GrabResult;

import com.itzile.demo2.booking.dto.AppointmentDetail;
import java.time.LocalDate;
import java.util.List;

/**
 * 抢号服务。
 *
 * <p>★ 单独定义接口不只是"面向接口编程"的教条：
 * 后续 Agent 的 Tool 只需要依赖这个接口就能复用整条抢号链路，
 * 从而天然继承限流/幂等/扣减/补偿，不会出现"工具自己写一套扣减"的绕过。
 */
public interface BookingService {

    /**
     * 查询可预约号源。
     *
     * <p>只返回"未停诊且未约满"的排期，按开始时间升序，最多 5 条。
     *
     * @param deptName   科室名称
     * @param doctorName 医生姓名
     * @param visitDate  就诊日期
     * @param timePeriod 时段 1上午/2下午/3夜间，0 表示不限
     * @return 可预约号源列表；无匹配时返回空列表（不返回 null）
     */
    List<ScheduleCandidate> queryAvailable(String deptName, String doctorName,
                                           LocalDate visitDate, int timePeriod);

    AppointmentDetail detail(Long userId, String no);

    AppointmentDetail confirm(Long userId, String no);

    AppointmentDetail cancel(Long userId, String no);

    GrabResult lookup(Long userId, String requestKey);

    default GrabResult grab(Long userId, Long scheduleId, String requestKey, int source) {
        return grab(userId, scheduleId, requestKey, source, null);
    }

    GrabResult grab(Long userId, Long scheduleId, String requestKey, int source, String previewVersion);

    GrabResult grabSelected(Long userId, ScheduleCandidate expected, String requestKey);

    /** 兼容演示脚本，仅在缺失时初始化 Lua 快照，不能覆盖在途凭证。 */
    void preheat(Long scheduleId);
}
