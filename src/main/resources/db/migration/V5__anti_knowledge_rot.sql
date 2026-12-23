-- V5: Anti-Knowledge-Rot Governance Schema (Expand-Contract, backward compatible with V1-V4)
-- Follows backend-standards.md:
-- 1. Zero business JSON columns; explicit TINYINT enums & UTC DATETIME(3) columns
-- 2. Usage stats separated into asset_node_usage_stat to avoid hot updates / optimistic lock contention on asset_node
-- 3. Health snapshots & patrol lease tables for observable, multi-instance safe scheduled patrol

ALTER TABLE asset_node
    ADD COLUMN authority_tier TINYINT NOT NULL DEFAULT 2 COMMENT '1:CANONICAL 2:VERIFIED_DERIVED 3:DRAFT_ARTIFACT 4:SUPERSEDED_ARCHIVE' AFTER compile_status,
    ADD COLUMN freshness_status TINYINT NOT NULL DEFAULT 1 COMMENT '1:FRESH 2:DUE_FOR_REVIEW 3:EXPIRED 4:SUPERSEDED 5:QUARANTINED' AFTER authority_tier,
    ADD COLUMN fact_fingerprint CHAR(64) NOT NULL DEFAULT '' COMMENT 'SHA-256 fingerprint of primary_color_hex + normalized l1_outline' AFTER primary_color_hex,
    ADD COLUMN superseded_by_node_id BIGINT NOT NULL DEFAULT 0 COMMENT 'Replacement node ID if superseded, 0 if active' AFTER latest_raw_id,
    ADD COLUMN valid_from DATETIME(3) NULL COMMENT 'UTC effective start time, NULL means immediate' AFTER superseded_by_node_id,
    ADD COLUMN valid_until DATETIME(3) NULL COMMENT 'UTC expiration time, NULL means never expires' AFTER valid_from,
    ADD COLUMN review_interval_days INT NOT NULL DEFAULT 90 COMMENT 'Periodic review interval in days, 0 disables review' AFTER valid_until,
    ADD COLUMN last_verified_at DATETIME(3) NULL COMMENT 'UTC last verified/compiled timestamp' AFTER review_interval_days,
    ADD COLUMN next_review_at DATETIME(3) NULL COMMENT 'UTC next review due timestamp' AFTER last_verified_at,
    ADD COLUMN last_auto_recompiled_at DATETIME(3) NULL COMMENT 'UTC last auto-heal recompile timestamp for cooldown' AFTER next_review_at,
    ADD KEY idx_node_tenant_freshness (tenant_id, deleted_at, freshness_status, authority_tier),
    ADD KEY idx_node_tenant_expiry (tenant_id, deleted_at, valid_until),
    ADD KEY idx_node_tenant_review (tenant_id, deleted_at, next_review_at);

-- Backfill authority_tier for existing rows without locking semantics surprises
UPDATE asset_node SET authority_tier = 1 WHERE asset_type = 2 AND deleted_at = 0;
UPDATE asset_node SET authority_tier = 3 WHERE asset_type = 7 AND deleted_at = 0;

ALTER TABLE asset_node_content
    ADD COLUMN compiled_raw_id BIGINT NOT NULL DEFAULT 0 COMMENT 'asset_raw_source.id used for this compile' AFTER compiler_provider,
    ADD COLUMN compiled_raw_sha256 CHAR(64) NOT NULL DEFAULT '' COMMENT 'SHA-256 of raw_text used for this compile' AFTER compiled_raw_id,
    ADD COLUMN compiler_model VARCHAR(64) NOT NULL DEFAULT '' COMMENT 'LLM model name used for this compile' AFTER compiled_raw_sha256,
    ADD COLUMN prompt_version INT NOT NULL DEFAULT 1 COMMENT 'Compiler prompt contract version' AFTER compiler_model;

ALTER TABLE asset_lint_issue
    ADD COLUMN root_cause_node_id BIGINT NOT NULL DEFAULT 0 COMMENT 'Root cause node ID for cascaded issues' AFTER related_node_id,
    ADD COLUMN propagation_hop TINYINT NOT NULL DEFAULT 0 COMMENT '0=direct, 1..5=cascaded hops' AFTER root_cause_node_id,
    ADD COLUMN sla_deadline_at DATETIME(3) NULL COMMENT 'UTC SLA deadline before auto-quarantine' AFTER detail_msg;

CREATE TABLE IF NOT EXISTS asset_node_usage_stat (
    node_id BIGINT NOT NULL COMMENT '1:1 with asset_node.id',
    tenant_id BIGINT NOT NULL COMMENT 'Tenant ID',
    hit_count_total BIGINT NOT NULL DEFAULT 0 COMMENT 'Cumulative activation/read hits',
    hit_count_30d INT NOT NULL DEFAULT 0 COMMENT 'Rolling 30-day hit count',
    last_accessed_at DATETIME(3) NULL COMMENT 'UTC last read timestamp',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (node_id),
    KEY idx_usage_tenant_access (tenant_id, last_accessed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Async Read Telemetry for Zombie Detection';

CREATE TABLE IF NOT EXISTS asset_health_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    snapshot_type TINYINT NOT NULL DEFAULT 1 COMMENT '1:SCHEDULED_PATROL 2:MANUAL_LINT',
    health_score TINYINT NOT NULL DEFAULT 100 COMMENT '0-100 composite health score',
    total_active_nodes INT NOT NULL DEFAULT 0,
    fresh_nodes INT NOT NULL DEFAULT 0,
    stale_nodes INT NOT NULL DEFAULT 0,
    conflict_nodes INT NOT NULL DEFAULT 0,
    expired_nodes INT NOT NULL DEFAULT 0,
    quarantined_nodes INT NOT NULL DEFAULT 0,
    draft_artifact_nodes INT NOT NULL DEFAULT 0,
    compiler_drift_nodes INT NOT NULL DEFAULT 0,
    open_high_issues INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_health_tenant_time (tenant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Tenant Knowledge Health Score & Trend Snapshots';

CREATE TABLE IF NOT EXISTS patrol_lease (
    lease_key VARCHAR(64) NOT NULL,
    owner_instance VARCHAR(128) NOT NULL DEFAULT '',
    lease_until DATETIME(3) NOT NULL,
    version INT NOT NULL DEFAULT 1,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (lease_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Lightweight Distributed Lease for Scheduled Knowledge Patrol';
