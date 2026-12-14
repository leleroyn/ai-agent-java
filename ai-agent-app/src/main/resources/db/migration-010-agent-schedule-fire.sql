-- 定时任务触发历史：一次计划触发一行（同一 schedule_id + due_at 用 upsert 累计 attempts）。
-- 任务执行结果不冗余存储，查询时 LEFT JOIN agent_task 实时带出最终状态。
-- 新装由 schema.sql 直接带上；老库升级需手动执行本脚本。

CREATE TABLE IF NOT EXISTS agent_schedule_fire (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    schedule_id  VARCHAR(64)  NOT NULL COMMENT 'agent_schedule.schedule_id',
    due_at       DATETIME(3)  NOT NULL COMMENT '计划触发时刻（墙钟）；与 schedule_id 共同派生 taskId',
    task_id      VARCHAR(64)  NULL     COMMENT '成功提交产生的 agent taskId；跳过/延迟时为 NULL',
    outcome      VARCHAR(16)  NOT NULL COMMENT 'fired|skipped|ended|deferred|failed，取最后一次结论',
    attempts     INT          NOT NULL DEFAULT 1 COMMENT '同一计划时刻被扫描器尝试的次数',
    reason       VARCHAR(512) NULL     COMMENT '跳过/延迟/失败原因',
    created_at   DATETIME(3)  NOT NULL COMMENT '首次尝试时刻',
    updated_at   DATETIME(3)  NOT NULL COMMENT '最后一次结论时刻',

    PRIMARY KEY (id),
    UNIQUE KEY uk_schedule_due (schedule_id, due_at),
    KEY idx_updated_at (updated_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_general_ci
  COMMENT = '定时任务触发历史：一次计划触发一行，任务结果实时 JOIN agent_task';
