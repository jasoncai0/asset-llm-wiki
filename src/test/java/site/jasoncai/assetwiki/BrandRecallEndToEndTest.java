package site.jasoncai.assetwiki;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.service.L0CatalogCache;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 品牌鉴定式召回端到端测试：通过 HTTP 注册品牌、鉴定、按 scope 搜索，并通过 MCP 调用同一链路。
 * 数据库使用真实 MySQL；节点与 ACL 用 Mapper 准备测试前置数据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BrandRecallEndToEndTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AssetNodeMapper assetNodeMapper;
    @Autowired
    private AssetAclMapper assetAclMapper;
    @Autowired
    private L0CatalogCache l0CatalogCache;

    private long rootId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE asset_resolution_candidate");
        jdbcTemplate.execute("TRUNCATE TABLE asset_resolution_log");
        jdbcTemplate.execute("TRUNCATE TABLE asset_embedding");
        jdbcTemplate.execute("TRUNCATE TABLE asset_alias");
        jdbcTemplate.execute("TRUNCATE TABLE asset_brand_profile");
        jdbcTemplate.execute("TRUNCATE TABLE asset_brand");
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

        AssetNodeEntity root = insertNode(0L, "/", 0, "root", "Root", AssetType.SPACE.getCode());
        rootId = root.getId();
        grantRole(0L, "/", PermBit.FULL_CONTROL);
    }

    @AfterEach
    void tearDown() {
        PrincipalContext.clear();
    }

    @Test
    void shouldRegisterIdentifyAndSearchViaRest() throws Exception {
        AssetNodeEntity brand = insertNode(rootId, "/" + rootId + "/", 1,
                "brand-rest", "星河饮品", AssetType.SPACE.getCode());
        AssetNodeEntity product = insertNode(brand.getId(), brand.getMaterializedPath(), 2,
                "xinghe-bottle", "星河气泡水夏季瓶标", AssetType.MATERIAL.getCode());

        registerBrand(brand.getId(), "星河饮品", List.of("星河", "星河气泡水"));
        String scope = "asset://brand/" + brand.getId();

        mockMvc.perform(post("/api/v1/wiki/brands/identify")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BrandDtos.IdentifyRequest(
                                "帮我找星河气泡水那款瓶标", null, null, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.resolution").value("LOCKED"))
                .andExpect(jsonPath("$.data.scope").value(scope))
                .andExpect(jsonPath("$.data.resolvedNodeId").value(brand.getId()));

        mockMvc.perform(post("/api/v1/wiki/assets/search")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BrandDtos.SearchAssetsRequest(
                                "瓶标", scope, 800, 5, true))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].nodeId").value(product.getId()))
                .andExpect(jsonPath("$.data.items[0].brandNodeId").value(brand.getId()));
    }

    @Test
    void shouldIgnoreAliasBelowWeightFloorViaRest() throws Exception {
        AssetNodeEntity brand = insertNode(rootId, "/" + rootId + "/", 1,
                "brand-low", "低权品牌", AssetType.SPACE.getCode());
        registerBrand(brand.getId(), "低权品牌", List.of());

        mockMvc.perform(post("/api/v1/wiki/brands/" + brand.getId() + "/aliases")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BrandDtos.AddAliasRequest(
                                "小星", "LLM", 0.6))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(post("/api/v1/wiki/brands/identify")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BrandDtos.IdentifyRequest(
                                "小星", null, null, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.resolution").value("UNRESOLVED"));
    }

    @Test
    void shouldIdentifyAndSearchViaMcpJsonRpc() throws Exception {
        AssetNodeEntity brand = insertNode(rootId, "/" + rootId + "/", 1,
                "brand-mcp", "星河饮品", AssetType.SPACE.getCode());
        AssetNodeEntity product = insertNode(brand.getId(), brand.getMaterializedPath(), 2,
                "xinghe-mcp-bottle", "星河气泡水夏季瓶标", AssetType.MATERIAL.getCode());
        registerBrand(brand.getId(), "星河饮品", List.of("星河"));
        String scope = "asset://brand/" + brand.getId();

        JsonNode tools = callMcp(Map.of(
                "jsonrpc", "2.0", "id", 1, "method", "tools/list")).path("result").path("tools");
        List<String> toolNames = tools.findValuesAsText("name");
        assertTrue(toolNames.contains("wiki_identify_asset"));
        assertTrue(toolNames.contains("wiki_search_assets"));

        JsonNode identifyResult = callMcp(Map.of(
                "jsonrpc", "2.0", "id", 2, "method", "tools/call",
                "params", Map.of(
                        "name", "wiki_identify_asset",
                        "arguments", Map.of("query", "星河", "topK", 3))))
                .path("result");
        assertFalse(identifyResult.path("isError").asBoolean());
        JsonNode identified = objectMapper.readTree(
                identifyResult.path("content").get(0).path("text").asText());
        assertEquals("LOCKED", identified.path("resolution").asText());
        assertEquals(scope, identified.path("scope").asText());

        JsonNode searchResult = callMcp(Map.of(
                "jsonrpc", "2.0", "id", 3, "method", "tools/call",
                "params", Map.of(
                        "name", "wiki_search_assets",
                        "arguments", Map.of(
                                "query", "瓶标",
                                "scope", scope,
                                "tokenBudget", 800,
                                "limit", 5,
                                "includeL1", true))))
                .path("result");
        assertFalse(searchResult.path("isError").asBoolean());
        JsonNode searched = objectMapper.readTree(
                searchResult.path("content").get(0).path("text").asText());
        assertEquals(1, searched.path("items").size());
        assertEquals(product.getId(), searched.path("items").get(0).path("nodeId").asLong());
    }

    private void registerBrand(long brandNodeId, String canonicalName, List<String> aliases) throws Exception {
        mockMvc.perform(post("/api/v1/wiki/brands")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new BrandDtos.RegisterBrandRequest(
                                brandNodeId, canonicalName, null, aliases,
                                "[品牌] " + canonicalName, null, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.nodeId").value(brandNodeId));
    }

    private JsonNode callMcp(Map<String, Object> body) throws Exception {
        MvcResult result = mockMvc.perform(post("/mcp")
                        .header("X-Demo-Principal", "lovart-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private AssetNodeEntity insertNode(long parentId, String parentPath, int depth,
                                       String slug, String title, int assetType) {
        AssetNodeEntity node = new AssetNodeEntity();
        node.setTenantId(100L);
        node.setParentId(parentId);
        node.setMaterializedPath(parentPath);
        node.setDepth(depth);
        node.setAssetType(assetType);
        node.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
        node.setSlug(slug);
        node.setTitle(title);
        node.setL0Summary(title);
        node.setPrimaryColorHex("");
        node.setLatestRawId(0L);
        node.setTokenEstimateL0(10);
        node.setTokenEstimateL1(10);
        node.setTokenEstimateL2(10);
        node.setCreatedBy("test");
        node.setUpdatedBy("test");
        assetNodeMapper.insertNode(node);
        String fullPath = parentPath + node.getId() + "/";
        node.setMaterializedPath(fullPath);
        assetNodeMapper.updateMaterializedPath(100L, node.getId(), fullPath);
        return node;
    }

    private void grantRole(long nodeId, String prefix, int mask) {
        AssetAclEntity acl = new AssetAclEntity();
        acl.setTenantId(100L);
        acl.setSubjectType(2);
        acl.setSubjectId("ROLE_BRAND_OWNER");
        acl.setGrantNodeId(nodeId);
        acl.setGrantPathPrefix(prefix);
        acl.setPermMask(mask);
        acl.setCreatedBy("test");
        assetAclMapper.insertGrant(acl);
    }
}
