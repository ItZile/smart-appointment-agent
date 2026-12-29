package com.itzile.demo2.agent.tool;

import com.itzile.demo2.agent.dto.VisitDraft;
import com.itzile.demo2.booking.dto.ScheduleCandidate;
import com.itzile.demo2.booking.service.BookingService;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import java.time.ZoneId;
import java.util.List;

@Component
@RequiredArgsConstructor
public class ScheduleLookup {
    public static final String NAME = "querySchedule";
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final BookingService bookings;

    @Tool(name=NAME, description="查号、挂号或补充条件时调用。仅提取本轮原文，允许缺项，服务端负责追问。")
    public Change extract(
            @ToolParam(required=false, description="查号 QUERY 或挂号 BOOK，补充信息时省略") VisitDraft.Intent intent,
            @ToolParam(required=false, description="科室原文") String deptName,
            @ToolParam(required=false, description="姓名，不含医生称谓") String doctorName,
            @ToolParam(required=false, description="日期和时段原文，例如明天上午") String time) {
        return new Change(intent, deptName, doctorName, time);
    }

    public record Change(VisitDraft.Intent intent, String deptName, String doctorName, String time) {}

    public List<ScheduleCandidate> query(VisitDraft draft) {
        if (draft.step() != VisitDraft.Step.READY) throw new IllegalArgumentException("查询条件不完整");
        return bookings.queryAvailable(draft.deptName(), draft.doctorName(), draft.date(), draft.period());
    }
}
