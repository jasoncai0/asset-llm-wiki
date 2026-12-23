package site.jasoncai.assetwiki;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetFactClaimEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FactType;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;
import site.jasoncai.assetwiki.mapper.AssetFactClaimMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.service.AclGrantCache;
import site.jasoncai.assetwiki.service.AssetIdentifyService;
import site.jasoncai.assetwiki.service.AssetIngestTxService;
import site.jasoncai.assetwiki.service.BrandAnchorService;
import site.jasoncai.assetwiki.service.L0CatalogCache;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
import site.jasoncai.assetwiki.service.ResolutionAuditBuffer;
import site.jasoncai.assetwiki.service.WikiLintService;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 架构加固 1–5 步真实 MySQL 集成测试：
 * 1. Outbox 僵死 PROCESSING 租约回收、UTC 退避时间对齐、回写 slug 零碰撞、fail-closed 鉴权开关
 * 2. WikiLintService 统一委托 KnowledgeRotPatrolService 全量巡检并落健康快照
 * 3. AclGrantCache 与 L0CatalogCache 剥离，ACL 变更后即使不清空 L0 缓存也不会越权命中
 * 4. Aho-Corasick 长句（>120 字）末尾品牌零截断命中、V4 向量与解析审计表真实落库、突破 200 节点上限问答召回
 * 5. asset_fact_claim 通用多类型结构化事实抽取与 Grounding 证据落库
 */
