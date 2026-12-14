-- 定时任务：触发规则 + 完整任务请求快照，与 agent_task 的执行队列解耦。
-- 到点由 ScheduleScanner 调用 AgentTaskService.submit()，生成的任务行照常走认领/租约/回调。
-- 新装由 schema.sql 直接带上；老库升级需手动执行本脚本。

CREATE TABLE IF NOT EXISTS agent_schedule (
    schedule_id     VARCHAR(64)  NOT NULL COMMENT '幂等键，daemon 会据此派生确定性的 agent taskId',
    status          VARCHAR(16)  NOT NULL COMMENT 'active|firing|fired|skipped|ended|cancelled',
    trigger_type    VARCHAR(8)   NOT NULL COMMENT 'once|cron',

    fire_at         DATETIME(3)  NULL     COMMENT 'once: 触发时刻（墙钟，按 timezone 解释）',
    cron_expr       VARCHAR(128) NULL     COMMENT 'cron: Spring 6 位表达式 sec min hour day month weekday',
    timezone        VARCHAR(64)  NULL     COMMENT 'IANA 时区，缺省取 agent.schedule.default-timezone',
    next_fire_at    DATETIME(3)  NOT NULL COMMENT '扫描依据：两种触发类型统一按这一列比较',

    request_json    MEDIUMTEXT   NOT NULL COMMENT '完整 AgentTaskRequest 快照（HTTP 侧 Jackson 3 文本）',

    last_task_id    VARCHAR(64)  NULL     COMMENT '最近一次触发提交出的 agent taskId',
    last_fired_at   DATETIME(3)  NULL     COMMENT '最近一次成功提交时刻（墙钟）',
    fire_count      INT          NOT NULL DEFAULT 0 COMMENT '成功提交次数',
    error_message   VARCHAR(512) NULL     COMMENT '扫描提交失败原因（如最终仍队列满）',

    created_at      DATETIME(3)  NOT NULL,
    updated_at      DATETIME(3)  NOT NULL,

    PRIMARY KEY (schedule_id),
    KEY idx_due (status, next_fire_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci
  COMMENT = '定时任务定义：到点提交普通 agent task，执行链路复用 agent_task';
