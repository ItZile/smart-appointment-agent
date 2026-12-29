package com.itzile.demo2.booking.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 排期（号源）实体。对应 t_schedule。
 *
 * <p>★ 这是全系统唯一的热点行。字段与 DDL 严格一一对应，
 * 不额外加"计算字段"（如 remain），避免出现"两个余量口径"的经典事故。
 */
@Data
@TableName("t_schedule")
public class Schedule {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long doctorId;

    private Long departmentId;

    /** 出诊日期 */
    private LocalDate workDate;

    /** 1 上午 2 下午 3 夜间 */
    private Integer timePeriod;

    private LocalDateTime slotStart;

    private LocalDateTime slotEnd;

    /** 总号源 */
    private Integer totalSlots;

    /** 已约数：余量的唯一真相来源（Redis 只是它的投影） */
    private Integer bookedSlots;

    private BigDecimal price;

    /** 1 可约 2 停诊 3 已满（3 仅展示冗余，判定永远看 booked_slots） */
    private Integer status;

    /** 乐观锁：仅管理端改价/改量使用，绝不参与抢号扣减 */
    private Integer version;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
