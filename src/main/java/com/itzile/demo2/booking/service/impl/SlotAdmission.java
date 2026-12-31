package com.itzile.demo2.booking.service.impl;

import com.itzile.demo2.booking.mapper.ScheduleMapper;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.config.properties.BookingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import static com.itzile.demo2.config.properties.BookingProperties.Admission.LUA;

/** Redis 预扣只控制进入热点行的流量，余量不足时仍需向主库核实。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SlotAdmission {
    private final StringRedisTemplate redis;
    private final ScheduleMapper schedules;
    private final BookingProperties props;
    private final Semaphore fallback = new Semaphore(16);
    private final AtomicLong retryAfter = new AtomicLong();
    private static final DefaultRedisScript<Long> SCRIPT = new DefaultRedisScript<>();
    static {
        SCRIPT.setLocation(new ClassPathResource("lua/slot_admission.lua"));
        SCRIPT.setResultType(Long.class);
    }

    enum Permit { RESERVED, CHECK_DB, DEGRADED }

    private long execute(Long sid, String op, Long uid, String key, String no, String left) {
        var result = redis.execute(SCRIPT, List.of("demo2:booking:{" + sid + "}:admission"),
                op, uid.toString(), key, no, left);
        if (result == null) throw new IllegalStateException("Redis 未返回预扣结果");
        return result;
    }

    void warm(Long sid, int left) {
        execute(sid, "warm", 0L, "", "", Integer.toString(left));
    }

    Permit reserve(Long sid, Long uid, String key, String no) {
        if (System.currentTimeMillis() >= retryAfter.get()) {
            try {
                long result = execute(sid,"reserve",uid,key,no,"");
                if (result == -2) {
                    Integer left = schedules.remaining(sid);
                    // 排期删除也可能有历史请求待重放，由占号事务统一判断版本失效或参数错误。
                    if (left == null) return Permit.CHECK_DB;
                    result = execute(sid,"reserve",uid,key,no,left.toString());
                }
                return result == 1 ? Permit.RESERVED : Permit.CHECK_DB;
            } catch (org.springframework.dao.DataAccessException | IllegalStateException ex) {
                retryAfter.set(System.currentTimeMillis()+2000);
                log.warn("预扣不可用，短暂降级到 MySQL: {}",ex.getMessage());
            }
        }
        if (!fallback.tryAcquire()) throw new BizException(ResultCode.RATE_LIMITED);
        return Permit.DEGRADED;
    }

    void finish(Permit permit) {
        if (permit == Permit.DEGRADED) fallback.release();
    }

    void release(Long sid, Long uid, String no) {
        if (props.getAdmission() == LUA) settle(sid,uid,no,"release");
    }

    void invalidate(Long sid, Long uid, String no) {
        settle(sid,uid,no,"invalidate");
    }

    private void settle(Long sid, Long uid, String no, String op) {
        try {
            execute(sid,op,uid,"",no,"");
        } catch (RuntimeException ex) {
            log.warn("快照更新失败，等待过期重建 scheduleId={} action={}",sid,op,ex);
        }
    }
}
