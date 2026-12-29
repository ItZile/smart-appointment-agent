-- 已应用 001、002 的旧库执行一次。先停止旧写入，确认没有遗留异步建单消息。
ALTER TABLE t_outbox_event
    ADD COLUMN claim_token char(32) DEFAULT NULL AFTER retry_count,
    ADD COLUMN last_error varchar(128) DEFAULT NULL AFTER claim_token,
    ADD INDEX idx_outbox_order (aggregate_type,aggregate_id,id,status);
UPDATE t_outbox_event SET next_retry_at=NOW(3)
WHERE aggregate_type='APPOINTMENT' AND status=0 AND next_retry_at IS NULL;

CREATE TABLE IF NOT EXISTS t_appointment_notice (
    id bigint unsigned NOT NULL AUTO_INCREMENT,
    consumer_group varchar(64) NOT NULL,
    event_id char(32) NOT NULL,
    appointment_no char(32) NOT NULL,
    user_id bigint unsigned NOT NULL,
    event_type varchar(32) NOT NULL,
    visible tinyint unsigned NOT NULL COMMENT '1 站内通知 0 已消费但状态已过时',
    create_time datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_notice_event (consumer_group,event_id),
    KEY idx_notice_user (user_id,visible,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
