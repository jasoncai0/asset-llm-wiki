-- V6: Reliability (Outbox Lease Recovery) + Generic Structured Fact Claims (Expand-Contract, Online DDL)
-- Follows backend-standards.md:
-- 1. Zero business JSON columns; explicit TINYINT enums & UTC DATETIME(3)
-- 2. No physical foreign keys; deleted_at participates in unique keys
-- 3. Dedicated idx_outbox_locked index so stale PROCESSING recovery uses UNION without OR index collapse

ALTER TABLE outbox_event
    ADD COLUMN locked_until DATETIME(3) NULL COMMENT 'UTC processing lease deadline for stale claim recovery' AFTER next_retry_at,
    ADD KEY idx_outbox_locked (event_status, locked_until, id);

CREATE TABLE IF NOT EXISTS asset_fact_claim (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT 'Primary key',
    tenant_id BIGINT NOT NULL COMMENT 'Tenant ID',
    node_id BIGINT NOT NULL COMMENT 'Owner asset_node.id',
    source_raw_id BIGINT NOT NULL DEFAULT 0 COMMENT 'Source asset_raw_source.id',
    fact_type TINYINT NOT NULL COMMENT '1:COLOR_HEX 2:NUMERIC_SPEC 3:DATE_RULE 4:FORBIDDEN_TERM 5:KEY_VALUE',
    fact_key VARCHAR(64) NOT NULL COMMENT 'Normalized semantic key e.g. primary_color, capacity, price, effective_date',
    fact_value VARCHAR(255) NOT NULL COMMENT 'Original extracted value e.g. #00C896, 330ml, 2026-06-01',
    normalized_value VARCHAR(255) NOT NULL COMMENT 'Canonical value for cross-node conflict comparison',
    evidence_span VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'Verbatim excerpt from raw_text proving grounding',
    deleted_at BIGINT NOT NULL DEFAULT 0 COMMENT '0 if active, epoch millis if soft-deleted',
    created_by VARCHAR(64) NOT NULL DEFAULT 'compiler' COMMENT 'Extractor principal',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT 'UTC creation time',
    PRIMARY KEY (id),
    UNIQUE KEY uk_fact_claim_node_key (tenant_id, node_id, fact_type, fact_key, normalized_value, deleted_at),
    KEY idx_fact_claim_tenant_key (tenant_id, deleted_at, fact_type, fact_key),
    KEY idx_fact_claim_tenant_node (tenant_id, deleted_at, node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Structured Grounded Fact Claims Extracted from Raw Sources';
