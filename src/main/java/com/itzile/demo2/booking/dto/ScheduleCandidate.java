package com.itzile.demo2.booking.dto;

import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 可预约号源。
 *
 * <p>★ 这个类原本放在 {@code agent.dto} 下，但它描述的是"号源"这一业务概念，
 * 属于 booking 领域；放在 agent 包里会造成 {@code booking.mapper} 反向依赖 agent，
 * 违反"booking 不依赖 agent"的分层约束，因此挪到 {@code booking.dto}。
 *
 * <p>★ 用普通 POJO 而不是 record：MyBatis 默认走 setter 映射，
 * record 需要构造函数参数名与列名严格对齐（依赖额外配置），容易踩坑。
 */
@Data
public class ScheduleCandidate {

    private Long scheduleId;

    private Long doctorId;

    private Long departmentId;

    private java.math.BigDecimal price;

    private String deptName;

    private String doctorName;

    private LocalDate visitDate;

    /** 1 上午 2 下午 3 夜间 */
    private Integer timePeriod;

    private LocalDateTime slotStart;

    /** 余量 = total_slots - booked_slots */
    private Integer remain;

    /** 仅用于校验预约条件是否发生变化，不能代替 Agent 确认凭证。 */
    private String previewVersion;
}
