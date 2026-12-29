-- =============================================================================
--  demo2 · 智能预约与导诊 Agent 系统 —— MySQL 8.0 DDL
-- -----------------------------------------------------------------------------
--  约定：
--   1) 引擎 InnoDB，字符集 utf8mb4 / utf8mb4_0900_ai_ci（MySQL 8 默认，别用 utf8mb4_general_ci，
--      后者不满足 Unicode 9 的排序规则，中文姓名排序会乱）。
--   2) 所有时间列统一 datetime(3)（毫秒精度）。别用 timestamp：2038 问题 + 时区隐式转换。
--      时间基准由应用层统一写 UTC，展示层再转 —— 排期是与"日期"强相关的业务，
--      一旦库里混入多时区数据，"同一天的号"就再也算不清了。
--   3) 所有表带 create_time / update_time / deleted（逻辑删除）。
--   4) 金额一律 decimal(x,2)，禁止 float/double —— 二进制浮点算钱一定会出现 0.30000000000000004。
--   5) 主键用 bigint unsigned 自增（内部用）+ 对外业务单号（appointment_no）双轨，
--      不把自增 id 暴露给前端（可被遍历，且泄露单量）。
--   6) 执行顺序：本脚本可重复执行（IF NOT EXISTS + DROP 顺序已排好）。
-- =============================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

CREATE DATABASE IF NOT EXISTS `smart_appointment`
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_0900_ai_ci;

USE `smart_appointment`;


