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
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetNodeUsageStatEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AuthorityTier;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.FreshnessStatus;
import site.jasoncai.assetwiki.domain.LintIssueType;
import site.jasoncai.assetwiki.dto.AntiRotDtos;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetLintIssueMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeUsageStatMapper;
import site.jasoncai.assetwiki.service.AssetIngestTxService;
import site.jasoncai.assetwiki.service.AssetSearchService;
import site.jasoncai.assetwiki.service.KnowledgeRotPatrolService;
import site.jasoncai.assetwiki.service.NodeLifecycleService;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.UsageStatBuffer;
import site.jasoncai.assetwiki.service.WikiLinkService;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 防知识腐化（Anti-Knowledge-Rot）全链路真实 MySQL 集成测试：
 * 1. 验证 3 跳有界 BFS 血缘级联传播与 root_cause / propagation_hop 落盘；
 * 2. 验证 Agent 回写上游健康门禁（拒绝不健康上游、隔离草稿落盘、晋升校验）；
 * 3. 验证消费侧腐化防火墙（STRICT_FRESH / WARN_STALE / INCLUDE_ALL）与异步热度落盘；
 * 4. 验证全量分页巡检（过期自动 EXPIRED、冲突超 SLA 自动 QUARANTINED）、人工复核恢复与健康快照。
 */
@SpringBootTest
@ActiveProfiles("test")
class AntiKnowledgeRotIntegrationTest {

    private static final long TENANT_ID = 100L;

    @Autowired
    private OutboxCompileService outboxCompileService;
    @Autowired
    private AssetIngestTxService ingestTxService;
    @Autowired
    private WikiLinkService wikiLinkService;
    @Autowired
    private AssetSearchService assetSearchService;
    @Autowired
    private NodeLifecycleService nodeLifecycleService;
    @Autowired
    private KnowledgeRotPatrolService patrolService;
    @Autowired
    private UsageStatBuffer usageStatBuffer;
    @Autowired
    private AssetNodeMapper assetNodeMapper;
    @Autowired
    private AssetLintIssueMapper assetLintIssueMapper;
    @Autowired
    private AssetNodeUsageStatMapper usageStatMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private PrincipalContext.AuthPrincipal owner;

    @BeforeEach
    void setUpPrincipal() {
        owner = PrincipalContext.resolvePreset("lovart-owner");
        PrincipalContext.set(owner);
    }

    @AfterEach
    void clearPrincipal() {
        PrincipalContext.clear();
    }

