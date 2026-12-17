package site.jasoncai.assetwiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.common.SqlCountHolder;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.AgentConsistencyDtos;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.DeepSeekLlmProvider;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.service.AgentConsistencyDemoService;
import site.jasoncai.assetwiki.service.AssetConflictService;
import site.jasoncai.assetwiki.service.L0CatalogCache;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
import site.jasoncai.assetwiki.service.WikiLinkService;
import site.jasoncai.assetwiki.service.WikiLintService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 MySQL 集成测试，验证后端规范红线：
 * 1. O(1) SQL 条数：1 个资产节点与 50 个资产节点执行相同条数 SQL（零 N+1）
 * 2. 编译期冲突检测与通过 Outbox 传播下游 STALE（LLM 调用在事务之外）
 * 3. 服务端三层权限树与租户隔离
 * 4. 写接口幂等与乐观锁冲突保护
 * 5. MCP JSON-RPC 协议与产物复利回写
 * 6. DeepSeek SSRF 主机校验
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AssetWikiRedlineIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AssetNodeMapper assetNodeMapper;
    @Autowired
    private AssetAclMapper assetAclMapper;
    @Autowired
    private OutboxCompileService outboxCompileService;
    @Autowired
    private ProgressiveWikiService progressiveWikiService;
    @Autowired
    private WikiLintService wikiLintService;
    @Autowired
    private WikiLinkService wikiLinkService;
    @Autowired
    private AssetConflictService assetConflictService;
    @Autowired
    private AgentConsistencyDemoService agentConsistencyDemoService;
    @Autowired
    private L0CatalogCache l0CatalogCache;
    @Autowired
    private DeepSeekLlmProvider deepSeekLlmProvider;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    private long rootSpaceId;
    private long coreSecretSpaceId;
    private long publicSpaceId;

    @BeforeEach
    void resetDatabase() {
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
        AssetNodeEntity core = insertSpace(100L, rootSpaceId, root.getMaterializedPath(), 1, "core-secret", "Core Secret");
        coreSecretSpaceId = core.getId();
        AssetNodeEntity pub = insertSpace(100L, rootSpaceId, root.getMaterializedPath(), 1, "pub-kit", "Public Kit");
        publicSpaceId = pub.getId();

        grantRole(100L, "ROLE_BRAND_OWNER", 0L, "/", PermBit.FULL_CONTROL);
        grantRole(100L, "ROLE_CONTRACTOR", publicSpaceId, pub.getMaterializedPath(),
                PermBit.READ_ALL | PermBit.WRITE_INGEST);
    }

    @Test
    void shouldMaintainConstantSqlCountBetween1NodeAnd50Nodes() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            // 先写入 1 个已编译节点
            WikiDtos.IngestAssetResponse first = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "asset-0", "Asset 0", AssetType.MATERIAL.getCode(),
                            "a0.md", "# Asset 0\nBase content for testing.", "idem-0", "deterministic", true
                    )
            );

            // 记录 1 个节点时的 SQL 条数（discover 绕过缓存 + activate 1 个节点）
            SqlCountHolder.reset();
            progressiveWikiService.discoverTree(0L, 100, true);
            int discoverSqlFor1 = SqlCountHolder.getCount();

            SqlCountHolder.reset();
            progressiveWikiService.activateNodes(List.of(first.nodeId()));
            int activateSqlFor1 = SqlCountHolder.getCount();

            SqlCountHolder.reset();
            progressiveWikiService.progressiveQuery(new WikiDtos.ProgressiveQueryRequest(
                    "查询 Asset 0 规格", 1400, "deterministic", false, null, ""
            ));
            int querySqlFor1 = SqlCountHolder.getCount();

            // 再写入 49 个已编译节点，共 50 个内容节点并建立交叉关系边
            List<Long> all50Ids = new ArrayList<>();
            all50Ids.add(first.nodeId());
            for (int i = 1; i < 50; i++) {
                WikiDtos.IngestAssetResponse r = outboxCompileService.ingestAndOptionallyCompile(
                        new WikiDtos.IngestAssetRequest(
                                publicSpaceId,
                                "asset-" + i,
                                "Asset " + i,
                                AssetType.MATERIAL.getCode(),
                                "a" + i + ".md",
                                "# Asset " + i + "\nReferences [[asset-0]] with material specs.",
                                "idem-" + i,
                                "deterministic",
                                true
                        )
                );
                all50Ids.add(r.nodeId());
            }

            // 记录 50 个节点时的 SQL 条数
            SqlCountHolder.reset();
            WikiDtos.DiscoverTreeResponse discover50 = progressiveWikiService.discoverTree(0L, 100, true);
            int discoverSqlFor50 = SqlCountHolder.getCount();

            SqlCountHolder.reset();
            WikiDtos.ActivateNodesResponse activate50 = progressiveWikiService.activateNodes(all50Ids);
            int activateSqlFor50 = SqlCountHolder.getCount();

            SqlCountHolder.reset();
            progressiveWikiService.progressiveQuery(new WikiDtos.ProgressiveQueryRequest(
                    "查询 Asset 0 规格", 1400, "deterministic", false, null, ""
            ));
            int querySqlFor50 = SqlCountHolder.getCount();

            assertEquals(53, discover50.visibleNodeCount()); // 3 个空间 + 50 个资产
            assertEquals(50, activate50.activatedCount());

            // 红线断言：SQL 条数必须为常量（discover 2 条、activate 4 条、progressiveQuery 6 条），与节点数无关
            assertEquals(2, discoverSqlFor1, "Discover SQL count for 1 node should be exact 2");
            assertEquals(discoverSqlFor1, discoverSqlFor50, "N+1 detected in discoverTree: SQL count grew with N!");
            assertEquals(4, activateSqlFor1, "Activate SQL count for 1 node should be exact 4");
            assertEquals(activateSqlFor1, activateSqlFor50, "N+1 detected in activateNodes: SQL count grew with N!");
            assertEquals(6, querySqlFor1, "ProgressiveQuery SQL count for 1 node should be exact 6");
            assertEquals(querySqlFor1, querySqlFor50, "N+1 detected in progressiveQuery: SQL count grew with N!");

            // 同时验证 L0 缓存命中时执行 0 条 SQL
            progressiveWikiService.discoverTree(0L, 100, false); // 预热缓存
            SqlCountHolder.reset();
            WikiDtos.DiscoverTreeResponse cachedResp = progressiveWikiService.discoverTree(0L, 100, false);
            assertTrue(cachedResp.cacheHit());
            assertEquals(0, SqlCountHolder.getCount(), "L0 cache hit must execute 0 SQL queries");
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldDetectBrandColorContradictionAndMarkDownstreamMaterialStale() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            WikiDtos.IngestAssetResponse v1 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "brand-v1", "Brand Spec v1", AssetType.BRAND_SPEC.getCode(),
                            "v1.md", "Primary color #0044CC deep blue.", "idem-v1", "deterministic", true
                    )
            );
            assertEquals("ACTIVE_VERIFIED", v1.compileStatus());

            WikiDtos.IngestAssetResponse bottle = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "bottle-pack", "Spring Bottle Pack", AssetType.MATERIAL.getCode(),
                            "bottle.md", "Uses [[brand-v1]] color #0044CC.", "idem-bottle", "deterministic", true
                    )
            );
            assertEquals("ACTIVE_VERIFIED", bottle.compileStatus());

            // 摄入与新主色 #00C896 冲突的品牌规范 v2
            WikiDtos.IngestAssetResponse v2 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "brand-v2", "Brand Spec v2", AssetType.BRAND_SPEC.getCode(),
                            "v2.md", "Upgraded primary color to #00C896 emerald green.", "idem-v2", "deterministic", true
                    )
            );
            assertEquals("CONFLICT_DETECTED", v2.compileStatus());

            // 引用 brand-v1 的下游 bottle-pack 必须被传播为 STALE
            AssetNodeEntity refreshedBottle = assetNodeMapper.selectById(100L, bottle.nodeId());
            assertEquals(CompileStatus.STALE.getCode(), refreshedBottle.getCompileStatus());

            WikiDtos.LintReportResponse lint = wikiLintService.listOpenIssues();
            assertTrue(lint.contradictionCount() >= 1);
            assertTrue(lint.staleCount() >= 1);
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldEnforceIdempotencyOptimisticLockAndThreeLayerPermissions() throws Exception {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        long secretNodeId;
        try {
            WikiDtos.IngestAssetResponse first = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "secret-doc", "Secret Formula", AssetType.PRODUCT.getCode(),
                            "sec.md", "Confidential formula B4.", "idem-dup-key", "deterministic", true
                    )
            );
            secretNodeId = first.nodeId();
            assertFalse(first.deduplicatedByIdempotency());

            // 相同幂等键重复提交不得重复插入
            WikiDtos.IngestAssetResponse dup = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "secret-doc", "Secret Formula", AssetType.PRODUCT.getCode(),
                            "sec.md", "Confidential formula B4.", "idem-dup-key", "deterministic", true
                    )
            );
            assertTrue(dup.deduplicatedByIdempotency());
            assertEquals(first.nodeId(), dup.nodeId());

            // 用过期版本更新必须返回 0 行，体现乐观锁生效
            int staleRows = assetNodeMapper.updateCompiledWithVersion(
                    100L, secretNodeId, 2, "tamper", "", 10, 10, 10, "tester", 1);
            assertEquals(0, staleRows, "Stale optimistic lock version must be rejected");
        } finally {
            PrincipalContext.clear();
        }

        // 外包角色仅授权 /pub-kit/，在 L0 discover 中不应看到 secret-doc，L2 读取必须返回 403
        String discoverJson = mockMvc.perform(get("/api/v1/wiki/discover")
                        .header("X-Demo-Principal", "lovart-contractor"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertFalse(discoverJson.contains("secret-doc"), "Contractor must not see unauthorized core-secret subtree");

        mockMvc.perform(get("/api/v1/wiki/nodes/" + secretNodeId + "/execute")
                        .header("X-Demo-Principal", "lovart-contractor"))
                .andExpect(status().isForbidden());

        // 租户 200 不得看到租户 100 的任何节点
        String tenant200Json = mockMvc.perform(get("/api/v1/wiki/discover")
                        .header("X-Demo-Principal", "other-tenant"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode t200Root = objectMapper.readTree(tenant200Json);
        assertEquals(0, t200Root.path("data").path("visibleNodeCount").asInt());
    }

    @Test
    void shouldSupportMcpToolsAndCompoundingArtifactWritebackAndSsrfDefense() throws Exception {
        // 在可访问的 publicSpaceId 下写入一个 IP 角色资产
        mockMvc.perform(post("/api/v1/wiki/ingest")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new WikiDtos.IngestAssetRequest(
                                publicSpaceId, "star-cat", "星河漫游猫", AssetType.CHARACTER.getCode(),
                                "cat.md", "佩戴宇航头盔的星河猫 IP 设定。", "idem-cat", "deterministic", true
                        ))))
                .andExpect(status().isOk());

        // 通过 MCP JSON-RPC 调用 wiki_progressive_query 并设置 commitAsArtifact=true
        Map<String, Object> mcpCall = Map.of(
                "jsonrpc", "2.0",
                "id", 99,
                "method", "tools/call",
                "params", Map.of(
                        "name", "wiki_progressive_query",
                        "arguments", Map.of(
                                "question", "基于星河漫游猫生成联名贴纸设计方案",
                                "tokenBudget", 1200,
                                "commitAsArtifact", true,
                                "artifactParentId", publicSpaceId,
                                "idempotencyKey", "mcp-art-1"
                        )
                )
        );

        String mcpRespStr = mockMvc.perform(post("/mcp")
                        .header("X-Demo-Principal", "lovart-contractor")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(mcpCall)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode mcpRoot = objectMapper.readTree(mcpRespStr);
        assertFalse(mcpRoot.path("result").path("isError").asBoolean());
        String innerText = mcpRoot.path("result").path("content").path(0).path("text").asText();
        JsonNode queryData = objectMapper.readTree(innerText);
        assertNotNull(queryData.path("committedArtifactSlug").asText());
        assertTrue(queryData.path("committedArtifactSlug").asText().startsWith("artifact-"));

        // 验证 SSRF 防护会拦截云元数据地址与回环地址
        BizException ssrfEx = assertThrows(BizException.class, () ->
                deepSeekLlmProvider.updateRuntimeCredentials("https://169.254.169.254/v1", "sk-test", "deepseek-chat"));
        assertEquals(ErrorCode.BAD_REQUEST, ssrfEx.getErrorCode());
    }

    @Test
    void shouldCreateManualLinkOnceAndExposeItFromBothEnds() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            WikiDtos.IngestAssetResponse left = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "manual-left", "Manual Left", AssetType.MATERIAL.getCode(),
                            "manual-left.md", "# Manual Left\n左侧资产。", "idem-manual-left",
                            "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse right = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "manual-right", "Manual Right", AssetType.MATERIAL.getCode(),
                            "manual-right.md", "# Manual Right\n右侧资产。", "idem-manual-right",
                            "deterministic", true
                    )
            );

            WikiDtos.CreateLinkRequest request = new WikiDtos.CreateLinkRequest(
                    left.nodeId(), right.nodeId(), "REFERENCES", "人工补充引用");
            WikiDtos.CreateLinkResponse first = wikiLinkService.createLink(request);
            assertFalse(first.duplicated());
            assertEquals("REFERENCES", first.linkType());

            WikiDtos.CreateLinkResponse second = wikiLinkService.createLink(request);
            assertTrue(second.duplicated());
            assertEquals(first.id(), second.id());

            WikiDtos.ExecuteNodeResponse leftDetail = progressiveWikiService.executeReadNode(left.nodeId(), false);
            assertTrue(leftDetail.links().stream().anyMatch(l ->
                    l.id() == first.id() && l.sourceNodeId() == left.nodeId() && l.targetNodeId() == right.nodeId()));

            WikiDtos.ExecuteNodeResponse rightDetail = progressiveWikiService.executeReadNode(right.nodeId(), false);
            assertTrue(rightDetail.links().stream().anyMatch(l ->
                    l.id() == first.id() && l.sourceNodeId() == left.nodeId() && l.targetNodeId() == right.nodeId()));
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldRecompileWithExistingRawAndPreserveManualEdge() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            WikiDtos.IngestAssetResponse source = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "recompile-source", "Recompile Source", AssetType.MATERIAL.getCode(),
                            "recompile-source.md", "# Source\n需要重编的原文。", "idem-recompile-source",
                            "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse target = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "recompile-target", "Recompile Target", AssetType.MATERIAL.getCode(),
                            "recompile-target.md", "# Target\n被引用资产。", "idem-recompile-target",
                            "deterministic", true
                    )
            );

            WikiDtos.CreateLinkResponse manualLink = wikiLinkService.createLink(
                    new WikiDtos.CreateLinkRequest(source.nodeId(), target.nodeId(), "REFERENCES", "重编后仍需保留"));
            Integer rawCountBefore = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM asset_raw_source WHERE target_node_id = ?", Integer.class, source.nodeId());

            WikiDtos.RecompileNodeResponse recompiled = outboxCompileService.recompileNode(source.nodeId(), true);
            assertEquals("ACTIVE_VERIFIED", recompiled.compileStatus());
            assertEquals(rawCountBefore, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM asset_raw_source WHERE target_node_id = ?", Integer.class, source.nodeId()));

            WikiDtos.ExecuteNodeResponse detail = progressiveWikiService.executeReadNode(source.nodeId(), false);
            assertTrue(detail.links().stream().anyMatch(l -> l.id() == manualLink.id()),
                    "手动关系边必须跨重编保留");

            BizException spaceError = assertThrows(BizException.class, () ->
                    outboxCompileService.recompileNode(rootSpaceId, true));
            assertEquals(ErrorCode.BAD_REQUEST, spaceError.getErrorCode());
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldReturnInsertionAndConnectionTraceWithManualAndCompilerEdges() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            WikiDtos.IngestAssetResponse spec = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "base-spec", "Base Spec", AssetType.BRAND_SPEC.getCode(),
                            "base.md", "# Base Spec\n主色 #0044CC", "idem-base-spec", "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse role = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "cat-ip", "Cat IP", AssetType.CHARACTER.getCode(),
                            "cat.md", "# Cat IP\n角色资产", "idem-cat-ip", "deterministic", true
                    )
            );

            // 插入新节点时既包含正文 [[base-spec]] 编译引用，又显式传入 initialLinks -> cat-ip
            WikiDtos.IngestAssetResponse poster = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId,
                            "summer-poster",
                            "Summer Poster",
                            AssetType.MATERIAL.getCode(),
                            "poster.md",
                            "# Summer Poster\n遵循 [[base-spec]] 规范制作。",
                            "idem-summer-poster",
                            "deterministic",
                            true,
                            List.of(new WikiDtos.InitialLinkDraft(role.nodeId(), "DERIVED_FROM", "插入时显式关联IP角色"))
                    )
            );

            assertNotNull(poster.insertionTrace());
            assertEquals("CREATED_NEW_NODE", poster.insertionTrace().operationMode());
            assertEquals(publicSpaceId, poster.insertionTrace().parentId());
            assertEquals(2, poster.insertionTrace().connectedEdges().size());
            assertTrue(poster.insertionTrace().connectedEdges().stream().anyMatch(e ->
                    e.peerNodeId() == spec.nodeId() && "COMPILER_PARSED".equals(e.origin()) && "REFERENCES".equals(e.linkType())));
            assertTrue(poster.insertionTrace().connectedEdges().stream().anyMatch(e ->
                    e.peerNodeId() == role.nodeId() && "USER_DECLARED".equals(e.origin()) && "DERIVED_FROM".equals(e.linkType())));
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldResolveConflictViaSupersedeAndHealDownstreamWithoutRegressingOnRecompile() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            WikiDtos.IngestAssetResponse v1 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "spec-v1", "Spec v1", AssetType.BRAND_SPEC.getCode(),
                            "v1.md", "主色 #0044CC 深海蓝。", "idem-c-v1", "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse pack = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "pack-mat", "Pack Material", AssetType.MATERIAL.getCode(),
                            "pack.md", "包装采用 [[spec-v1]] 标准。", "idem-c-pack", "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse v2 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "spec-v2", "Spec v2", AssetType.BRAND_SPEC.getCode(),
                            "v2.md", "升级主色 #00C896 极光绿。", "idem-c-v2", "deterministic", true
                    )
            );

            assertEquals("CONFLICT_DETECTED", v2.compileStatus());
            assertNotNull(v2.insertionTrace());
            assertEquals(1, v2.insertionTrace().cascadedNodes().size());
            assertEquals(pack.nodeId(), v2.insertionTrace().cascadedNodes().getFirst().nodeId());

            WikiDtos.ConflictContextResponse ctx = assetConflictService.getConflictContext(v2.nodeId());
            assertEquals(1, ctx.conflictingPeers().size());
            assertEquals(v1.nodeId(), ctx.conflictingPeers().getFirst().nodeId());
            assertTrue(ctx.impactedDownstreamNodes().stream().anyMatch(d -> d.nodeId() == pack.nodeId()));

            // 执行策略 1：采纳 v2 替代 v1，并同步迁移和恢复下游陈旧节点
            WikiDtos.ResolveConflictResponse resolved = assetConflictService.resolveConflict(
                    v2.nodeId(),
                    new WikiDtos.ResolveConflictRequest(
                            "SUPERSEDE_PEER",
                            v1.nodeId(),
                            ctx.currentNode().version(),
                            true,
                            "正式启用夏季极光绿规范",
                            null
                    )
            );
            assertEquals("ACTIVE_VERIFIED", resolved.primaryNodeNewStatus());
            assertEquals(1, resolved.healedDownstreamNodes().size());

            // 验证下游 pack-mat 已恢复为 ACTIVE_VERIFIED 且引用已迁移至 spec-v2
            WikiDtos.ExecuteNodeResponse packDetail = progressiveWikiService.executeReadNode(pack.nodeId(), false);
            assertEquals("ACTIVE_VERIFIED", packDetail.compileStatus());
            assertTrue(packDetail.links().stream().anyMatch(l ->
                    l.targetNodeId() == v2.nodeId() && "REFERENCES".equals(l.linkType())));

            // 验证未消解冲突与陈旧工单均已清零
            WikiDtos.LintReportResponse lintAfter = wikiLintService.listOpenIssues();
            assertEquals(0, lintAfter.contradictionCount());
            assertEquals(0, lintAfter.staleCount());

            // 关键不变式验证：解冲突建立 SUPERSEDES 之后再次重编译 v2，不应因旧版 v1 再次触发假冲突
            WikiDtos.RecompileNodeResponse recompiledV2 = outboxCompileService.recompileNode(v2.nodeId(), true);
            assertEquals("ACTIVE_VERIFIED", recompiledV2.compileStatus());
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldResolveConflictByArchivingRejectedDraftWithoutLeavingBrokenLinks() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "keep-v1", "Keep v1", AssetType.BRAND_SPEC.getCode(),
                            "kv1.md", "标准色 #0044CC。", "idem-kv1", "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse downstream = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "kv1-poster", "Poster", AssetType.MATERIAL.getCode(),
                            "kp.md", "依赖 [[keep-v1]]。", "idem-kp", "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse wrongDraft = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "wrong-v2", "Wrong Draft v2", AssetType.BRAND_SPEC.getCode(),
                            "wv2.md", "误传色值 #FF0055。", "idem-wv2", "deterministic", true
                    )
            );
            assertEquals("CONFLICT_DETECTED", wrongDraft.compileStatus());

            WikiDtos.ResolveConflictResponse archived = assetConflictService.resolveConflict(
                    wrongDraft.nodeId(),
                    new WikiDtos.ResolveConflictRequest(
                            "KEEP_PEER_ARCHIVE_CURRENT", null, null, true, "误传草稿驳回归档", null
                    )
            );
            assertEquals("ARCHIVED", archived.primaryNodeNewStatus());

            // 验证下游已恢复为 ACTIVE_VERIFIED，且全量 Lint 巡检无任何残留断链
            assertEquals(CompileStatus.ACTIVE_VERIFIED.getCode(),
                    assetNodeMapper.selectById(100L, downstream.nodeId()).getCompileStatus());
            WikiDtos.LintReportResponse fullLint = wikiLintService.runFullLintScan();
            assertEquals(0, fullLint.brokenLinkCount());
            assertEquals(0, fullLint.contradictionCount());
        } finally {
            PrincipalContext.clear();
        }
    }

    @Test
    void shouldBlockAgentOnConflictThenEnforce100PercentCrossChannelConsistencyWithDriftAutoRepair() {
        PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));
        try {
            WikiDtos.IngestAssetResponse v1 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "cons-v1", "星河规范 v1", AssetType.BRAND_SPEC.getCode(),
                            "cv1.md", "标准色 #0044CC，标题使用思源黑体 Bold，留白比例 28%。", "idem-cons-v1", "deterministic", true
                    )
            );
            outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "cons-cat", "星河漫游猫", AssetType.CHARACTER.getCode(),
                            "ccat.md", "佩戴透明宇航头盔的星河漫游猫，禁止机甲武器与凶狠表情。", "idem-cons-cat", "deterministic", true
                    )
            );
            WikiDtos.IngestAssetResponse v2 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "cons-v2", "星河规范 v2", AssetType.BRAND_SPEC.getCode(),
                            "cv2.md", "升级主色 #00C896，标题使用思源黑体 Bold，留白比例 28%。", "idem-cons-v2", "deterministic", true
                    )
            );

            // 1. 存在未解冲突时，Agent 一致性前置门禁必须阻断盲目生成
            AgentConsistencyDtos.ConsistencyDemoResponse blocked = agentConsistencyDemoService.runConsistencyDemo(
                    new AgentConsistencyDtos.ConsistencyDemoRequest(
                            "夏季气泡水宣发",
                            List.of("电商首图", "瓶标贴纸", "线下灯箱"),
                            true,
                            true,
                            true,
                            false,
                            "deterministic"
                    )
            );
            assertEquals("BLOCKED_BY_ASSET_CONFLICT", blocked.gateStatus());
            assertEquals(v2.nodeId(), blocked.blockingConflictNodeId());

            // 2. 执行解冲突（采纳 v2 #00C896 替代 v1 #0044CC）
            assetConflictService.resolveConflict(
                    v2.nodeId(),
                    new WikiDtos.ResolveConflictRequest(
                            "SUPERSEDE_PEER", v1.nodeId(), null, true, "启用 v2 极光绿", null
                    )
            );

            // 3. 再次运行多触点 Agent 生成（开启第 2 触点漂移注入 + 自动纠偏 + 产物回写）
            AgentConsistencyDtos.ConsistencyDemoResponse passed = agentConsistencyDemoService.runConsistencyDemo(
                    new AgentConsistencyDtos.ConsistencyDemoRequest(
                            "夏季气泡水宣发",
                            List.of("电商首图", "瓶标贴纸", "线下灯箱"),
                            true,
                            true,
                            true,
                            true,
                            "deterministic"
                    )
            );

            assertEquals("PASSED_ALL_CONSISTENT", passed.gateStatus());
            assertEquals("#00C896", passed.contract().requiredPrimaryColorHex());
            assertTrue(passed.contract().forbiddenColors().contains("#0044CC"),
                    "已被 SUPERSEDES 替代的旧版色值 #0044CC 必须进入禁用表防止回潮");
            assertEquals(100, passed.constrainedConsistencyScorePct());
            assertTrue(passed.constrainedConsistencyScorePct() > passed.unconstrainedConsistencyScorePct());

            // 验证第 2 个触点首轮漂移被拦截（Attempt #1 FAIL），并在第 2 轮自动纠偏通过（Attempt #2 PASS）
            AgentConsistencyDtos.ChannelDeliverableResult ch2 = passed.deliverables().get(1);
            assertTrue(ch2.finalConsistent());
            assertTrue(ch2.autoRepairedByGuardrail());
            assertEquals(2, ch2.attemptCount());
            assertFalse(ch2.attempts().get(0).passedAllAssertions());
            assertTrue(ch2.attempts().get(1).passedAllAssertions());

            // 验证 3 个触点最终主色全部锁定为 #00C896 且均已写回资产树
            for (AgentConsistencyDtos.ChannelDeliverableResult d : passed.deliverables()) {
                assertEquals("#00C896", d.attempts().getLast().appliedColorHex());
                assertNotNull(d.committedArtifactNodeId());
            }
        } finally {
            PrincipalContext.clear();
        }
    }

    private AssetNodeEntity insertSpace(long tenantId, long parentId, String parentPath, int depth, String slug, String title) {
        AssetNodeEntity space = new AssetNodeEntity();
        space.setTenantId(tenantId);
        space.setParentId(parentId);
        space.setMaterializedPath(parentPath);
        space.setDepth(depth);
        space.setAssetType(AssetType.SPACE.getCode());
        space.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
        space.setSlug(slug);
        space.setTitle(title);
        space.setL0Summary(title);
        space.setPrimaryColorHex("");
        space.setLatestRawId(0L);
        space.setTokenEstimateL0(10);
        space.setTokenEstimateL1(10);
        space.setTokenEstimateL2(10);
        space.setCreatedBy("test");
        space.setUpdatedBy("test");
        assetNodeMapper.insertNode(space);
        String fullPath = parentPath + space.getId() + "/";
        space.setMaterializedPath(fullPath);
        assetNodeMapper.updateMaterializedPath(tenantId, space.getId(), fullPath);
        return space;
    }

    private void grantRole(long tenantId, String role, long nodeId, String prefix, int mask) {
        AssetAclEntity acl = new AssetAclEntity();
        acl.setTenantId(tenantId);
        acl.setSubjectType(2);
        acl.setSubjectId(role);
        acl.setGrantNodeId(nodeId);
        acl.setGrantPathPrefix(prefix);
        acl.setPermMask(mask);
        acl.setCreatedBy("test");
        assetAclMapper.insertGrant(acl);
    }
}
