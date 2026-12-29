-- MySQL 8，已执行 001 的旧库在备份后执行一次。原待确认单自动以确认截止时间参与扫描。
ALTER TABLE t_appointment
    ADD COLUMN expiry_failures tinyint unsigned NOT NULL DEFAULT 0 AFTER confirmed_at,
    ADD COLUMN expiry_token char(32) DEFAULT NULL AFTER expiry_failures,
    ADD COLUMN expiry_retry_at datetime(3) DEFAULT NULL AFTER expiry_token,
    ADD COLUMN expiry_due_at datetime(3) GENERATED ALWAYS AS
        (IF(status=6 AND expiry_failures<6,COALESCE(expiry_retry_at,confirm_deadline),NULL)) VIRTUAL
        AFTER expiry_retry_at,
    ADD INDEX idx_expiry_due (expiry_due_at,id);
