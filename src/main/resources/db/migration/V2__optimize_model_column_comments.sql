-- V2: 统一并补全数据模型字段注释
-- 仅修改 COMMENT，不改变字段类型、默认值、可空性和索引。
-- 不直接编辑 V1，避免已执行环境的 Flyway checksum 校验失败。

ALTER TABLE asset_node
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '节点主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有业务查询必须带租户隔离',
    MODIFY COLUMN parent_id BIGINT NOT NULL DEFAULT 0 COMMENT '父节点ID，0=根节点；树形邻接表，与 materialized_path 同源',
    MODIFY COLUMN materialized_path VARCHAR(255) NOT NULL DEFAULT '/' COMMENT '物化路径，形如 /1/12/45/；用于子树前缀查询和权限继承，必须与 parent_id 一致',
    MODIFY COLUMN depth TINYINT NOT NULL DEFAULT 0 COMMENT '树深度，根节点=0',
    MODIFY COLUMN asset_type TINYINT NOT NULL COMMENT '资产类型：1=SPACE 空间目录，2=BRAND_SPEC 品牌规范，3=CHARACTER IP角色，4=PRODUCT 产品档案，5=MATERIAL 创意素材，6=WIKI_CONCEPT 概念页，7=AGENT_ARTIFACT Agent产物',
    MODIFY COLUMN compile_status TINYINT NOT NULL DEFAULT 1 COMMENT '编译状态：1=PENDING_COMPILE 待编译，2=ACTIVE_VERIFIED 已编译验证，3=STALE 上游变更待重编，4=CONFLICT_DETECTED 检测到事实冲突；由编译/重编链路推进',
    MODIFY COLUMN slug VARCHAR(128) NOT NULL COMMENT '租户内稳定唯一标识；用于入库幂等、人工引用和 [[slug]]，不含路径',
    MODIFY COLUMN title VARCHAR(255) NOT NULL COMMENT '资产展示标题',
    MODIFY COLUMN l0_summary VARCHAR(512) NOT NULL DEFAULT '' COMMENT 'L0 目录摘要，发现层只读此字段；最长512字符',
    MODIFY COLUMN primary_color_hex VARCHAR(16) NOT NULL DEFAULT '' COMMENT '结构化事实：从原文提取的主色十六进制（如 #0044CC）；无则为空，用于同类型品牌规范的主色冲突判定',
    MODIFY COLUMN latest_raw_id BIGINT NOT NULL DEFAULT 0 COMMENT '最新原始资料ID（asset_raw_source.id）；0=无原文（目录或纯产物）',
    MODIFY COLUMN token_estimate_l0 INT NOT NULL DEFAULT 0 COMMENT 'L0 摘要预估 token 数，用于上下文预算',
    MODIFY COLUMN token_estimate_l1 INT NOT NULL DEFAULT 0 COMMENT 'L1 大纲预估 token 数',
    MODIFY COLUMN token_estimate_l2 INT NOT NULL DEFAULT 0 COMMENT 'L2 编译全文预估 token 数',
    MODIFY COLUMN version INT NOT NULL DEFAULT 1 COMMENT '乐观锁版本号；更新时 WHERE version=?，成功后 +1',
    MODIFY COLUMN deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '软删除时间：0=有效，>0=删除时刻（epoch millis）；参与唯一键',
    MODIFY COLUMN created_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '创建者：system/compiler:<provider>/user:<principal>',
    MODIFY COLUMN updated_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '最后更新者：system/compiler:<provider>/user:<principal>',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 创建时间',
    MODIFY COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT 'UTC 最后更新时间，更新时自动刷新',
    COMMENT='统一资产与 Wiki 树目录（L0）：节点元数据、状态、路径与权限索引';

ALTER TABLE asset_node_content
    MODIFY COLUMN node_id BIGINT NOT NULL COMMENT '节点ID，与 asset_node.id 一对一；同时作为本表主键',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID，冗余用于按租户过滤',
    MODIFY COLUMN l1_outline TEXT NOT NULL COMMENT 'L1 激活层：结构化要点/提纲，由 LLM 或确定性编译器生成',
    MODIFY COLUMN l2_compiled_md MEDIUMTEXT NOT NULL COMMENT 'L2 执行层：完整 Wiki Markdown 正文，含显式引用；不进入 L0/L1 检索',
    MODIFY COLUMN schema_version INT NOT NULL DEFAULT 1 COMMENT 'Wiki 内容契约版本；解析前先校验兼容性',
    MODIFY COLUMN compiler_provider VARCHAR(32) NOT NULL DEFAULT 'deterministic' COMMENT '生成该内容的编译器：deterministic/deepseek 等',
    MODIFY COLUMN version INT NOT NULL DEFAULT 1 COMMENT '乐观锁版本号',
    MODIFY COLUMN created_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '创建者',
    MODIFY COLUMN updated_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '最后更新者',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 创建时间',
    MODIFY COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT 'UTC 最后更新时间',
    COMMENT='节点大文本分表：1:1 保存 L1 大纲与 L2 编译全文，避免撑大主表';

