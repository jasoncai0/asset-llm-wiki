-- V3: 补充 asset_wiki_log.action_type 枚举注释（7=RESOLVE_CONFLICT 资产解冲突）
ALTER TABLE asset_wiki_log
    MODIFY COLUMN action_type TINYINT NOT NULL COMMENT '动作类型：1=INGEST_RAW 入库，2=COMPILE_WIKI 编译/重编，3=COMMIT_ARTIFACT 产物回写，4=LINT_ALERT 治理告警，5=RESOLVE_ISSUE 消解工单，6=CREATE_LINK 手动加边，7=RESOLVE_CONFLICT 资产解冲突';
