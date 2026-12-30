-- 本机页面演示专用。给三位演示医生补充未来七天的排班，重复运行不覆盖库存。
USE smart_appointment;
INSERT INTO t_schedule
    (doctor_id, department_id, work_date, time_period, slot_start, slot_end, total_slots, price)
SELECT d.id, d.department_id, DATE(t.start_at), IF(HOUR(t.start_at)<12,1,2),
       t.start_at, t.start_at + INTERVAL 1 HOUR, t.slots, t.fee
FROM (
    SELECT shifts.code, CURDATE() + INTERVAL days.n DAY + INTERVAL shifts.h HOUR start_at,
           shifts.slots, shifts.fee
    FROM (SELECT 1 n UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
          UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7) days
    CROSS JOIN (SELECT 'DOC1001' code, 9 h, 20 slots, 15 fee
                UNION ALL SELECT 'DOC1001', 14, 12, 15
                UNION ALL SELECT 'DOC2001', 10, 8, 30
                UNION ALL SELECT 'DOC2001', 15, 6, 30
                UNION ALL SELECT 'DOC3001', 8, 10, 10
                UNION ALL SELECT 'DOC3001', 13, 16, 10) shifts
) t JOIN t_doctor d ON d.doctor_code=t.code
WHERE NOT EXISTS (SELECT 1 FROM t_schedule s WHERE s.doctor_id=d.id AND s.slot_start=t.start_at);