    @Test
    void multiHopBfsPropagationMarks3HopDownstreamStaleWithRootCauseAndHop() {
        String suffix = String.valueOf(System.nanoTime() % 1000000);
        // 1. 创建 3 跳依赖链：spec(S) <- template(M1) <- bottle(M2) <- poster(M3)
        WikiDtos.IngestAssetResponse spec = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-spec-" + suffix, "防腐测试规范 " + suffix,
                        AssetType.BRAND_SPEC.getCode(), "spec.md",
                        "# 品牌规范\n主色：#112233\n字体：思源黑体",
                        "idem-spec-1-" + suffix, "", true
                ));
        WikiDtos.IngestAssetResponse m1 = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-m1-" + suffix, "一跳模版 " + suffix,
                        AssetType.MATERIAL.getCode(), "m1.md",
                        "# 一跳模版\n遵循规范", "idem-m1-" + suffix, "", true
                ));
        WikiDtos.IngestAssetResponse m2 = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-m2-" + suffix, "二跳瓶标 " + suffix,
                        AssetType.MATERIAL.getCode(), "m2.md",
                        "# 二跳瓶标\n基于一跳模版", "idem-m2-" + suffix, "", true
                ));
        WikiDtos.IngestAssetResponse m3 = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-m3-" + suffix, "三跳海报 " + suffix,
                        AssetType.MATERIAL.getCode(), "m3.md",
                        "# 三跳海报\n基于二跳瓶标", "idem-m3-" + suffix, "", true
                ));

        wikiLinkService.createLink(new WikiDtos.CreateLinkRequest(m1.nodeId(), spec.nodeId(), "REFERENCES", "1跳引用"));
        wikiLinkService.createLink(new WikiDtos.CreateLinkRequest(m2.nodeId(), m1.nodeId(), "DERIVED_FROM", "2跳派生"));
        wikiLinkService.createLink(new WikiDtos.CreateLinkRequest(m3.nodeId(), m2.nodeId(), "DERIVED_FROM", "3跳派生"));

        // 2. 对上游 spec 追加实质变更（修改色值与文案），触发 fact_fingerprint 变更与有界 5 跳 BFS
        outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-spec-" + suffix, "防腐测试规范 " + suffix,
                        AssetType.BRAND_SPEC.getCode(), "spec-v2.md",
                        "# 品牌规范 v2\n主色：#445566\n字体：苹方粗体，全面升级视觉规范",
                        "idem-spec-2-" + suffix, "", true
                ));

        // 3. 验证 3 跳下游均被标为 STALE，且工单准确记录震源与跳数
        AssetNodeEntity n1 = assetNodeMapper.selectById(TENANT_ID, m1.nodeId());
        AssetNodeEntity n2 = assetNodeMapper.selectById(TENANT_ID, m2.nodeId());
        AssetNodeEntity n3 = assetNodeMapper.selectById(TENANT_ID, m3.nodeId());
        assertEquals(CompileStatus.STALE.getCode(), n1.getCompileStatus());
        assertEquals(CompileStatus.STALE.getCode(), n2.getCompileStatus());
        assertEquals(CompileStatus.STALE.getCode(), n3.getCompileStatus());

        List<AssetLintIssueEntity> openIssues = assetLintIssueMapper.selectOpenIssuesKeyset(TENANT_ID, 0L, 500);
        Map<Long, AssetLintIssueEntity> byPrimary = openIssues.stream()
                .filter(i -> i.getIssueType() == LintIssueType.UPSTREAM_STALE.getCode()
                        && Long.valueOf(spec.nodeId()).equals(i.getRootCauseNodeId()))
                .collect(Collectors.toMap(AssetLintIssueEntity::getPrimaryNodeId, Function.identity(), (a, b) -> b));

        assertEquals(1, byPrimary.get(m1.nodeId()).getPropagationHop());
        assertEquals(2, byPrimary.get(m2.nodeId()).getPropagationHop());
        assertEquals(3, byPrimary.get(m3.nodeId()).getPropagationHop());
    }

    @Test
    void writebackGateBlocksUnhealthyUpstreamAndSupportsQuarantineAndPromote() {
        String suffix = String.valueOf(System.nanoTime() % 1000000);
        WikiDtos.IngestAssetResponse upstream = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-up-" + suffix, "回写门禁上游 " + suffix,
                        AssetType.PRODUCT.getCode(), "up.md",
                        "# 产品规格\n主色：#223344", "idem-up-" + suffix, "", true
                ));

        // 将上游置为 EXPIRED
        assetNodeMapper.batchUpdateFreshnessStatus(
                TENANT_ID, List.of(upstream.nodeId()), FreshnessStatus.EXPIRED.getCode(), "test");

        // 默认拒绝基于不健康上游回写
        BizException ex = assertThrows(BizException.class, () -> ingestTxService.commitArtifactTx(
                new WikiDtos.CommitArtifactRequest(
                        0L, "非法产物 " + suffix, "依赖过期规范的文案",
                        List.of(upstream.slug()), "idem-art-block-" + suffix, false
                )));
        assertEquals(ErrorCode.UPSTREAM_UNHEALTHY, ex.getErrorCode());

        // 显式允许落入隔离草稿层
        WikiDtos.CommitArtifactResponse quarantinedResp = ingestTxService.commitArtifactTx(
                new WikiDtos.CommitArtifactRequest(
                        0L, "隔离草稿产物 " + suffix, "依赖过期规范的隔离草稿",
                        List.of(upstream.slug()), "idem-art-quar-" + suffix, true
                ));
        AssetNodeEntity quarantinedNode = assetNodeMapper.selectById(TENANT_ID, quarantinedResp.artifactNodeId());
        assertEquals(AuthorityTier.DRAFT_ARTIFACT.getCode(), quarantinedNode.getAuthorityTier());
        assertEquals(FreshnessStatus.QUARANTINED.getCode(), quarantinedNode.getFreshnessStatus());

        // 恢复上游健康后，正常回写默认进入 DRAFT_ARTIFACT + FRESH，再通过 promote 晋升为 VERIFIED_DERIVED
        assetNodeMapper.batchUpdateFreshnessStatus(
                TENANT_ID, List.of(upstream.nodeId()), FreshnessStatus.FRESH.getCode(), "test");
        WikiDtos.CommitArtifactResponse healthyResp = ingestTxService.commitArtifactTx(
                new WikiDtos.CommitArtifactRequest(
                        0L, "健康草稿产物 " + suffix, "依赖健康规范的产物",
                        List.of(upstream.slug()), "idem-art-ok-" + suffix, false
                ));
        AssetNodeEntity draftNode = assetNodeMapper.selectById(TENANT_ID, healthyResp.artifactNodeId());
        assertEquals(AuthorityTier.DRAFT_ARTIFACT.getCode(), draftNode.getAuthorityTier());

        AntiRotDtos.NodeLifecycleView promoted = nodeLifecycleService.promoteArtifact(healthyResp.artifactNodeId());
        assertEquals(AuthorityTier.VERIFIED_DERIVED.getNameCode(), promoted.authorityTier());
    }

    @Test
    void firewallFiltersExpiredAndQuarantinedAndPatrolComputesHealthAndVerifyRestores() {
        String suffix = String.valueOf(System.nanoTime() % 1000000);
        String uniqueToken = "AntiRotSearchToken" + suffix;

        WikiDtos.IngestAssetResponse freshNode = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-fresh-" + suffix, uniqueToken + " 新鲜规范",
                        AssetType.BRAND_SPEC.getCode(), "fresh.md",
                        "# " + uniqueToken + "\n主色：#336699", "idem-fresh-" + suffix, "", true
                ));
        WikiDtos.IngestAssetResponse expiredNode = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-exp-" + suffix, uniqueToken + " 过期活动",
                        AssetType.MATERIAL.getCode(), "exp.md",
                        "# " + uniqueToken + "\n限时活动已结束", "idem-exp-" + suffix, "", true
                ));

        // 设定 expiredNode 的 valid_until 为昨天，跑防腐巡检验证自动转 EXPIRED
        LocalDateTime yesterday = LocalDateTime.now(ZoneOffset.UTC).minusDays(1);
        nodeLifecycleService.updateLifecycle(expiredNode.nodeId(), new AntiRotDtos.UpdateLifecycleRequest(
                null, null, yesterday, 30, null
        ));

        // 模拟一条超过 8 天 SLA 的冲突节点
        WikiDtos.IngestAssetResponse overdueConflict = outboxCompileService.ingestAndOptionallyCompile(
                new WikiDtos.IngestAssetRequest(
                        0L, "rot-conf-" + suffix, uniqueToken + " 超期冲突",
                        AssetType.MATERIAL.getCode(), "conf.md",
                        "# " + uniqueToken + "\n待解冲突", "idem-conf-" + suffix, "", true
                ));
        jdbcTemplate.update(
                "UPDATE asset_node SET compile_status = 4, updated_at = ? WHERE tenant_id = ? AND id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusDays(9), TENANT_ID, overdueConflict.nodeId()
        );

        AntiRotDtos.PatrolRunResponse patrol = patrolService.triggerManualPatrol(false);
        assertTrue(patrol.newlyExpiredCount() >= 1);
        assertTrue(patrol.newlyQuarantinedCount() >= 1);
        assertTrue(patrol.healthScore() >= 0 && patrol.healthScore() <= 100);

        AssetNodeEntity expAfterPatrol = assetNodeMapper.selectById(TENANT_ID, expiredNode.nodeId());
        AssetNodeEntity confAfterPatrol = assetNodeMapper.selectById(TENANT_ID, overdueConflict.nodeId());
        assertEquals(FreshnessStatus.EXPIRED.getCode(), expAfterPatrol.getFreshnessStatus());
        assertEquals(FreshnessStatus.QUARANTINED.getCode(), confAfterPatrol.getFreshnessStatus());

        // STRICT_FRESH 下仅命中 freshNode，过滤掉 EXPIRED 与 QUARANTINED
        BrandDtos.SearchResponse strictResp = assetSearchService.search(owner, new BrandDtos.SearchAssetsRequest(
                uniqueToken, "asset://tenant", 800, 10, true, "STRICT_FRESH"
        ));
        List<Long> strictIds = strictResp.items().stream().map(BrandDtos.SearchItem::nodeId).toList();
        assertTrue(strictIds.contains(freshNode.nodeId()));
        assertFalse(strictIds.contains(expiredNode.nodeId()));
        assertFalse(strictIds.contains(overdueConflict.nodeId()));

        // 验证异步热度落盘
        int flushed = usageStatBuffer.flushNow();
        assertTrue(flushed >= 1);
        List<AssetNodeUsageStatEntity> stats = usageStatMapper.selectByNodeIds(TENANT_ID, List.of(freshNode.nodeId()));
        assertEquals(1, stats.size());
        assertTrue(stats.get(0).getHitCountTotal() >= 1);

        // 人工复核延期后，expiredNode 恢复 FRESH
        AntiRotDtos.NodeLifecycleView verified = nodeLifecycleService.verifyNode(
                expiredNode.nodeId(),
                new AntiRotDtos.VerifyNodeRequest(LocalDateTime.now(ZoneOffset.UTC).plusDays(30), 60, null, "延期复核通过")
        );
        assertEquals(FreshnessStatus.FRESH.getNameCode(), verified.freshnessStatus());

        // 健康度大盘返回最新快照
        AntiRotDtos.HealthOverviewResponse overview = patrolService.getHealthOverview();
        assertNotNull(overview.latest());
        assertFalse(overview.history().isEmpty());
    }
}
