-- V1: Asset-Centric LLM Wiki Schema
-- Follows backend-standards.md:
-- 1. UTF8MB4, TINYINT enums, NOT NULL with explicit defaults, no physical foreign keys
-- 2. Large text fields separated into asset_node_content and asset_raw_source
-- 3. Zero business JSON columns; explicit relational edge table asset_wiki_link
-- 4. Optimistic locking (version), soft delete (deleted_at participating in unique keys), UTC audit timestamps

CREATE TABLE IF NOT EXISTS asset_node (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT 'Primary key',
    tenant_id BIGINT NOT NULL COMMENT 'Tenant ID',
    parent_id BIGINT NOT NULL DEFAULT 0 COMMENT 'Parent node ID, 0 for root',
    materialized_path VARCHAR(255) NOT NULL DEFAULT '/' COMMENT 'Materialized tree path e.g. /1/12/45/',
    depth TINYINT NOT NULL DEFAULT 0 COMMENT 'Tree depth starting from 0',
    asset_type TINYINT NOT NULL COMMENT '1:SPACE 2:BRAND_SPEC 3:CHARACTER 4:PRODUCT 5:MATERIAL 6:WIKI_CONCEPT 7:AGENT_ARTIFACT',
    compile_status TINYINT NOT NULL DEFAULT 1 COMMENT '1:PENDING_COMPILE 2:ACTIVE_VERIFIED 3:STALE 4:CONFLICT_DETECTED',
    slug VARCHAR(128) NOT NULL COMMENT 'Tenant-scoped stable identifier slug',
    title VARCHAR(255) NOT NULL COMMENT 'Human-readable asset title',
    l0_summary VARCHAR(512) NOT NULL DEFAULT '' COMMENT 'L0 one-line catalog summary (<=512 chars)',
    primary_color_hex VARCHAR(16) NOT NULL DEFAULT '' COMMENT 'Structured domain fact: extracted brand/asset color hex if present',
    latest_raw_id BIGINT NOT NULL DEFAULT 0 COMMENT 'Latest immutable raw source ID, 0 if pure artifact',
    token_estimate_l0 INT NOT NULL DEFAULT 0 COMMENT 'Estimated tokens for L0 row',
    token_estimate_l1 INT NOT NULL DEFAULT 0 COMMENT 'Estimated tokens for L1 outline',
    token_estimate_l2 INT NOT NULL DEFAULT 0 COMMENT 'Estimated tokens for L2 full compiled content',
    version INT NOT NULL DEFAULT 1 COMMENT 'Optimistic lock version',
    deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '0 if active, epoch millis if soft-deleted',
    created_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT 'Creator principal',
    updated_by VARCHAR(64) NOT NULL DEFAULT 'system' COMMENT 'Updater principal',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC creation time',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT 'UTC update time',
    PRIMARY KEY (id),
    UNIQUE KEY uk_tenant_slug_del (tenant_id, slug, deleted_at),
    KEY idx_tenant_path_del (tenant_id, deleted_at, materialized_path),
    KEY idx_tenant_parent_del (tenant_id, parent_id, deleted_at),
    KEY idx_tenant_status_del (tenant_id, compile_status, deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Unified Asset & Wiki Tree Catalog (L0)';

CREATE TABLE IF NOT EXISTS asset_node_content (
    node_id BIGINT NOT NULL COMMENT '1:1 with asset_node.id',
    tenant_id BIGINT NOT NULL COMMENT 'Tenant ID',
    l1_outline TEXT NOT NULL COMMENT 'L1 structured key facts and bullet summary',
    l2_compiled_md MEDIUMTEXT NOT NULL COMMENT 'L2 compiled wiki markdown with explicit citations',
    schema_version INT NOT NULL DEFAULT 1 COMMENT 'Wiki schema contract version',
    compiler_provider VARCHAR(32) NOT NULL DEFAULT 'deterministic' COMMENT 'Provider used to compile',
    version INT NOT NULL DEFAULT 1 COMMENT 'Optimistic lock version',
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    updated_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (node_id),
    KEY idx_content_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Separated Large Text Storage for L1 & L2 Wiki Content';

CREATE TABLE IF NOT EXISTS asset_raw_source (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    target_node_id BIGINT NOT NULL COMMENT 'Target asset_node.id',
    idempotency_key VARCHAR(128) NOT NULL COMMENT 'Client idempotency key',
    source_name VARCHAR(255) NOT NULL COMMENT 'Original filename or URI',
    mime_type VARCHAR(64) NOT NULL DEFAULT 'text/markdown',
    content_sha256 CHAR(64) NOT NULL COMMENT 'SHA-256 digest of raw_text',
    raw_text MEDIUMTEXT NOT NULL COMMENT 'Immutable primary source text',
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_raw_tenant_idem (tenant_id, idempotency_key),
    KEY idx_raw_tenant_node (tenant_id, target_node_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Immutable Raw Asset Sources (Layer 1 raw/)';

CREATE TABLE IF NOT EXISTS asset_wiki_link (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    source_node_id BIGINT NOT NULL COMMENT 'From node ID',
    target_node_id BIGINT NOT NULL COMMENT 'To node ID',
    link_type TINYINT NOT NULL COMMENT '1:REFERENCES 2:DERIVED_FROM 3:CONTRADICTS 4:SUPERSEDES',
    relation_note VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'Brief explanation of edge',
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_tenant_edge_del (tenant_id, source_node_id, target_node_id, link_type, deleted_at),
    KEY idx_link_tenant_source (tenant_id, deleted_at, source_node_id),
    KEY idx_link_tenant_target (tenant_id, deleted_at, target_node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Explicit Bidirectional Wiki Graph Edges';

CREATE TABLE IF NOT EXISTS asset_acl (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    subject_type TINYINT NOT NULL COMMENT '1:USER 2:ROLE',
    subject_id VARCHAR(64) NOT NULL COMMENT 'User ID or Role code',
    grant_node_id BIGINT NOT NULL COMMENT 'Root node ID of granted subtree',
    grant_path_prefix VARCHAR(255) NOT NULL COMMENT 'Materialized path prefix e.g. /1/2/',
    perm_mask INT NOT NULL DEFAULT 1 COMMENT 'Bitmask: 1=DISCOVER_L0_L1, 2=READ_L2_RAW, 4=WRITE_INGEST, 8=ADMIN_LINT',
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(64) NOT NULL DEFAULT 'system',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_acl_grant (tenant_id, subject_type, subject_id, grant_node_id, deleted_at),
    KEY idx_acl_tenant_subj (tenant_id, deleted_at, subject_type, subject_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Subtree Permission Inheritance Table';

CREATE TABLE IF NOT EXISTS asset_lint_issue (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    primary_node_id BIGINT NOT NULL,
    related_node_id BIGINT NOT NULL DEFAULT 0,
    issue_type TINYINT NOT NULL COMMENT '1:FACT_CONTRADICTION 2:UPSTREAM_STALE 3:ORPHAN_ASSET 4:BROKEN_LINK',
    severity TINYINT NOT NULL DEFAULT 2 COMMENT '1:HIGH 2:MEDIUM 3:LOW',
    issue_status TINYINT NOT NULL DEFAULT 1 COMMENT '1:OPEN 2:RESOLVED 3:IGNORED',
    detail_msg VARCHAR(512) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    deleted_at BIGINT NOT NULL DEFAULT 0,
    created_by VARCHAR(64) NOT NULL DEFAULT 'lint-engine',
    updated_by VARCHAR(64) NOT NULL DEFAULT 'lint-engine',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_lint_tenant_status (tenant_id, issue_status, deleted_at, id),
    KEY idx_lint_tenant_node (tenant_id, primary_node_id, issue_status, deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Wiki Health Governance & Contradiction Ledger';

CREATE TABLE IF NOT EXISTS asset_wiki_log (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    node_id BIGINT NOT NULL DEFAULT 0,
    action_type TINYINT NOT NULL COMMENT '1:INGEST_RAW 2:COMPILE_WIKI 3:COMMIT_ARTIFACT 4:LINT_ALERT 5:RESOLVE_ISSUE',
    actor VARCHAR(64) NOT NULL,
    summary VARCHAR(512) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_log_tenant_id (tenant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Chronological Evolution Audit Ledger (log.md equivalent)';

CREATE TABLE IF NOT EXISTS outbox_event (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    event_type VARCHAR(64) NOT NULL COMMENT 'COMPILE_ASSET',
    aggregate_id BIGINT NOT NULL COMMENT 'Target asset_node.id',
    payload_ref_id BIGINT NOT NULL DEFAULT 0 COMMENT 'Associated raw_source.id',
    preferred_provider VARCHAR(32) NOT NULL DEFAULT '' COMMENT 'Requested LLM provider name',
    event_status TINYINT NOT NULL DEFAULT 0 COMMENT '0:PENDING 1:PROCESSING 2:DONE 3:FAILED',
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    error_msg VARCHAR(255) NOT NULL DEFAULT '',
    version INT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_outbox_poll (event_status, next_retry_at, id),
    KEY idx_outbox_tenant_agg (tenant_id, aggregate_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Transactional Outbox for Async LLM Compilation';

CREATE TABLE IF NOT EXISTS idempotency_record (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    operation_code VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    target_entity_id BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_idem_op (tenant_id, operation_code, idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Idempotency Guard for Write Endpoints';
