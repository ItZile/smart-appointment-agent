package com.itzile.demo2.booking.service.impl;

import com.itzile.demo2.booking.mapper.AppointmentMapper;
import com.itzile.demo2.booking.service.DelayTaskService;
import com.itzile.demo2.common.constant.RedisKeyConst;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;

/**
 * 基于 Redis ZSet 的延时取消实现。
 *
 * <p>ZSet 的两条特性正好当延时队列用：
 * <ul>
 *   <li>member 唯一 → 同一张单重复登记只会更新 score，不会堆积重复任务</li>
 *   <li>按 score 有序 → {@code rangeByScore(0, now)} 就是"所有已到期的任务"，
 *       不需要遍历整个集合，也不像 List 那样只能先进先出</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DelayTaskServiceImpl implements DelayTaskService {

    private final StringRedisTemplate redis;
    private final AppointmentMapper appointmentMapper;

    private final BookingTransactions transactions;
    private final SlotAdmission admission;

    private static String member(String appointmentNo, Long scheduleId, Long userId) {
        return appointmentNo + "|" + scheduleId + "|" + userId;
    }

    @Override
    public void scheduleCancel(String appointmentNo, Long scheduleId, Long userId, Duration delay) {
        long deadline = System.currentTimeMillis() + delay.toMillis();
        // score = 到期时间戳；member 唯一，重复登记只是覆盖 score
        redis.opsForZSet().add(RedisKeyConst.delayZSetKey(),
                member(appointmentNo, scheduleId, userId), deadline);
        log.debug("登记延时取消 appointmentNo={} 到期时间={}", appointmentNo, deadline);
    }

    @Override
    public void remove(String appointmentNo, Long scheduleId, Long userId) {
        Long removed = redis.opsForZSet()
                .remove(RedisKeyConst.delayZSetKey(), member(appointmentNo, scheduleId, userId));
        log.debug("移除延时取消 appointmentNo={} removed={}", appointmentNo, removed);
    }

    @Override
    public int pollAndCancel(int batchSize) {
        int count = 0;
        // 两种来源共用 MySQL 领取条件，旧提醒不能绕开退避时间。
        try {
            Set<String> items = redis.opsForZSet().rangeByScore(RedisKeyConst.delayZSetKey(),
                    0, System.currentTimeMillis(), 0, batchSize);
            if (items != null && !items.isEmpty()) {
                for (String item : items) {
                    String[] parts = item.split("[|]", -1);
                    if (parts.length == 3 && !parts[0].isBlank() && parts[0].length() <= 32) {
                        // Redis 只提供单号提示，用户和排期均从订单读取。
                        count += process(parts[0]);
                    } else {
                        log.warn("忽略格式错误的过期提醒");
                    }
                }
                redis.opsForZSet().remove(RedisKeyConst.delayZSetKey(), items.toArray());
            }
        } catch (RuntimeException ex) {
            log.warn("ZSet 读取或清理失败，继续数据库扫描: {}", ex.getMessage());
        }

        for (var order : appointmentMapper.overdue(batchSize)) {
            count += process(order.appointmentNo());
        }
        return count;
    }

    private int process(String no) {
        String token = UUID.randomUUID().toString().replace("-", "");
        AppointmentMapper.Order order;
        try {
            if (appointmentMapper.claimExpiry(no, token) != 1) return 0;
            order = appointmentMapper.claimedOrder(no, token);
            if (order == null || !transactions.expireClaimed(order.appointmentNo(),
                    order.scheduleId(), order.userId(), token)) return 0;
        } catch (RuntimeException failure) {
            // 业务事务已回滚，独立记录失败。数据库无法写入时依靠租期恢复。
            try {
                if (appointmentMapper.failExpiry(no, token) == 1) {
                    int failures = appointmentMapper.failures(no);
                    if (failures >= 6) {
                        log.error("过期处理重试耗尽，需人工核查 appointmentNo={}", no, failure);
                    } else {
                        log.warn("过期处理失败，已退避 appointmentNo={} failures={}", no, failures, failure);
                    }
                } else {
                    log.warn("未持有有效过期任务，等待下一轮检查 appointmentNo={}", no, failure);
                }
            } catch (RuntimeException recordFailure) {
                failure.addSuppressed(recordFailure);
                log.error("无法记录过期失败，等待数据库恢复 appointmentNo={}", no, failure);
            }
            return 0;
        }
        admission.release(order.scheduleId(), order.userId(), order.appointmentNo());
        // EXPIRED 事件与库存同时提交，通知由 Kafka 消费端统一处理。
        return 1;
    }
}
