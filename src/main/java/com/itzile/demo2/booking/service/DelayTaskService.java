package com.itzile.demo2.booking.service;

import java.time.Duration;

/**
 * 延时取消任务（基于 Redis ZSet）。
 */
public interface DelayTaskService {

    /**
     * 抢号成功后登记一条「待确认」延时任务。
     *
     * @param appointmentNo 业务单号
     * @param scheduleId    排期 id（超时后要归还它的库存）
     * @param userId        用户 id（归还库存时要移除去重标记）
     * @param delay         多久后未确认即取消
     */
    void scheduleCancel(String appointmentNo, Long scheduleId, Long userId, Duration delay);

    /** 用户主动确认/取消时，把这条延时任务摘掉（否则会重复取消） */
    void remove(String appointmentNo, Long scheduleId, Long userId);

    /**
     * 扫描并取消已到期的任务。
     *
     * @param batchSize 单批上限（★ 必须限量：定时任务不能一次把整个 ZSet 拉出来，会打爆内存与 DB）
     * @return 本批实际取消的条数
     */
    int pollAndCancel(int batchSize);
}