ALTER TABLE asset_raw_source
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '原始资料主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有查询必须带租户隔离',
    MODIFY COLUMN target_node_id BIGINT NOT NULL COMMENT '归属节点ID（asset_node.id）；重编译时复用该节点最新一条原文',
    MODIFY COLUMN idempotency_key VARCHAR(128) NOT NULL COMMENT '客户端幂等键；与 tenant_id 组成唯一键，防重复入库',
    MODIFY COLUMN source_name VARCHAR(255) NOT NULL COMMENT '原始文件名或 URI',
    MODIFY COLUMN mime_type VARCHAR(64) NOT NULL DEFAULT 'text/markdown' COMMENT '原始内容 MIME 类型，默认 text/markdown',
    MODIFY COLUMN content_sha256 CHAR(64) NOT NULL COMMENT 'raw_text 的 SHA-256；用于去重和完整性校验',
    MODIFY COLUMN raw_text MEDIUMTEXT NOT NULL COMMENT '不可变原文；仅追加不覆盖，重编译读取最新一条',
    MODIFY COLUMN deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '软删除时间：0=有效，>0=删除时刻（epoch millis）',
    MODIFY COLUMN created_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '入库操作者',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 入库时间',
    COMMENT='不可变原始资料（Layer 1 raw）：按节点追加，支持回溯与重编译';

ALTER TABLE asset_wiki_link
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '关系边主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有边查询必须带租户隔离',
    MODIFY COLUMN source_node_id BIGINT NOT NULL COMMENT '起点节点ID（asset_node.id）；有向边 source -> target',
    MODIFY COLUMN target_node_id BIGINT NOT NULL COMMENT '终点节点ID（asset_node.id）；应用层禁止 source=target',
    MODIFY COLUMN link_type TINYINT NOT NULL COMMENT '关系类型：1=REFERENCES 引用，2=DERIVED_FROM 衍生自，3=CONTRADICTS 事实冲突，4=SUPERSEDES 版本替代；有向，同一对节点可并存多种类型，参与唯一键',
    MODIFY COLUMN relation_note VARCHAR(255) NOT NULL DEFAULT '' COMMENT '关系说明；编译器写冲突/替代原因，手动边可选，空值用类型中文名',
    MODIFY COLUMN deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '软删除时间：0=有效，>0=删除时刻（epoch millis）；参与唯一键，可重建同三元组',
    MODIFY COLUMN created_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '创建者：compiler:<provider> 编译生成，user:<principal> 手动添加，system 系统初始化',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 创建时间',
    COMMENT='资产显式有向关系边：引用、衍生、冲突、替代四类语义';

ALTER TABLE asset_acl
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '权限授予记录主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有查询必须带租户隔离',
    MODIFY COLUMN subject_type TINYINT NOT NULL COMMENT '授权主体类型：1=USER 用户，2=ROLE 角色',
    MODIFY COLUMN subject_id VARCHAR(64) NOT NULL COMMENT '用户ID或角色编码',
    MODIFY COLUMN grant_node_id BIGINT NOT NULL COMMENT '授权子树的根节点ID（asset_node.id）',
    MODIFY COLUMN grant_path_prefix VARCHAR(255) NOT NULL COMMENT '授权路径前缀，如 /1/2/；节点物化路径以其开头即命中',
    MODIFY COLUMN perm_mask INT NOT NULL DEFAULT 1 COMMENT '权限位掩码：1=DISCOVER_L0_L1 发现，2=READ_L2_RAW 读全文，4=WRITE_INGEST 写入，8=ADMIN_LINT 治理；可按位或组合',
    MODIFY COLUMN deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '软删除时间：0=有效，>0=删除时刻（epoch millis）；参与唯一键',
    MODIFY COLUMN created_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT '授权操作者',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 授权时间',
    COMMENT='子树权限授予表：主体 + 路径前缀 + 权限位掩码';

