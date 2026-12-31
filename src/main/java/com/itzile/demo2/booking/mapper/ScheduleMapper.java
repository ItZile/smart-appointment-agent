package com.itzile.demo2.booking.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.itzile.demo2.booking.entity.Schedule;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 排期 Mapper。
 */
@Mapper
public interface ScheduleMapper extends BaseMapper<Schedule> {

    String ACTIVE_DOCTOR = """
            d.consult_status=1 AND d.deleted_at='1970-01-01 00:00:00.000'
            AND dp.status=1 AND dp.id=d.department_id
            """;

    // 页面与 Agent 共用同一快照。余号和更新时间随库存变化，不属于用户核对的预约条件。
    String PREVIEW_VERSION = """
            SHA2(JSON_ARRAY(s.id, s.doctor_id, s.department_id, d.doctor_name, dp.dept_name,
                            dp.location, s.work_date, s.time_period, s.slot_start, s.slot_end, s.price), 256)
            """;

    record ClinicRow(long doctorId, String doctorName, int title, String specialty, String deptName,
                     String location, Long scheduleId, String slotStart, BigDecimal price,
                     Integer remain, String previewVersion) {}

    // 保留当天没有排班的医生，区分未排班与已约满。
    @Select("""
            SELECT d.id, d.doctor_name, d.title, d.specialty, dp.dept_name, dp.location,
                   s.id AS schedule_id, DATE_FORMAT(s.slot_start, '%Y-%m-%dT%H:%i:%s') AS slot_start,
                   s.price, CASE WHEN s.status=3 THEN 0 ELSE s.total_slots - s.booked_slots END AS remain,
                   CASE WHEN s.id IS NOT NULL THEN
            """ + PREVIEW_VERSION + """
                   END AS previewVersion
              FROM t_doctor d JOIN t_department dp ON dp.id=d.department_id
              LEFT JOIN t_schedule s ON s.doctor_id=d.id AND s.department_id=dp.id
               AND s.work_date=#{day} AND s.status IN (1,3) AND s.slot_start>NOW(3)
             WHERE
            """ + ACTIVE_DOCTOR + """
             ORDER BY d.id,s.slot_start
            """)
    List<ClinicRow> clinic(@Param("day") LocalDate day);

    @Select("SELECT total_slots-booked_slots FROM t_schedule WHERE id=#{sid}")
    Integer remaining(Long sid);

    // 仅在同一快照确认已满、无重放、无本人占号时，才跳过写事务。
    @Select("""
            SELECT EXISTS(
              SELECT 1 FROM t_schedule s
              JOIN t_doctor d ON d.id=s.doctor_id
              JOIN t_department dp ON dp.id=s.department_id
              WHERE s.id=#{sid} AND s.status=1 AND
            """ + ACTIVE_DOCTOR + """
                AND (#{version} IS NULL OR
            """ + PREVIEW_VERSION + """
                     = #{version})
                AND s.slot_start>NOW(3) AND s.booked_slots>=s.total_slots
                AND NOT EXISTS(SELECT 1 FROM t_appointment a
                  WHERE a.user_id=#{uid} AND a.idempotency_key=#{key})
                AND NOT EXISTS(SELECT 1 FROM t_appointment a
                  WHERE a.user_id=#{uid} AND a.schedule_id=s.id
                    AND a.deleted_at='1970-01-01 00:00:00.000'))
            """)
    boolean definitelyFull(@Param("sid") Long sid, @Param("uid") Long uid, @Param("key") String key,
                           @Param("version") String version);

    @Select("SELECT slot_start FROM t_schedule WHERE id=#{sid} FOR UPDATE")
    java.time.LocalDateTime lockSlot(Long sid);

    // 先取得排期行锁，再对医生、科室加共享锁直到事务结束。旧请求不带版本也要验证出诊资格。
    @Select("""
            SELECT
            """ + ACTIVE_DOCTOR + """
                AND (#{version} IS NULL OR
                     (s.status IN (1,3) AND s.slot_start>NOW(3) AND
            """ + PREVIEW_VERSION + """
                      = #{version})) AS valid
            FROM t_schedule s
            JOIN t_doctor d ON d.id=s.doctor_id
            JOIN t_department dp ON dp.id=s.department_id
            WHERE s.id=#{sid}
            FOR SHARE
            """)
    Boolean lockAndCheckSelection(@Param("sid") Long sid, @Param("version") String version);

