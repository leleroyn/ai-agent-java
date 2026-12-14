-- 定时任务加「描述」列：管理后台列表需要一眼看出这条定时任务是干什么的。
-- 纯元数据，不参与触发计算，也不会进入提交给 agent_task 的请求快照。
-- 新装由 schema.sql 直接带上；老库升级需手动执行本脚本。

ALTER TABLE agent_schedule
    ADD COLUMN description VARCHAR(256) NULL COMMENT '人类可读的任务说明，仅用于列表展示，不参与触发与提交' AFTER trigger_type;
