-- MySQL 8.0.16+，仅供旧库一次性执行。先备份、选定目标库，在维护窗口运行。
-- 新库直接用 schema.sql。不要将历史状态 1 批量转为 6，旧单缺少可信截止时间。
SELECT DATABASE() AS target_database, status, COUNT(*) AS orders
FROM t_appointment GROUP BY status;

ALTER TABLE t_appointment
    MODIFY COLUMN status tinyint unsigned NOT NULL DEFAULT 1
        COMMENT '1 已确认待就诊 2 已完成 3 已取消 4 已爽约 5 已过期 6 待确认',
    ADD COLUMN confirm_deadline datetime(3) DEFAULT NULL COMMENT '确认截止时间，历史单允许为空' AFTER status,
    ADD COLUMN confirmed_at datetime(3) DEFAULT NULL COMMENT '实际确认时间' AFTER confirm_deadline,
    ADD CONSTRAINT ck_appointment_status CHECK (status IN (1,2,3,4,5,6)),
    ADD CONSTRAINT ck_pending_deadline CHECK (status <> 6 OR
        (confirm_deadline IS NOT NULL AND confirm_deadline <= slot_start AND confirmed_at IS NULL)),
    ADD INDEX idx_status_deadline_id (status, confirm_deadline, id);