@SpringBootTest
@ActiveProfiles("test")
class ArchitectureHardeningIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AssetNodeMapper assetNodeMapper;
    @Autowired
    private AssetAclMapper assetAclMapper;
    @Autowired
    private AssetFactClaimMapper assetFactClaimMapper;
    @Autowired
    private AssetIngestTxService assetIngestTxService;
    @Autowired
    private OutboxCompileService outboxCompileService;
    @Autowired
    private ProgressiveWikiService progressiveWikiService;
    @Autowired
    private WikiLintService wikiLintService;
    @Autowired
    private BrandAnchorService brandAnchorService;
    @Autowired
    private AssetIdentifyService assetIdentifyService;
    @Autowired
    private ResolutionAuditBuffer resolutionAuditBuffer;
    @Autowired
    private L0CatalogCache l0CatalogCache;
    @Autowired
    private AclGrantCache aclGrantCache;

    private long rootSpaceId;
    private long publicSpaceId;

    @BeforeEach
    void resetDb() {
        jdbcTemplate.execute("TRUNCATE TABLE asset_fact_claim");
        jdbcTemplate.execute("TRUNCATE TABLE asset_resolution_candidate");
        jdbcTemplate.execute("TRUNCATE TABLE asset_resolution_log");
        jdbcTemplate.execute("TRUNCATE TABLE asset_embedding");
        jdbcTemplate.execute("TRUNCATE TABLE asset_alias");
        jdbcTemplate.execute("TRUNCATE TABLE asset_brand_profile");
        jdbcTemplate.execute("TRUNCATE TABLE asset_brand");
        jdbcTemplate.execute("TRUNCATE TABLE asset_health_snapshot");
        jdbcTemplate.execute("TRUNCATE TABLE asset_node_usage_stat");
        jdbcTemplate.execute("TRUNCATE TABLE patrol_lease");
        jdbcTemplate.execute("TRUNCATE TABLE asset_node");
        jdbcTemplate.execute("TRUNCATE TABLE asset_node_content");
        jdbcTemplate.execute("TRUNCATE TABLE asset_raw_source");
        jdbcTemplate.execute("TRUNCATE TABLE asset_wiki_link");
        jdbcTemplate.execute("TRUNCATE TABLE asset_acl");
        jdbcTemplate.execute("TRUNCATE TABLE asset_lint_issue");
        jdbcTemplate.execute("TRUNCATE TABLE asset_wiki_log");
        jdbcTemplate.execute("TRUNCATE TABLE outbox_event");
        jdbcTemplate.execute("TRUNCATE TABLE idempotency_record");

        l0CatalogCache.evictTenantNow(100L);
        l0CatalogCache.evictTenantNow(200L);

        AssetNodeEntity root = insertSpace(100L, 0L, "/", 0, "root", "Root");
        rootSpaceId = root.getId();
        AssetNodeEntity pub = insertSpace(100L, rootSpaceId, root.getMaterializedPath(), 1, "pub", "Public");
        publicSpaceId = pub.getId();

        grantRole(100L, "ROLE_BRAND_OWNER", 0L, "/", PermBit.FULL_CONTROL);
        grantRole(100L, "ROLE_CONTRACTOR", publicSpaceId, pub.getMaterializedPath(), PermBit.READ_ALL);

        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
    }

    @AfterEach
    void tearDown() {
        PrincipalContext.clear();
    }

    @Test
    void step1_shouldRecoverStaleProcessingOutboxAndAlignRetryToUtcAndPreventSlugCollision() {
        // 1. Fail-closed 开关验证
        BizException ex = assertThrows(BizException.class, () -> PrincipalContext.resolvePreset("", false));
        assertEquals(ErrorCode.UNAUTHORIZED.getCode(), ex.getErrorCode().getCode());

        // 2. 模拟 Outbox 事件认领后进程崩溃（event_status=1 且 locked_until 已过期）
        WikiDtos.IngestAssetResponse ingested = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        publicSpaceId, "stale-outbox-node", "Stale Outbox Node", AssetType.MATERIAL.getCode(),
                        "stale.md", "Primary color #112233.", "idem-stale-outbox", "deterministic", false
                )
        );
        assertTrue(ingested.outboxEventId() > 0);
        jdbcTemplate.update(
                "UPDATE outbox_event SET event_status = 1, locked_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 60 SECOND) WHERE id = ?",
                ingested.outboxEventId()
        );

        int recovered = outboxCompileService.drainPendingBatch(10);
        assertEquals(1, recovered, "过期的 PROCESSING 僵死事件必须被自动回收并编译完成");
        AssetNodeEntity node = assetNodeMapper.selectById(100L, ingested.nodeId());
        assertEquals(CompileStatus.ACTIVE_VERIFIED.getCode(), node.getCompileStatus());
        Integer finalStatus = jdbcTemplate.queryForObject(
                "SELECT event_status FROM outbox_event WHERE id = ?", Integer.class, ingested.outboxEventId());
        assertEquals(2, finalStatus);

        // 3. 验证失败退避使用 UTC 而非本地时区（与当前 UTC 差值在 30 秒内，绝不会差 8 小时）
        OutboxEventEntity fakeEv = new OutboxEventEntity();
        fakeEv.setId(ingested.outboxEventId());
        fakeEv.setRetryCount(0);
        assetIngestTxService.markOutboxFailureTx(fakeEv, 3, "simulated timeout");
        Timestamp nextRetryTs = jdbcTemplate.queryForObject(
                "SELECT next_retry_at FROM outbox_event WHERE id = ?", Timestamp.class, ingested.outboxEventId());
        assertNotNull(nextRetryTs);
        long diffSec = Math.abs(Duration.between(Instant.now(), nextRetryTs.toInstant()).getSeconds());
        assertTrue(diffSec < 60, "next_retry_at 必须与 UTC 对齐，实际偏差秒数=" + diffSec);

        // 4. 同毫秒连续回写 5 个产物，slug 零碰撞
        Set<String> slugs = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            WikiDtos.CommitArtifactResponse resp = assetIngestTxService.commitArtifactTx(
                    new WikiDtos.CommitArtifactRequest(publicSpaceId, "Artifact " + i, "Body " + i, List.of(), "art-idem-" + i));
            assertTrue(slugs.add(resp.slug()), "并发回写产物 slug 不应碰撞");
        }
    }

    @Test
    void step2And3_shouldUnifyLintPatrolAndDecoupleAclFromL0CatalogCache() {
        outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        publicSpaceId, "orphan-node", "Orphan Node", AssetType.MATERIAL.getCode(),
                        "orphan.md", "Standalone doc without links.", "idem-orphan", "deterministic", true
                )
        );

        // Step 2：WikiLintService 统一走 KnowledgeRotPatrolService，必然产出健康快照
        WikiDtos.LintReportResponse lint = wikiLintService.runFullLintScan();
        assertTrue(lint.orphanCount() >= 1);
        Integer snapCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM asset_health_snapshot WHERE tenant_id = 100", Integer.class);
        assertEquals(1, snapCount, "WikiLintService.runFullLintScan 必须产出健康度快照");

        // Step 3：外包角色先预热 L0 缓存，随后撤销其 ACL 并只失效 AclGrantCache（不清空 L0CatalogCache）
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-contractor"));
        WikiDtos.DiscoverTreeResponse beforeRevoke = progressiveWikiService.discoverTree(0L, 100, false);
        assertTrue(beforeRevoke.visibleNodeCount() >= 2);

        jdbcTemplate.update("UPDATE asset_acl SET deleted_at = 1 WHERE tenant_id = 100 AND subject_id = 'ROLE_CONTRACTOR'");
        aclGrantCache.evictTenantNow(100L);

        WikiDtos.DiscoverTreeResponse afterRevoke = progressiveWikiService.discoverTree(0L, 100, false);
        assertEquals(0, afterRevoke.visibleNodeCount(), "ACL 撤销后必须立刻生效，不得命中旧权限下的 L0 目录缓存");
    }

    @Test
    void step4_shouldSupportLongQueryAhoCorasickAndVectorAuditAndOver200NodesQuery() {
        // 1. Aho-Corasick 长句末尾品牌零截断识别 + V4 embedding & audit 真实落库
        PrincipalContext.AuthPrincipal owner = PrincipalContext.resolvePreset("lovart-owner");
        AssetNodeEntity brandNode = insertSpace(100L, rootSpaceId, "/" + rootSpaceId + "/", 1, "brand-nebula", "星云饮品");
        brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                brandNode.getId(), "星云饮品", null, List.of("星云气泡"), "[品牌] 星云饮品\n[调性] 清爽夏日气泡水", null, null));

        Integer embCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM asset_embedding WHERE tenant_id = 100 AND node_id = ?", Integer.class, brandNode.getId());
        assertEquals(1, embCount, "品牌登记必须生成 V4 asset_embedding 向量");

        String longQuery = "这是一段超过一百二十字的复杂跨部门设计需求背景说明，包含了春季渠道投放预算、线下商超陈列规范、门店冷柜温度要求、"
                + "电商主图转化率复盘以及社媒达人种草排期等大量前置背景信息，最后请帮我核对星云气泡的官方视觉规范。";
        BrandDtos.IdentifyResponse identified = assetIdentifyService.identify(owner,
                new BrandDtos.IdentifyRequest(longQuery, null, null, 3));
        assertEquals("LOCKED", identified.resolution(), "Aho-Corasick 必须支持超长句末尾品牌零截断锁定");
        assertEquals(brandNode.getId(), identified.resolvedNodeId());

        assertTrue(resolutionAuditBuffer.flushNow() >= 1);
        Integer auditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM asset_resolution_log WHERE tenant_id = 100", Integer.class);
        assertTrue(auditCount != null && auditCount >= 1, "解析审计日志必须异步落库到 asset_resolution_log");

        // 2. 突破 200 节点上限：写入 215 个节点，目标关键词落在第 215 个节点，progressiveQuery 必须命中
        for (int i = 1; i <= 215; i++) {
            AssetNodeEntity n = new AssetNodeEntity();
            n.setTenantId(100L);
            n.setParentId(publicSpaceId);
            n.setMaterializedPath("/" + rootSpaceId + "/" + publicSpaceId + "/");
            n.setDepth(2);
            n.setAssetType(AssetType.MATERIAL.getCode());
            n.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
            n.setSlug("bulk-node-" + i);
            n.setTitle(i == 215 ? "独角兽限定礼盒视觉规范" : "常规归档素材 " + i);
            n.setL0Summary(i == 215 ? "独角兽限定礼盒主色与包装规格说明" : "常规素材摘要 " + i);
            n.setPrimaryColorHex("");
            n.setLatestRawId(0L);
            n.setTokenEstimateL0(12);
            n.setTokenEstimateL1(30);
            n.setTokenEstimateL2(80);
            n.setCreatedBy("test");
            n.setUpdatedBy("test");
            assetNodeMapper.insertNode(n);
            assetNodeMapper.updateMaterializedPath(100L, n.getId(),
                    "/" + rootSpaceId + "/" + publicSpaceId + "/" + n.getId() + "/");
        }

        WikiDtos.ProgressiveQueryResponse qr = progressiveWikiService.progressiveQuery(
                new WikiDtos.ProgressiveQueryRequest("独角兽限定礼盒", 1200, "deterministic", false, null, ""));
        assertTrue(qr.loadedTraces().stream().anyMatch(t -> "bulk-node-215".equals(t.slug())),
                "progressiveQuery 必须突破 200 节点上限命中第 215 号节点");
    }

    @Test
    void step5_shouldExtractAndPersistMultiTypeGroundedFactClaims() {
        String rawText = """
                # 2026 夏季主力瓶标规范
                - 品牌主色：#00C896（极光薄荷绿）
                - 单瓶容量：330ml，建议零售价 ¥12.9
                - 生效日期：2026-06-01
                - 视觉红线：严禁在瓶身使用荧光粉或暗沉灰底
                """;
        WikiDtos.IngestAssetResponse resp = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        publicSpaceId, "summer-spec-claims", "2026 夏季主力瓶标规范", AssetType.BRAND_SPEC.getCode(),
                        "summer-spec.md", rawText, "idem-claims-1", "deterministic", true
                )
        );
        assertEquals("ACTIVE_VERIFIED", resp.compileStatus());

        List<AssetFactClaimEntity> claims = assetFactClaimMapper.selectByNodeId(100L, resp.nodeId());
        assertTrue(claims.stream().anyMatch(c -> c.getFactType() == FactType.COLOR_HEX.getCode() && "#00C896".equals(c.getNormalizedValue())));
        assertTrue(claims.stream().anyMatch(c -> c.getFactType() == FactType.NUMERIC_SPEC.getCode() && "330ml".equals(c.getNormalizedValue())));
        assertTrue(claims.stream().anyMatch(c -> c.getFactType() == FactType.NUMERIC_SPEC.getCode() && "¥12.9".equals(c.getNormalizedValue())));
        assertTrue(claims.stream().anyMatch(c -> c.getFactType() == FactType.DATE_RULE.getCode() && "2026-06-01".equals(c.getNormalizedValue())));
        assertTrue(claims.stream().anyMatch(c -> c.getFactType() == FactType.FORBIDDEN_TERM.getCode() && c.getFactValue().contains("严禁在瓶身使用荧光粉")));
    }

    private AssetNodeEntity insertSpace(long tenantId, long parentId, String parentPath, int depth, String slug, String title) {
        AssetNodeEntity n = new AssetNodeEntity();
        n.setTenantId(tenantId);
        n.setParentId(parentId);
        n.setMaterializedPath(parentPath);
        n.setDepth(depth);
        n.setAssetType(AssetType.SPACE.getCode());
        n.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
        n.setSlug(slug);
        n.setTitle(title);
        n.setL0Summary("Space " + title);
        n.setPrimaryColorHex("");
        n.setLatestRawId(0L);
        n.setTokenEstimateL0(10);
        n.setTokenEstimateL1(0);
        n.setTokenEstimateL2(0);
        n.setCreatedBy("test");
        n.setUpdatedBy("test");
        assetNodeMapper.insertNode(n);
        String finalPath = parentPath + n.getId() + "/";
        n.setMaterializedPath(finalPath);
        assetNodeMapper.updateMaterializedPath(tenantId, n.getId(), finalPath);
        return n;
    }

    private void grantRole(long tenantId, String role, long grantNodeId, String prefix, int mask) {
        AssetAclEntity acl = new AssetAclEntity();
        acl.setTenantId(tenantId);
        acl.setSubjectType(2);
        acl.setSubjectId(role);
        acl.setGrantNodeId(grantNodeId);
        acl.setGrantPathPrefix(prefix);
        acl.setPermMask(mask);
        acl.setCreatedBy("test");
        assetAclMapper.insertGrant(acl);
    }
}