ALTER TABLE asset_lint_issue
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '问题单主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有查询必须带租户隔离',
    MODIFY COLUMN primary_node_id BIGINT NOT NULL COMMENT '主节点ID（asset_node.id）；问题归属节点，告警以其为入口',
    MODIFY COLUMN related_node_id BIGINT NOT NULL DEFAULT 0 COMMENT '相关节点ID（asset_node.id）；冲突/陈旧的上游或对端，0=无',
    MODIFY COLUMN issue_type TINYINT NOT NULL COMMENT '问题类型：1=FACT_CONTRADICTION 事实冲突，2=UPSTREAM_STALE 上游变更待重编，3=ORPHAN_ASSET 孤儿资产，4=BROKEN_LINK 断链',
    MODIFY COLUMN severity TINYINT NOT NULL DEFAULT 2 COMMENT '严重级别：1=HIGH 高，2=MEDIUM 中，3=LOW 低',
    MODIFY COLUMN issue_status TINYINT NOT NULL DEFAULT 1 COMMENT '处理状态：1=OPEN 打开，2=RESOLVED 已解决，3=IGNORED 已忽略',
    MODIFY COLUMN detail_msg VARCHAR(512) NOT NULL COMMENT '问题详情，面向前端和运维的可读说明',
    MODIFY COLUMN version INT NOT NULL DEFAULT 1 COMMENT '乐观锁版本号；解决/忽略时递增',
    MODIFY COLUMN deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '软删除时间：0=有效，>0=删除时刻（epoch millis）',
    MODIFY COLUMN created_by VARCHAR(64) NOT NULL DEFAULT 'lint-engine' COMMENT '创建者，默认 lint-engine',
    MODIFY COLUMN updated_by VARCHAR(64) NOT NULL DEFAULT 'lint-engine' COMMENT '最后更新者',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 创建时间',
    MODIFY COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT 'UTC 最后更新时间',
    COMMENT='Wiki 治理问题单：事实冲突、上游陈旧、孤儿资产、断链';

ALTER TABLE asset_wiki_log
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '审计日志主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有查询必须带租户隔离',
    MODIFY COLUMN node_id BIGINT NOT NULL DEFAULT 0 COMMENT '关联节点ID（asset_node.id）；0=租户级操作',
    MODIFY COLUMN action_type TINYINT NOT NULL COMMENT '动作类型：1=INGEST_RAW 入库，2=COMPILE_WIKI 编译/重编，3=COMMIT_ARTIFACT 产物回写，4=LINT_ALERT 治理告警，5=RESOLVE_ISSUE 消解问题，6=CREATE_LINK 手动加边',
    MODIFY COLUMN actor VARCHAR(64) NOT NULL COMMENT '操作者：user:<principal>/compiler:<provider>/lint-engine',
    MODIFY COLUMN summary VARCHAR(512) NOT NULL COMMENT '人类可读操作摘要；只追加不更新',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 发生时间',
    COMMENT='节点演进审计日志：只追加的 log.md 等价物';

ALTER TABLE outbox_event
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '事件主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有查询必须带租户隔离',
    MODIFY COLUMN event_type VARCHAR(64) NOT NULL COMMENT '事件类型，当前为 COMPILE_ASSET',
    MODIFY COLUMN aggregate_id BIGINT NOT NULL COMMENT '聚合根ID，指向 asset_node.id',
    MODIFY COLUMN payload_ref_id BIGINT NOT NULL DEFAULT 0 COMMENT '关联原始资料ID（asset_raw_source.id）；0=无',
    MODIFY COLUMN preferred_provider VARCHAR(32) NOT NULL DEFAULT '' COMMENT '请求的 LLM 提供方；空=使用默认路由',
    MODIFY COLUMN event_status TINYINT NOT NULL DEFAULT 0 COMMENT '事件状态：0=PENDING 待处理，1=PROCESSING 处理中，2=DONE 完成，3=FAILED 失败',
    MODIFY COLUMN retry_count INT NOT NULL DEFAULT 0 COMMENT '已重试次数；达到上限后不再自动重试',
    MODIFY COLUMN next_retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '下次可被轮询的时间（UTC）；退避重试使用',
    MODIFY COLUMN error_msg VARCHAR(255) NOT NULL DEFAULT '' COMMENT '最近一次失败原因；成功时为空',
    MODIFY COLUMN version INT NOT NULL DEFAULT 1 COMMENT '乐观锁版本号',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 创建时间',
    MODIFY COLUMN updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT 'UTC 最后更新时间',
    COMMENT='事务性 Outbox：异步编译事件';

ALTER TABLE idempotency_record
    MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT COMMENT '幂等记录主键，自增',
    MODIFY COLUMN tenant_id BIGINT NOT NULL COMMENT '租户ID；所有查询必须带租户隔离',
    MODIFY COLUMN operation_code VARCHAR(64) NOT NULL COMMENT '操作编码，如 INGEST_RAW',
    MODIFY COLUMN idempotency_key VARCHAR(128) NOT NULL COMMENT '客户端幂等键；与租户+操作组成唯一键',
    MODIFY COLUMN target_entity_id BIGINT NOT NULL COMMENT '首次请求创建或命中的目标实体ID',
    MODIFY COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC 记录时间',
    COMMENT='写接口幂等记录：租户 + 操作 + 幂等键唯一';
