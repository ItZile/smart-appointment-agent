package com.itzile.demo2.booking.task;

import com.itzile.demo2.booking.mapper.ScheduleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "demo2.booking.audit", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StockAuditTask {
    private final ScheduleMapper schedules;

    @Scheduled(fixedDelayString = "${demo2.booking.audit.interval-ms:300000}",
               initialDelayString = "${demo2.booking.audit.initial-delay-ms:30000}")
    public void audit() {
        long after = 0;
        int checked = 0;
        int mismatches = 0;
        do {
            var page = schedules.auditStock(after, 100);
            if (page.isEmpty()) break;
            for (var row : page) {
                after = row.scheduleId();
                checked++;
                if (row.booked() != row.occupied()) {
                    mismatches++;
                    log.error("库存差异 scheduleId={} booked={} occupied={}", after, row.booked(), row.occupied());
                }
                if (row.exhausted() > 0) {
                    log.error("超时处理待人工核查 scheduleId={} count={}", after, row.exhausted());
                }
            }
            if (page.size() < 100) break;
        } while (true);
        log.info("预约库存对账完成 checked={} mismatches={}", checked, mismatches);
    }
}