    @Update("UPDATE t_schedule SET booked_slots=booked_slots-1 WHERE id=#{sid} AND booked_slots>0")
    int restoreStock(Long sid);

    // 行锁串行化同排期的业务检查，条件更新独立保护容量上限。
    @Update("""
            UPDATE t_schedule
               SET booked_slots = booked_slots + 1
             WHERE id = #{scheduleId}
               AND status = 1 AND slot_start > NOW(3)
               AND booked_slots < total_slots
            """)
    int decreaseStock(@Param("scheduleId") Long scheduleId);

    /**
     * Agent 工具专用：按「科室名 + 医生名 + 日期 + 时段」查可约号源。
     *
     * <p>★ 为什么按名字查、而不是让模型直接给 scheduleId：
     * 模型根本不可能知道真实的排期 id，它只会**编一个**。
     * 让模型给"人名/科室名"这类它擅长的语义信息，再由我们翻译成 id，
     * 是把"幻觉"关在参数解析环节，而不是让它污染数据库。
     *
     * <p>★ {@code timePeriod = 0} 表示不限时段：用 {@code (0 = param OR col = param)} 处理，
     * 避免写两个 XML 分支。同时只查 {@code status=1 AND booked_slots < total_slots}，
     * 把明显没号的排期先筛掉，减少模型收到"约满了"的次数。
     */
    @Select("""
            SELECT s.id                          AS scheduleId,
                   s.doctor_id                   AS doctorId,
                   s.department_id               AS departmentId,
                   s.price                       AS price,
                   dp.dept_name                  AS deptName,
                   d.doctor_name                 AS doctorName,
                   s.work_date                   AS visitDate,
                   s.time_period                 AS timePeriod,
                   s.slot_start                  AS slotStart,
                   (s.total_slots - s.booked_slots) AS remain,
            """ + PREVIEW_VERSION + """
                   AS previewVersion
              FROM t_schedule s
              JOIN t_doctor d     ON d.id = s.doctor_id
              JOIN t_department dp ON dp.id = s.department_id
             WHERE
            """ + ACTIVE_DOCTOR + """
               AND s.status = 1 AND s.slot_start > NOW(3)
               AND s.booked_slots < s.total_slots
               AND dp.dept_name = #{deptName}
               AND d.doctor_name = #{doctorName}
               AND s.work_date = #{visitDate}
               AND (#{timePeriod} = 0 OR s.time_period = #{timePeriod})
             ORDER BY s.slot_start ASC
             LIMIT 5
            """)
    List<ScheduleCandidate> findAvailable(@Param("deptName") String deptName,
                                          @Param("doctorName") String doctorName,
                                          @Param("visitDate") LocalDate visitDate,
                                          @Param("timePeriod") int timePeriod);

    // 重试按订单快照核对意图，不能要求该排期现在仍有余号。
    @Select("""
            SELECT EXISTS(SELECT 1 FROM t_appointment a
              JOIN t_schedule s ON s.id=a.schedule_id
             WHERE a.user_id=#{userId} AND a.appointment_no=#{no}
               AND a.department_name=#{dept} AND a.doctor_name=#{doctor}
               AND a.visit_date=#{day} AND (#{period}=0 OR s.time_period=#{period}))
            """)
    boolean matchesAppointment(@Param("userId") Long userId, @Param("no") String no,
                               @Param("dept") String dept, @Param("doctor") String doctor,
                               @Param("day") LocalDate day, @Param("period") int period);

    record StockAudit(long scheduleId, int booked, long occupied, long exhausted) {}

    // 一条一致性读同时取得排期与占用数。按主键翻页，不改写业务库存。
    @Select("""
            SELECT s.id, s.booked_slots,
                   (SELECT COUNT(*) FROM t_appointment a
                     WHERE a.schedule_id=s.id AND a.status IN (1,2,4,6)) AS occupied,
                   (SELECT COUNT(*) FROM t_appointment a
                     WHERE a.schedule_id=s.id AND a.status=6 AND a.expiry_failures>=6) AS exhausted
              FROM t_schedule s WHERE s.id>#{after} ORDER BY s.id LIMIT #{limit}
            """)
    List<StockAudit> auditStock(@Param("after") long after, @Param("limit") int limit);
}
