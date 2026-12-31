package com.itzile.demo2.agent.tool;

import com.itzile.demo2.agent.dto.MakeAppointmentCommand;
import com.itzile.demo2.agent.support.TimeExpressionParser;
import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.itzile.demo2.booking.mapper.ScheduleMapper;
import com.itzile.demo2.booking.service.BookingService;
import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.infra.security.LoginUser;
import com.itzile.demo2.infra.security.RequireToolPermission;
import com.itzile.demo2.infra.security.UserContext;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.itzile.demo2.booking.dto.GrabResult;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/**
 * 预约类 Agent 工具。
 *
 * <p>★ 这个类是整个 Agent 层最重要的"安全边界"：
 * 大模型只能<b>选择调哪个工具、传什么参数</b>，
 * 而"你是谁、能不能约、号还在不在"全部由这里决定。
 * 模型是**不可信输入源**，不是可信执行者。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BookingTools {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("M月d日");

    private final ScheduleMapper scheduleMapper;
    private final BookingService bookingService;
    private final Validator validator;

    /**
     * 预约挂号。
     *
     * <p>★ description 不是客套文档，它是**给模型看的提示词**：
     * 写清"什么情况下不要调用""参数格式与取值范围"，
     * 能显著降低模型传错参数、以及信息不全就急着下单的概率。
     */
    @Tool(name = "makeAppointment", description = """
            为用户预约挂号（写操作，会在号源池里真实占号）。
            调用前必须已和用户确认清楚三项信息：科室名称、医生姓名、就诊时间。
            time 参数支持：今天/明天/后天/本周三/下周三/11月5日/2026-11-05，
            可以带"上午/下午/晚上"。如果缺少任意一项或时间描述含糊，请先向用户追问，不要调用本工具。
            不要编造 deptName 或 doctorName；本工具自动使用当前登录用户的身份，不接受也无法指定 userId。
            本工具在用户明确表示"要预约/帮我挂"之后才可调用，不要替用户自动做决定。
            """)
    @RequireToolPermission(audit = true)
    public String makeAppointment(
            @ToolParam(description = "科室名称，例如：骨科", required = true) String deptName,
            @ToolParam(description = "医生姓名，例如：李四", required = true) String doctorName,
            @ToolParam(description = "就诊时间，例如：明天上午、下周三、2026-11-05", required = true) String time) {

        // ① 身份：只从登录态取。★ 模型给不出、也改不了 userId
        LoginUser user;
        try {
            user = UserContext.require();
        } catch (IllegalStateException e) {
            // 即使 AOP 因代理方式失效，这里仍有兜底（见下方"双保险"说明）
            log.warn("[Tool] 未登录调用 makeAppointment");
            return ToolReplies.NEED_LOGIN;
        }

        // ② 参数防御 A：自然语言时间 → 具体日期。解析不出就让模型去追问，绝不猜
        LocalDate today = LocalDate.now();
        TimeExpressionParser.Parsed parsed = TimeExpressionParser.parse(time, today);
        if (parsed == null) {
            return "我无法把「" + time + "」识别成具体就诊日期。"
                    + "请告诉我是哪一天（如：明天、下周三、11月5日），"
                    + "范围需在今天（" + today.format(DATE_FMT) + "）之后的 30 天内。";
        }

        // ③ 参数防御 B：Hibernate Validator 统一校验业务边界
        MakeAppointmentCommand cmd = new MakeAppointmentCommand(
                trim(deptName), trim(doctorName), parsed.date(), parsed.period());
        Set<ConstraintViolation<MakeAppointmentCommand>> violations = validator.validate(cmd);
        if (!violations.isEmpty()) {
            String first = violations.iterator().next().getMessage();
            return "参数不合法：" + first + "。请重新提供科室名称、医生姓名与就诊时间。";
        }

        // 请求键来自调用方，不加入模型可写的 @Tool 参数。
        String key = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest().getHeader("Idempotency-Key") : null;
        if (key != null) {
            try {
                var prior = bookingService.lookup(user.userId(), key);
                if (prior != null) {
                    if (!scheduleMapper.matchesAppointment(user.userId(), prior.appointmentNo(),
                            cmd.deptName(), cmd.doctorName(), cmd.visitDate(), cmd.timePeriod())) {
                        return "该请求键已用于其他预约，请核对原请求。";
                    }
                    return describeReplay(prior);
                }
            } catch (BizException ex) {
                return ex.getMessage();
            }
        }

        // ④ 按名字查排期（模型只给了人名和科室名，id 由我们在库里查）
        List<ScheduleCandidate> candidates = scheduleMapper.findAvailable(
                cmd.deptName(), cmd.doctorName(), cmd.visitDate(), cmd.timePeriod());
        if (candidates.isEmpty()) {
            return "没有查到 " + cmd.visitDate().format(DATE_FMT)
                    + TimeExpressionParser.periodText(cmd.timePeriod())
                    + "「" + cmd.deptName() + " · " + cmd.doctorName() + "」的可预约号源。"
                    + "可以换个日期，或者让我帮您看看同科室其他医生。";
        }

        if (candidates.size() > 1) {
            return "有多个可预约时段，请在排期列表选择具体时间：" +
                    candidates.stream().map(c -> c.getSlotStart().toLocalTime().toString()).toList();
        }
        ScheduleCandidate target = candidates.get(0);
        try {
            var held = bookingService.grab(user.userId(), target.getScheduleId(), key, 3, target.getPreviewVersion());
            if (held.replayed()) return describeReplay(held);
            return "已占号，待确认：" + target.getDeptName() + " " + target.getDoctorName()
                    + " " + target.getSlotStart() + "，单号 " + held.appointmentNo()
                    + "，确认截止时间 " + held.confirmDeadline() + "。";
        } catch (BizException ex) {
            return ex.getMessage();
        }
    }

    private String describeReplay(GrabResult prior) {
        String status = switch (prior.status()) {
            case PENDING -> prior.serverTime().isBefore(prior.confirmDeadline())
                    ? "待确认，截止时间 " + prior.confirmDeadline() : "已超过确认截止时间";
            case CONFIRMED -> "已确认";
            case CANCELLED -> "已取消";
            case EXPIRED -> "已过期";
            case COMPLETED -> "已完成";
            case NO_SHOW -> "已爽约";
        };
        return "原预约单 " + prior.appointmentNo() + "，" + status + "。本次未重新占号。";
    }

    private String trim(String s) {
        return s == null ? null : s.trim();
    }
}
