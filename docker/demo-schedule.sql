-- Only for the local demo. Re-run to add tomorrow's slot without resetting existing bookings.
USE smart_appointment;
INSERT INTO t_schedule
    (doctor_id, department_id, work_date, time_period, slot_start, slot_end, total_slots, price)
SELECT d.id, d.department_id, CURDATE() + INTERVAL 1 DAY, 1,
       CURDATE() + INTERVAL 33 HOUR, CURDATE() + INTERVAL 34 HOUR, 20, 15.00
FROM t_doctor d
WHERE d.doctor_code = 'DOC1001'
  AND NOT EXISTS (
      SELECT 1 FROM t_schedule s
      WHERE s.doctor_id = d.id AND s.slot_start = CURDATE() + INTERVAL 33 HOUR
  );
