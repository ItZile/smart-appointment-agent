package com.itzile.demo2.booking.mapper;

import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AppointmentMapper {
    record Order(String appointmentNo, Long scheduleId, Long userId, int status,
                 LocalDateTime confirmDeadline) {}

    @Select("SELECT NOW(3)")
    @Options(flushCache = Options.FlushCachePolicy.TRUE)
    LocalDateTime databaseTime();

    @Select("""
            SELECT appointment_no, schedule_id, user_id, status, confirm_deadline
            FROM t_appointment WHERE user_id=#{userId} AND idempotency_key=#{key}
            """)
    Order findRequest(@Param("userId") Long userId, @Param("key") String key);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM t_appointment WHERE user_id=#{userId}
              AND schedule_id=#{sid} AND deleted_at='1970-01-01 00:00:00.000')
            """)
    boolean occupied(@Param("userId") Long userId, @Param("sid") Long sid);

    @Insert("""
            INSERT INTO t_appointment
                (appointment_no,user_id,schedule_id,doctor_id,department_id,
                 doctor_name,department_name,visit_date,slot_start,amount,
                 status,confirm_deadline,source,idempotency_key)
            SELECT #{no},#{userId},s.id,s.doctor_id,s.department_id,
                   d.doctor_name,dp.dept_name,s.work_date,s.slot_start,s.price,
                   6,#{deadline},#{source},#{key}
              FROM t_schedule s
              JOIN t_doctor d ON d.id=s.doctor_id
              JOIN t_department dp ON dp.id=s.department_id
             WHERE s.id=#{sid} AND #{deadline} > NOW(3)
            """)
    int insertPending(@Param("no") String no, @Param("userId") Long userId,
                      @Param("sid") Long sid, @Param("deadline") LocalDateTime deadline,
                      @Param("source") int source, @Param("key") String key);

    @Insert("""
            INSERT INTO t_outbox_event
              (event_id,aggregate_type,aggregate_id,event_type,payload,next_retry_at)
            VALUES (REPLACE(UUID(),'-',''),'APPOINTMENT',#{no},#{type},
                    JSON_OBJECT('appointmentNo',#{no},'scheduleId',#{sid},'userId',#{userId}),NOW(3))
            """)
    int appendEvent(@Param("no") String no, @Param("sid") Long sid,
                    @Param("userId") Long userId, @Param("type") String type);

    @Select("""
            SELECT appointment_no,schedule_id,user_id,status,confirm_deadline FROM t_appointment
             WHERE expiry_due_at<=NOW(3)
             ORDER BY expiry_due_at,id LIMIT #{limit}
            """)
    List<Order> overdue(int limit);

    // 每次领取独立提交。工作进程中断后，30 秒租期到期可再次领取。
    @Update("""
            UPDATE t_appointment SET expiry_token=#{token}, expiry_retry_at=NOW(3)+INTERVAL 30 SECOND
             WHERE appointment_no=#{no} AND expiry_due_at<=NOW(3) AND confirm_deadline<=NOW(3)
            """)
    int claimExpiry(@Param("no") String no, @Param("token") String token);

    @Select("""
            SELECT appointment_no,schedule_id,user_id,status,confirm_deadline FROM t_appointment
             WHERE appointment_no=#{no} AND expiry_token=#{token} AND status=6
            """)
    Order claimedOrder(@Param("no") String no, @Param("token") String token);

    // MySQL 单表 UPDATE 从左向右赋值，先用旧的失败次数计算退避秒数。
    @Update("""
            UPDATE t_appointment
               SET expiry_retry_at=TIMESTAMPADD(SECOND, 2 << expiry_failures, NOW(3)),
                   expiry_failures=expiry_failures+1, expiry_token=NULL
             WHERE appointment_no=#{no} AND status=6 AND expiry_token=#{token}
            """)
    int failExpiry(@Param("no") String no, @Param("token") String token);

    @Select("SELECT expiry_failures FROM t_appointment WHERE appointment_no=#{no}")
    int failures(String no);

    record Detail(String no, Long sid, String department, String doctor, LocalDateTime start,
                  int status, LocalDateTime deadline, LocalDateTime confirmedAt,
                  LocalDateTime cancelledAt, String reason, String expiryToken) {}

    String USER_ORDERS = """
            SELECT appointment_no,schedule_id,department_name,doctor_name,slot_start,status,
                   confirm_deadline,confirmed_at,cancel_time,cancel_reason,expiry_token
              FROM t_appointment WHERE user_id=#{uid}
            """;

    String OWN_ORDER = USER_ORDERS + " AND appointment_no=#{no}";

    @Select(USER_ORDERS + " ORDER BY id DESC LIMIT 30")
    List<Detail> recent(@Param("uid") Long uid);

    @Select(OWN_ORDER)
    Detail detail(@Param("uid") Long uid, @Param("no") String no);

    @Select(OWN_ORDER + " FOR UPDATE")
    Detail lockOrder(@Param("uid") Long uid, @Param("no") String no);

    @Update("""
            UPDATE t_appointment SET status=1,confirmed_at=#{now}
             WHERE appointment_no=#{no} AND user_id=#{uid} AND status=6
               AND confirm_deadline>#{now}
            """)
    int confirm(@Param("uid") Long uid, @Param("no") String no, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE t_appointment SET status=#{target},expiry_token=NULL,expiry_retry_at=NULL,cancel_time=#{now},deleted_at=#{now},
                   cancel_reason=IF(#{target}=5,'超时未确认','用户主动取消')
             WHERE appointment_no=#{no} AND user_id=#{uid} AND status=#{expected}
               AND ((#{target}=5 AND status=6 AND confirm_deadline<=#{now})
                 OR (#{target}=3 AND slot_start>#{now}
                    AND (status=1 OR (status=6 AND confirm_deadline>#{now}))))
            """)
    int release(@Param("uid") Long uid, @Param("no") String no, @Param("now") LocalDateTime now,
                @Param("expected") int expected, @Param("target") int target);
}
