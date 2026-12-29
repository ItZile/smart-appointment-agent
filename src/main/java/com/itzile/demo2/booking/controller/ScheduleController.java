package com.itzile.demo2.booking.controller;

import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.itzile.demo2.booking.service.BookingService;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 号源查询接口。
 *
 * <p>这是"号源查询模块"的对外入口：患者在下单之前先查有哪些号可约，
 * 因此它是抢号的前置步骤，也是第 2 章 2.1 中"患者需要能查询"这一需求的直接落地。
 *
 * <p>★ 为什么查询也要走 Service 而不是让 Controller 直接调 Mapper：
 * 保持"每一层只做一类事"的约束 —— Controller 只负责收参数、校验格式、包装返回，
 * 业务语义（比如默认查哪天）放在 Service 里，将来改规则不用动接口层。
 */
@Slf4j
@RestController
@RequestMapping("/api/schedule")
@RequiredArgsConstructor
public class ScheduleController {

    private final BookingService bookingService;

    /**
     * 查询可预约号源。
     *
     * <p>只返回"未停诊且未约满"的排期，避免患者看到一堆约不上的号。
     *
     * @param deptName   科室名称，如"内科"
     * @param doctorName 医生姓名，如"张三"
     * @param date       就诊日期（yyyy-MM-dd）；不传则默认查明天
     * @param timePeriod 时段：1 上午 / 2 下午 / 3 夜间；0 表示不限
     */
    @GetMapping("/available")
    public R<List<ScheduleCandidate>> available(
            @RequestParam String deptName,
            @RequestParam String doctorName,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(defaultValue = "0") int timePeriod) {

        // 参数校验：空字符串会让 SQL 查不到任何数据，不如直接给出明确提示
        if (deptName.isBlank() || doctorName.isBlank()) {
            throw new BizException(ResultCode.PARAM_ERROR, "科室与医生姓名不能为空");
        }

        LocalDate visitDate = (date != null) ? date : LocalDate.now().plusDays(1);
        List<ScheduleCandidate> list =
                bookingService.queryAvailable(deptName.trim(), doctorName.trim(), visitDate, timePeriod);

        log.info("号源查询 dept={} doctor={} date={} period={} 命中={}",
                deptName, doctorName, visitDate, timePeriod, list.size());
        return R.ok(list);
    }
}