package com.itzile.demo2.agent.dto;

import com.itzile.demo2.agent.support.TimeExpressionParser;
import java.time.LocalDate;

/** 只保存查询条件，不保存库存或订单状态。 */
public record VisitDraft(Intent intent, String deptName, String doctorName, LocalDate date, int period) {
    public enum Intent { QUERY, BOOK }
    public enum Step { NEED_DEPARTMENT, NEED_DOCTOR, NEED_DATE, READY }
    public static final VisitDraft EMPTY = new VisitDraft(Intent.QUERY, null, null, null, 0);

    public Step step() {
        if (deptName == null) return Step.NEED_DEPARTMENT;
        if (doctorName == null) return Step.NEED_DOCTOR;
        return date == null ? Step.NEED_DATE : Step.READY;
    }

    public VisitDraft update(Intent next, String dept, String doctor, String time, LocalDate today) {
        boolean changed = deptName != null && dept != null && !deptName.equals(dept);
        String who = doctor != null ? doctor : (changed ? null : doctorName);
        LocalDate day = date;
        int slot = period;
        if (time != null) {
            var parsed = TimeExpressionParser.parse(time, today);
            day = parsed == null ? null : parsed.date();
            slot = parsed == null ? 0 : parsed.period();
        }
        if (day != null && day.isBefore(today)) {
            day = null;
            slot = 0;
        }
        return new VisitDraft(next == null ? intent : next, dept == null ? deptName : dept, who, day, slot);
    }
}