-- =============================================================================
-- 一、核心表 1/3：用户
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_user`
(
    `id`            bigint unsigned NOT NULL AUTO_INCREMENT COMMENT '主键',
    `username`      varchar(32)     NOT NULL COMMENT '登录名',
    `password_hash` char(60)        NOT NULL COMMENT 'BCrypt 摘要（定长 60）；绝不存明文/MD5',
    `real_name`     varchar(32)     NOT NULL COMMENT '真实姓名（就诊实名制）',
    `phone`         varchar(20)     NOT NULL COMMENT '手机号，抢号主要身份维度',
    `id_card_hash`  char(64)                 DEFAULT NULL COMMENT '身份证号 SHA-256（脱敏：只存哈希，不存原文）',
    `id_card_mask`  varchar(32)              DEFAULT NULL COMMENT '身份证掩码 3301**********1234，用于展示',
    `patient_type`  tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 普通 2 儿童 3 老人 4 孕产妇',
    `status`        tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 正常 2 冻结（黄牛标记）',
    `last_login_at` datetime(3)              DEFAULT NULL COMMENT '最近登录，用于"异常登录风控"',
    `create_time`   datetime(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time`   datetime(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    -- ★★ 逻辑删除字段（★已实测，别再想当然——见 docs/03 第一节的实测矩阵）
    --   用"哨兵值"而不是 NULL 表示未删除，原因：
    --     MySQL 唯一索引【不对 NULL 去重】，若该列可空且用 NULL 表示"未删除"，
    --     那么所有活跃行的 (phone, NULL) 组合在索引里都被视为互不相同 →
    --     唯一约束对活跃行【完全失效】，同一手机号可以插入任意多条、且不报错。
    --     这不是理论风险：实测变体 A 连续插入 3 条同手机号活跃行，全部成功。
    --   反过来说"用 NULL 就能绕过唯一冲突"是个常见误解 —— 它绕过的不是冲突，
    --     而是【约束本身】。
    `deleted_at`    datetime(3)     NOT NULL DEFAULT '1970-01-01 00:00:00.000'
        COMMENT '哨兵值 1970-01-01=未删除；非哨兵=删除时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_username` (`username`, `deleted_at`),
    UNIQUE KEY `uk_phone` (`phone`, `deleted_at`),
    KEY `idx_real_name_phone` (`real_name`, `phone`) COMMENT '窗口兜底查询：姓名+手机号定位用户'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='用户表';


-- =============================================================================
-- 二、核心表 2/3：排期（号源）
-- -----------------------------------------------------------------------------
--  ★ 这是全系统唯一的"热点行"表。所有抢号并发最终都压在这一行的 booked_slots 上。
--  扣减语义（唯一的正确写法）：
--      UPDATE t_schedule SET booked_slots = booked_slots + 1
--       WHERE id = #{scheduleId} AND status = 1 AND booked_slots < total_slots;
--  受影响行数 = 0 → 号已满 / 已停诊。整个判断+扣减是一条语句，靠 InnoDB 行锁保证原子，
--  不需要 SELECT ... FOR UPDATE，也不需要乐观锁版本号。
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_schedule`
(
    `id`            bigint unsigned  NOT NULL AUTO_INCREMENT COMMENT '主键',
    `doctor_id`     bigint unsigned  NOT NULL COMMENT '医生 id',
    `department_id` bigint unsigned  NOT NULL COMMENT '科室 id（冗余：导诊按科室筛排期时少一次 join）',
    `work_date`     date             NOT NULL COMMENT '出诊日期（本地日期，用于日历视图与"今日号"统计）',
    `time_period`   tinyint unsigned NOT NULL COMMENT '1 上午 2 下午 3 夜间',
    `slot_start`    datetime(3)      NOT NULL COMMENT '号段开始（精确到 15/30 分钟的号源粒度）',
    `slot_end`      datetime(3)      NOT NULL COMMENT '号段结束',
    `total_slots`   int unsigned     NOT NULL DEFAULT 0 COMMENT '总号源',
    `booked_slots`  int unsigned     NOT NULL DEFAULT 0 COMMENT '已约数（唯一真相来源，Redis 只是它的投影）',
    `price`         decimal(10, 2)   NOT NULL DEFAULT 0.00 COMMENT '挂号费',
    `status`        tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 可约 2 停诊 3 已满（3 是展示冗余，判定永远看 booked_slots）',
    `version`       int unsigned     NOT NULL DEFAULT 0 COMMENT '乐观锁：只给管理端改价/改量用，绝不参与扣减',
    `create_time`   datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time`   datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    -- 同一医生同一号段只能有一条排期，从根上杜绝"重复放号"
    UNIQUE KEY `uk_doctor_slot` (`doctor_id`, `slot_start`),
    -- 导诊主查询：某科室 + 某天 + 可约
    KEY `idx_dept_date_status` (`department_id`, `work_date`, `status`),
    -- Agent 工具"查某医生最近可约"走这条
    KEY `idx_doctor_date` (`doctor_id`, `work_date`, `status`),
    -- MySQL 8.0.16+ 才真正强制执行 CHECK（5.7 会静默忽略）
    CONSTRAINT `ck_schedule_slots` CHECK (`booked_slots` <= `total_slots`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='排期/号源表（热点表）';


-- =============================================================================
-- 三、核心表 3/3：预约记录
-- -----------------------------------------------------------------------------
--  ★ 幂等三件套的落点就在这里：
--      业务唯一约束 uk_user_schedule  → 一个用户对同一排期只能有一条有效预约
--      幂等键唯一约束 uk_idem          → 同一请求重放只落一条（最终保证）
--      状态机条件更新                  → 取消/核销不会重复执行副作用
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_appointment`
(
    `id`               bigint unsigned  NOT NULL AUTO_INCREMENT COMMENT '主键（内部用，不外露）',
    `appointment_no`   char(32)         NOT NULL COMMENT '对外业务单号（日期+雪花/随机），前端只认这个',
    `user_id`          bigint unsigned  NOT NULL COMMENT '就诊人',
    `schedule_id`      bigint unsigned  NOT NULL COMMENT '排期 id',
    -- 以下为冗余字段，全部是"下单那一刻的快照"。
    -- 理由：排期表会被管理端改价/停诊，而预约记录必须永久保留当时的约定内容（法律凭证语义）。
    `doctor_id`        bigint unsigned  NOT NULL COMMENT '医生 id（快照）',
    `department_id`    bigint unsigned  NOT NULL COMMENT '科室 id（快照）',
    `doctor_name`      varchar(32)      NOT NULL COMMENT '医生姓名（快照，避免历史单被改名污染）',
    `department_name`  varchar(32)      NOT NULL COMMENT '科室名（快照）',
    `visit_date`       date             NOT NULL COMMENT '就诊日期（快照，列表页按它排序/分页）',
    `slot_start`       datetime(3)      NOT NULL COMMENT '号段开始（快照）',
    `amount`           decimal(10, 2)   NOT NULL DEFAULT 0.00 COMMENT '应付金额（快照）',
    `queue_no`         int unsigned              DEFAULT NULL COMMENT '就诊序号，由异步任务统一分配（不参与抢号事务）',
    -- 兼容旧写入默认值。新占号事务必须显式写入 6 和截止时间。
    `status`           tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 已确认待就诊 2 已完成 3 已取消 4 已爽约 5 已过期 6 待确认',
    `confirm_deadline` datetime(3) DEFAULT NULL COMMENT '确认截止时间，历史单允许为空',
    `confirmed_at`     datetime(3) DEFAULT NULL COMMENT '实际确认时间',
    expiry_failures tinyint unsigned NOT NULL DEFAULT 0,
    expiry_token char(32) DEFAULT NULL,
    expiry_retry_at datetime(3) DEFAULT NULL,
    expiry_due_at datetime(3) GENERATED ALWAYS AS
        (IF(status=6 AND expiry_failures<6,COALESCE(expiry_retry_at,confirm_deadline),NULL)) VIRTUAL,
    KEY idx_expiry_due (expiry_due_at,id),
    `source`           tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 小程序 2 窗口 3 Agent 4 电话',
    `idempotency_key`  varchar(64)      NOT NULL COMMENT '客户端/上游传入的幂等键（不含用户维度）',
    `agent_session_id` varchar(64)               DEFAULT NULL COMMENT '若由 Agent 代下单，记录会话 id 便于回溯"AI 说了什么"',
    `cancel_reason`    varchar(128)              DEFAULT NULL,
    `cancel_time`      datetime(3)               DEFAULT NULL,
    `remark`           varchar(255)              DEFAULT NULL,
    `create_time`      datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time`      datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    -- 同 t_user：用哨兵值，不用 NULL（NULL 会让唯一约束对活跃行整体失效）
    `deleted_at`       datetime(3)      NOT NULL DEFAULT '1970-01-01 00:00:00.000'
        COMMENT '哨兵值 1970-01-01=未删除；非哨兵=删除/取消时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_appointment_no` (`appointment_no`),
    -- ★★ 应用层判重 + 分布式锁都只是"优化"，这条唯一索引才是"保证"。
    --     没有它，catch (DuplicateKeyException) 永不触发，重复请求会静默插入重复行。
    --     必须是复合的 (user_id, idempotency_key)：幂等键本身不带用户维度，单列会全局误杀。
    UNIQUE KEY `uk_idem` (`user_id`, `idempotency_key`),
    -- ★★ 业务约束：同一用户对同一排期只能有一条【活跃】记录（防止绕过幂等键重复占号）。
    --
    --   ⚠️ 这条索引的正确性【完全依赖 deleted_at 用哨兵值而非 NULL】。
    --      如果把 deleted_at 改成 NULL 表示未删除，那么所有活跃行的
    --      (user_id, schedule_id, NULL) 在 MySQL 唯一索引里都算互不相同 →
    --      这条防线会【静默失效】，同一用户可以对同一排期插入任意多条活跃预约。
    --      已实测验证（见 docs/03）。改这一列之前，先回去读 docs/03 第一节的实测矩阵。
    UNIQUE KEY `uk_user_schedule` (`user_id`, `schedule_id`, `deleted_at`),
    CONSTRAINT ck_appointment_status CHECK (status IN (1,2,3,4,5,6)),
    CONSTRAINT ck_pending_deadline CHECK (status <> 6 OR
        (confirm_deadline IS NOT NULL AND confirm_deadline <= slot_start AND confirmed_at IS NULL)),
    KEY idx_status_deadline_id (status, confirm_deadline, id),
    -- 我的预约列表：user + 状态 + 按就诊时间倒排
    KEY `idx_user_status_slot` (`user_id`, `status`, `slot_start`),
    -- 排期维度统计（已约数对账、候补取号）
    KEY `idx_schedule_status` (`schedule_id`, `status`),
    -- 医生维度：某医生某天的实际预约情况
    KEY `idx_doctor_date` (`doctor_id`, `visit_date`, `status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='预约记录表';


-- =============================================================================
-- 四、支撑表：科室 / 医生（导诊 Agent 的检索维度）
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_department`
(
    `id`          bigint unsigned  NOT NULL AUTO_INCREMENT,
    `parent_id`   bigint unsigned  NOT NULL DEFAULT 0 COMMENT '0=一级科室，支持"内科→心血管内科"层级',
    `dept_code`   varchar(32)      NOT NULL COMMENT '业务编码，供 Agent 与外部系统引用',
    `dept_name`   varchar(64)      NOT NULL,
    `dept_type`   tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 门诊 2 急诊 3 体检',
    `location`    varchar(128)              DEFAULT NULL COMMENT '门诊楼/楼层/诊区，导诊回答"去哪栋楼"靠它',
    `description` varchar(512)              DEFAULT NULL COMMENT '科室简介 —— 会被灌进向量库，导诊语义匹配用',
    `status`      tinyint unsigned NOT NULL DEFAULT 1,
    `create_time` datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time` datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_dept_code` (`dept_code`),
    KEY `idx_parent` (`parent_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='科室表';


CREATE TABLE IF NOT EXISTS `t_doctor`
(
    `id`             bigint unsigned  NOT NULL AUTO_INCREMENT,
    `department_id`  bigint unsigned  NOT NULL,
    `doctor_code`    varchar(32)      NOT NULL COMMENT '工号',
    `doctor_name`    varchar(32)      NOT NULL,
    `title`          tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 住院 2 主治 3 副主任 4 主任',
    `specialty`      varchar(512)              DEFAULT NULL COMMENT '擅长领域 —— RAG 检索用（"腰疼找谁"）',
    `introduction`   text                      DEFAULT NULL COMMENT '简介，切片后入向量库',
    `consult_status` tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 在职可约 2 暂停出诊',
    `photo_url`      varchar(255)              DEFAULT NULL,
    `create_time`    datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time`    datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    `deleted_at`     datetime(3)      NOT NULL DEFAULT '1970-01-01 00:00:00.000'
        COMMENT '哨兵值 1970-01-01=未删除（不用 NULL，见 t_user 注释）',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_doctor_code` (`doctor_code`, `deleted_at`),
    KEY `idx_dept_status` (`department_id`, `consult_status`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='医生表';


-- =============================================================================
-- 五、支撑表：RAG 知识库（文档 → 切片 → 向量）
-- -----------------------------------------------------------------------------
--  ★ 分工必须想清楚，否则一定踩"向量库和 MySQL 谁是主"的坑：
--      MySQL   = 真相来源（原文、审批状态、版本、可见性）
--      Redis Stack = 检索索引（只有向量 + 少量 metadata，随时可重建）
--    用 doc_id + chunk_no 作为两边的关联键；MySQL 里改状态 → 发 Kafka → 重建该 doc 的向量。
--    向量库里绝不存"只此一份"的数据。
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_knowledge_doc`
(
    `id`           bigint unsigned  NOT NULL AUTO_INCREMENT,
    `doc_code`     varchar(64)      NOT NULL COMMENT '稳定业务键，向量 metadata 里存它而不是自增 id（换库也不变）',
    `title`        varchar(255)     NOT NULL,
    `doc_type`     tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 就诊须知 2 科室介绍 3 医保政策 4 常见问答',
    `department_id` bigint unsigned          DEFAULT NULL COMMENT '可按科室过滤检索，减少无关召回',
    `source_uri`   varchar(512)              DEFAULT NULL COMMENT '原始文件路径/URL',
    `content_hash` char(64)                  DEFAULT NULL COMMENT '全文 SHA-256，内容没变就不重复向量化（省钱）',
    `chunk_strategy` varchar(32)             DEFAULT NULL COMMENT '切分策略版本，如 fixed-800-100 / semantic-v1',
    `embedding_model` varchar(64)            DEFAULT NULL COMMENT '★ 记录用哪个模型/维度生成的：换模型必须全量重灌，不能混库',
    `status`       tinyint unsigned NOT NULL DEFAULT 1 COMMENT '0 待向量化 1 已生效 2 已下线',
    `create_time`  datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time`  datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_doc_code` (`doc_code`),
    KEY `idx_type_status` (`doc_type`, `status`),
    KEY `idx_content_hash` (`content_hash`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='RAG 知识库文档表';


CREATE TABLE IF NOT EXISTS `t_knowledge_chunk`
(
    `id`          bigint unsigned  NOT NULL AUTO_INCREMENT,
    `doc_id`      bigint unsigned  NOT NULL,
    `doc_code`    varchar(64)      NOT NULL COMMENT '冗余，方便直接拼向量 metadata',
    `chunk_no`    int unsigned     NOT NULL COMMENT '切片序号，从 0 开始',
    `chunk_text`  text             NOT NULL COMMENT '切片原文（命中后可直接回填，不必回查向量库 payload）',
    `token_count` int unsigned              DEFAULT NULL COMMENT '用于控制拼进 prompt 的总长（不是字符数！中文 1 字 ≈ 0.6~1 token）',
    `vector_id`   varchar(64)               DEFAULT NULL COMMENT 'Redis 里的 key 后缀，便于删除/重建',
    `create_time` datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_doc_chunk` (`doc_id`, `chunk_no`),
    KEY `idx_doc_code` (`doc_code`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='RAG 知识切片表';


-- =============================================================================
-- 六、支撑表：Agent 会话与轨迹（可观测 / 可复盘 / 可投毒排查）
-- -----------------------------------------------------------------------------
--  ★ 这是 Agent 系统最容易被忽略、却最影响简历说服力的两张表：
--    没有轨迹，你无法回答"用户说 AI 乱预约了，到底哪一步错了"。
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_agent_session`
(
    `id`          bigint unsigned  NOT NULL AUTO_INCREMENT,
    `session_id`  varchar(64)      NOT NULL COMMENT '对外会话 id（UUID），前端持有',
    `user_id`     bigint unsigned           DEFAULT NULL COMMENT '未登录也可导诊，故可空',
    `channel`     tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 小程序 2 H5 3 电话助手',
    `status`      tinyint unsigned NOT NULL DEFAULT 1 COMMENT '1 进行中 2 已结束 3 超时',
    `message_count` int unsigned   NOT NULL DEFAULT 0,
    `create_time` datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time` datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_session_id` (`session_id`),
    KEY `idx_user_time` (`user_id`, `create_time`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='Agent 会话表';


CREATE TABLE IF NOT EXISTS `t_agent_trace`
(
    `id`             bigint unsigned  NOT NULL AUTO_INCREMENT,
    `session_id`     varchar(64)      NOT NULL,
    `trace_id`       varchar(64)      NOT NULL COMMENT '★ 与 MDC/日志同一个 traceId，日志、链路、DB 三方可对齐',
    `turn_no`        int unsigned     NOT NULL COMMENT '第几轮对话',
    `role`           varchar(16)      NOT NULL COMMENT 'user / assistant / tool',
    `content`        text                      DEFAULT NULL COMMENT '消息内容（含工具调用参数与返回值）',
    `tool_name`      varchar(64)               DEFAULT NULL COMMENT '被调用的 Function 名',
    `tool_args`      json                      DEFAULT NULL COMMENT '工具入参（模型生成的，可能恶意，必须审计）',
    `tool_result`    json                      DEFAULT NULL COMMENT '工具返回',
    `prompt_tokens`  int unsigned              DEFAULT NULL COMMENT '用量拆解：这是算成本、做配额、防"话痨 Agent"的依据',
    `output_tokens`  int unsigned              DEFAULT NULL,
    `latency_ms`     int unsigned              DEFAULT NULL COMMENT '单轮耗时，P99 就看它',
    `guard_status`   varchar(32)               DEFAULT NULL COMMENT '护栏结果：OK / CIRCUIT_OPEN / BULKHEAD_FULL / TIMEOUT / RATE_LIMITED',
    `create_time`    datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_session_turn` (`session_id`, `turn_no`),
    KEY `idx_trace` (`trace_id`),
    KEY `idx_created` (`create_time`) COMMENT '按时间分区/归档的预留索引'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='Agent 对话与工具调用轨迹';


-- =============================================================================
-- 七、支撑表：事务性发件箱（Outbox）
-- -----------------------------------------------------------------------------
--  ★ 存在的意义：解决"扣号成功但 Kafka 消息丢了"这个经典分布式不一致。
--    禁忌写法：先 UPDATE 库、再 send Kafka 到 try 块里。
--              DB 提交成功而 send 抛异常 → 号被占了但下游永远不知道。
--    正确写法：UPDATE 号源 + INSERT outbox 在【同一个本地事务】里提交，
--              再由独立线程/定时任务扫 outbox 投递 Kafka，投递成功才置 sent。
--              消费端配合幂等 → 至少一次投递 + 幂等消费 = 最终一致。
-- =============================================================================
CREATE TABLE IF NOT EXISTS `t_outbox_event`
(
    `id`             bigint unsigned  NOT NULL AUTO_INCREMENT,
    `event_id`       char(32)         NOT NULL COMMENT '事件唯一 id，消费端用它做幂等',
    `aggregate_type` varchar(32)      NOT NULL COMMENT '聚合类型，如 APPOINTMENT',
    `aggregate_id`   varchar(64)      NOT NULL COMMENT '聚合 id，Kafka 里当 partition key，保证同单有序',
    `event_type`     varchar(64)      NOT NULL COMMENT 'APPOINTMENT_CREATED / CANCELLED / PAID',
    `payload`        json             NOT NULL COMMENT '事件体（JSON 明文，方便排查；敏感字段入库前脱敏）',
    `status`         tinyint unsigned NOT NULL DEFAULT 0 COMMENT '0 待投递 1 已投递 2 投递失败（进死信人工介入）',
    `retry_count`    int unsigned     NOT NULL DEFAULT 0,
    claim_token char(32) DEFAULT NULL,
    last_error varchar(128) DEFAULT NULL,
    KEY idx_outbox_order (aggregate_type,aggregate_id,id,status),
    `next_retry_at`  datetime(3)               DEFAULT NULL COMMENT '退避重试的下次时间，扫描时走这个索引',
    `create_time`    datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `update_time`    datetime(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_event_id` (`event_id`),
    KEY `idx_status_retry` (`status`, `next_retry_at`) COMMENT '扫描任务：WHERE status=0 AND next_retry_at<=now()'
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT ='事务性发件箱（保证与 Kafka 的最终一致）';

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


-- =============================================================================
-- 八、初始化数据（最小可跑数据集，便于第二天就能联调）
-- =============================================================================
INSERT INTO `t_department` (`parent_id`, `dept_code`, `dept_name`, `dept_type`, `location`, `description`)
VALUES (0, 'DEPT_NEIKE', '内科', 1, '门诊楼 2 层 A 区', '诊治内科系统疾病，如感冒发热、高血压、糖尿病、胃炎等'),
       (0, 'DEPT_WAIKE', '外科', 1, '门诊楼 3 层', '诊治需要手术或外伤处理的问题，如骨折、阑尾炎、体表肿块'),
       (0, 'DEPT_EK', '儿科', 1, '门诊楼 1 层 儿童诊区', '14 周岁以下儿童常见病、多发病诊治'),
       (0, 'DEPT_GK', '骨科', 1, '门诊楼 3 层 B 区', '颈椎腰椎疼痛、关节疼痛、运动损伤'),
       (0, 'DEPT_PFK', '皮肤科', 1, '门诊楼 2 层 C 区', '皮疹、湿疹、痤疮、真菌感染等皮肤问题')
ON DUPLICATE KEY UPDATE `dept_name` = VALUES(`dept_name`);

INSERT INTO `t_doctor` (`department_id`, `doctor_code`, `doctor_name`, `title`, `specialty`, `introduction`)
VALUES (1, 'DOC1001', '张三', 3, '高血压、糖尿病、冠心病等慢性病长期管理', '内科副主任医师，从医 18 年'),
       (4, 'DOC2001', '李四', 4, '腰椎间盘突出、膝关节退行性病变、骨折后康复', '骨科主任医师，从医 25 年'),
       (3, 'DOC3001', '王五', 2, '小儿呼吸道感染、腹泻、过敏性疾病', '儿科主治医师，从医 10 年')
ON DUPLICATE KEY UPDATE `doctor_name` = VALUES(`doctor_name`);

SET FOREIGN_KEY_CHECKS = 1;

-- =============================================================================
--  九、后续演进（现在不建，但要知道路怎么走）
-- -----------------------------------------------------------------------------
--  1) t_appointment 是只增不改的增长型表。单表 2000 万行以内靠索引完全够用，
--     真到瓶颈按 visit_date 做 RANGE 分区（或按月分表），不要一上来就分库分表。
--  2) 热点行优化：如果单个排期出现"几千人抢 10 个号"，行锁本身就会成为瓶颈。
--     那时的正解是 Redis Lua 预扣 + Kafka 异步落库（把热点从 MySQL 挪到 Redis 单线程），
--     但代价是"Redis 与 DB 短暂不一致"和复杂度暴涨。
--     ★ 先不加。先把 MySQL 单条 UPDATE 这条路压测打到底，拿到真实数字再决定 ——
--       没有数据支撑的架构升级，面试时说不圆。
--  3) t_agent_trace 的 content/tool_args 会很大，量大后按 create_time 归档到冷表。
-- =============================================================================
