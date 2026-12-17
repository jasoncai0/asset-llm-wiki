-- V4：品牌锚点、品牌卡、别名与召回派生数据（expand 迁移，不改 V1–V3 表）
-- 依据 docs/superpowers/specs/2026-12-17-brand-identification-recall-design.md 第 6 节。
-- 所有表按 tenant_id 隔离；业务字段显式列化，不使用 JSON 承载可查询字段。

CREATE TABLE IF NOT EXISTS asset_brand (
    node_id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    canonical_name VARCHAR(128) NOT NULL,
    parent_brand_node_id BIGINT NOT NULL DEFAULT 0,
    normalized_name VARCHAR(128) NOT NULL,
    source TINYINT NOT NULL DEFAULT 1,
    status TINYINT NOT NULL DEFAULT 1,
    version INT NOT NULL DEFAULT 1,
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    updated_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (node_id),
    UNIQUE KEY uk_brand_node (tenant_id, node_id, deleted_at),
    KEY idx_brand_parent (tenant_id, parent_brand_node_id, deleted_at),
    KEY idx_brand_name (tenant_id, normalized_name, deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='品牌实体锚点：指向承载品牌的 asset_node，不复制不移动资产树';

CREATE TABLE IF NOT EXISTS asset_brand_profile (
    node_id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    card_text VARCHAR(1024) NOT NULL DEFAULT '',
    card_token_estimate INT NOT NULL DEFAULT 0,
    source_hash CHAR(64) NOT NULL DEFAULT '',
    embedding_model VARCHAR(64) NOT NULL DEFAULT '',
    embedding_dim INT NOT NULL DEFAULT 0,
    embedded_hash CHAR(64) NOT NULL DEFAULT '',
    profile_version INT NOT NULL DEFAULT 1,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    updated_by VARCHAR(64) NOT NULL DEFAULT 'system',
    version INT NOT NULL DEFAULT 1,
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (node_id),
    UNIQUE KEY uk_brand_profile_node (tenant_id, node_id, deleted_at),
    KEY idx_brand_profile_tenant (tenant_id, deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='品牌卡：90-token 精选身份卡，供 identify 锁定后注入';

CREATE TABLE IF NOT EXISTS asset_alias (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    node_id BIGINT NOT NULL,
    target_kind TINYINT NOT NULL DEFAULT 1 COMMENT '1=BRAND, 2=ASSET',
    normalized_alias VARCHAR(128) NOT NULL,
    display_alias VARCHAR(128) NOT NULL,
    alias_type TINYINT NOT NULL DEFAULT 1 COMMENT '1=MANUAL, 2=SEED, 3=LLM, 4=MINED',
    weight DECIMAL(4,2) NOT NULL DEFAULT 1.00,
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1=ACTIVE, 2=PENDING_REVIEW, 3=REJECTED',
    source_log_id BIGINT NOT NULL DEFAULT 0,
    version INT NOT NULL DEFAULT 1,
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    updated_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_alias (tenant_id, node_id, target_kind, normalized_alias, deleted_at),
    KEY idx_tenant_alias (tenant_id, normalized_alias, deleted_at, status),
    KEY idx_tenant_node (tenant_id, node_id, target_kind, deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='别名/字面匹配词典：同名词可被多个品牌拥有，天然进入 AMBIGUOUS';

CREATE TABLE IF NOT EXISTS asset_embedding (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    node_id BIGINT NOT NULL,
    embedding_kind TINYINT NOT NULL COMMENT '1=BRAND_CARD, 2=ASSET_L1',
    embedding_model VARCHAR(64) NOT NULL,
    embedding_dim INT NOT NULL,
    vector BLOB NOT NULL,
    content_hash CHAR(64) NOT NULL DEFAULT '',
    index_version INT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_embedding (tenant_id, node_id, embedding_kind, embedding_model),
    KEY idx_embedding_kind (tenant_id, embedding_kind, embedding_model)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='向量派生数据：float32 little-endian，仅批量读取，不在线全表扫描';

CREATE TABLE IF NOT EXISTS asset_resolution_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    principal_key VARCHAR(64) NOT NULL DEFAULT '',
    session_hint VARCHAR(128) NOT NULL DEFAULT '',
    query_hash CHAR(64) NOT NULL,
    query_excerpt VARCHAR(255) NOT NULL DEFAULT '',
    result_mode TINYINT NOT NULL COMMENT '1=LOCKED, 2=AMBIGUOUS, 3=UNRESOLVED, 4=FALLBACK',
    resolved_node_id BIGINT NOT NULL DEFAULT 0,
    top_score DECIMAL(6,5) NOT NULL DEFAULT 0,
    score_margin DECIMAL(6,5) NOT NULL DEFAULT 0,
    embedding_provider VARCHAR(64) NOT NULL DEFAULT '',
    embedding_model VARCHAR(64) NOT NULL DEFAULT '',
    latency_ms INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_resolution_tenant (tenant_id, created_at),
    KEY idx_resolution_node (tenant_id, resolved_node_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='指称解析审计与评测日志，异步有界队列写入';

CREATE TABLE IF NOT EXISTS asset_resolution_candidate (
    id BIGINT NOT NULL AUTO_INCREMENT,
    log_id BIGINT NOT NULL,
    node_id BIGINT NOT NULL,
    rank_no INT NOT NULL,
    cosine_score DECIMAL(6,5) NOT NULL DEFAULT 0,
    rrf_score DECIMAL(6,5) NOT NULL DEFAULT 0,
    alias_hit TINYINT NOT NULL DEFAULT 0,
    asset_hit TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_resolution_candidate_log (log_id, rank_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='解析日志候选明细：最多 top5，显式列化';
