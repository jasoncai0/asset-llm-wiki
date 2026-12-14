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
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.DeepSeekLlmProvider;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.service.L0CatalogCache;
import site.jasoncai.assetwiki.service.OutboxCompileService;
import site.jasoncai.assetwiki.service.ProgressiveWikiService;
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
 * Real MySQL Integration Tests verifying backend-standards.md redlines:
 * 1. O(1) Constant SQL Count: 1 asset node vs 50 asset nodes execute identical SQL query counts (Zero N+1).
 * 2. Compile-time Contradiction & Downstream STALE propagation via Outbox (LLM outside Tx).
 * 3. Server-side 3-Layer Permission Tree isolation & Tenant isolation.
 * 4. Write Idempotency & Optimistic Locking conflict protection.
 * 5. MCP JSON-RPC protocol & Compounding Artifact Writeback.
 * 6. DeepSeek SSRF host validation.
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
            // Seed 1 compiled node
            WikiDtos.IngestAssetResponse first = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            publicSpaceId, "asset-0", "Asset 0", AssetType.MATERIAL.getCode(),
                            "a0.md", "# Asset 0\nBase content for testing.", "idem-0", "deterministic", true
                    )
            );

            // Measure SQL count for 1 node (discover bypassCache + activate 1 node)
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

            // Now seed 49 more compiled nodes (total 50 content nodes + cross-links)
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

            // Measure SQL count for 50 nodes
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

            assertEquals(53, discover50.visibleNodeCount()); // 3 spaces + 50 assets
            assertEquals(50, activate50.activatedCount());

            // REDLINE ASSERTION: SQL count MUST be O(1) constant (2 for discover, 4 for activate, 6 for progressiveQuery)
            assertEquals(2, discoverSqlFor1, "Discover SQL count for 1 node should be exact 2");
            assertEquals(discoverSqlFor1, discoverSqlFor50, "N+1 detected in discoverTree: SQL count grew with N!");
            assertEquals(4, activateSqlFor1, "Activate SQL count for 1 node should be exact 4");
            assertEquals(activateSqlFor1, activateSqlFor50, "N+1 detected in activateNodes: SQL count grew with N!");
            assertEquals(6, querySqlFor1, "ProgressiveQuery SQL count for 1 node should be exact 6");
            assertEquals(querySqlFor1, querySqlFor50, "N+1 detected in progressiveQuery: SQL count grew with N!");

            // Also verify L0 Cache Hit executes 0 SQL statements
            progressiveWikiService.discoverTree(0L, 100, false); // populate cache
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

            // Ingest conflicting Brand Spec v2 (#00C896)
            WikiDtos.IngestAssetResponse v2 = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "brand-v2", "Brand Spec v2", AssetType.BRAND_SPEC.getCode(),
                            "v2.md", "Upgraded primary color to #00C896 emerald green.", "idem-v2", "deterministic", true
                    )
            );
            assertEquals("CONFLICT_DETECTED", v2.compileStatus());

            // Downstream bottle-pack referencing brand-v1 must be rippled to STALE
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

            // Duplicate idempotency key must not duplicate insert
            WikiDtos.IngestAssetResponse dup = outboxCompileService.ingestAndOptionallyCompile(
                    new WikiDtos.IngestAssetRequest(
                            coreSecretSpaceId, "secret-doc", "Secret Formula", AssetType.PRODUCT.getCode(),
                            "sec.md", "Confidential formula B4.", "idem-dup-key", "deterministic", true
                    )
            );
            assertTrue(dup.deduplicatedByIdempotency());
            assertEquals(first.nodeId(), dup.nodeId());

            // Optimistic lock stale version update must return 0 rows
            int staleRows = assetNodeMapper.updateCompiledWithVersion(
                    100L, secretNodeId, 2, "tamper", "", 10, 10, 10, "tester", 1);
            assertEquals(0, staleRows, "Stale optimistic lock version must be rejected");
        } finally {
            PrincipalContext.clear();
        }

        // Contractor role (only authorized on /pub-kit/) must NOT see secret-doc in L0 discover and must get 403 on L2 read
        String discoverJson = mockMvc.perform(get("/api/v1/wiki/discover")
                        .header("X-Demo-Principal", "lovart-contractor"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertFalse(discoverJson.contains("secret-doc"), "Contractor must not see unauthorized core-secret subtree");

        mockMvc.perform(get("/api/v1/wiki/nodes/" + secretNodeId + "/execute")
                        .header("X-Demo-Principal", "lovart-contractor"))
                .andExpect(status().isForbidden());

        // Tenant 200 must see 0 nodes from Tenant 100
        String tenant200Json = mockMvc.perform(get("/api/v1/wiki/discover")
                        .header("X-Demo-Principal", "other-tenant"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode t200Root = objectMapper.readTree(tenant200Json);
        assertEquals(0, t200Root.path("data").path("visibleNodeCount").asInt());
    }

    @Test
    void shouldSupportMcpToolsAndCompoundingArtifactWritebackAndSsrfDefense() throws Exception {
        // Seed an accessible IP character in publicSpaceId
        mockMvc.perform(post("/api/v1/wiki/ingest")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new WikiDtos.IngestAssetRequest(
                                publicSpaceId, "star-cat", "星河漫游猫", AssetType.CHARACTER.getCode(),
                                "cat.md", "佩戴宇航头盔的星河猫 IP 设定。", "idem-cat", "deterministic", true
                        ))))
                .andExpect(status().isOk());

        // Call MCP JSON-RPC wiki_progressive_query with commitAsArtifact=true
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

        // Verify SSRF protection blocks internal metadata & loopback endpoints
        BizException ssrfEx = assertThrows(BizException.class, () ->
                deepSeekLlmProvider.updateRuntimeCredentials("https://169.254.169.254/v1", "sk-test", "deepseek-chat"));
        assertEquals(ErrorCode.BAD_REQUEST, ssrfEx.getErrorCode());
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
