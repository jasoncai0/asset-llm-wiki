package site.jasoncai.assetwiki;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.SqlCountHolder;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.service.AssetIdentifyService;
import site.jasoncai.assetwiki.service.AssetSearchService;
import site.jasoncai.assetwiki.service.BrandAnchorService;
import site.jasoncai.assetwiki.service.L0CatalogCache;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 品牌鉴定式召回集成测试（真实 MySQL）：
 * 别名 LOCKED / AMBIGUOUS / UNRESOLVED 三分支、品牌范围检索、tokenBudget 截断、
 * 租户与权限隔离，以及 1 个品牌与 20 个品牌执行相同 SQL 条数。
 */
@SpringBootTest
@ActiveProfiles("test")
class BrandRecallIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AssetNodeMapper assetNodeMapper;
    @Autowired
    private AssetAclMapper assetAclMapper;
    @Autowired
    private BrandAnchorService brandAnchorService;
    @Autowired
    private AssetIdentifyService assetIdentifyService;
    @Autowired
    private AssetSearchService assetSearchService;
    @Autowired
    private L0CatalogCache l0CatalogCache;

    private PrincipalContext.AuthPrincipal owner;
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

        owner = PrincipalContext.resolvePreset("lovart-owner");
        PrincipalContext.set(owner);
        AssetNodeEntity root = insertNode(100L, 0L, "/", 0, "root", "Root", AssetType.SPACE.getCode());
        rootId = root.getId();
        grantRole(100L, "ROLE_BRAND_OWNER", 0L, "/", PermBit.FULL_CONTROL);
    }

    @AfterEach
    void tearDown() {
        PrincipalContext.clear();
    }

    @Test
    void shouldLockBrandByAliasAndSearchOnlyInsideBrandScope() {
        AssetNodeEntity brandA = insertNode(100L, rootId, path(rootId), 1, "brand-xinghe", "星河饮品", AssetType.SPACE.getCode());
        AssetNodeEntity brandB = insertNode(100L, rootId, path(rootId), 1, "brand-other", "其他品牌", AssetType.SPACE.getCode());
        AssetNodeEntity product = insertNode(100L, brandA.getId(), brandA.getMaterializedPath(), 2,
                "xinghe-bottle", "星河气泡水夏季瓶标", AssetType.MATERIAL.getCode());

        BrandDtos.BrandView view = brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                brandA.getId(), "星河饮品", null, List.of("星河", "星河气泡水"),
                "[品牌] 星河饮品\n[调性] 清爽、年轻", null, null));
        brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                brandB.getId(), "其他品牌", null, List.of("其他"), "[品牌] 其他品牌", null, null));

        assertTrue(view.card().contains("星河饮品"));

        BrandDtos.IdentifyResponse locked = assetIdentifyService.identify(owner, new BrandDtos.IdentifyRequest(
                "帮我找星河气泡水那款夏季瓶标", null, null, null));
        assertEquals("LOCKED", locked.resolution());
        assertEquals("asset://brand/" + brandA.getId(), locked.scope());
        assertEquals(brandA.getId(), locked.resolvedNodeId());
        assertTrue(locked.card().contains("星河饮品"));
        assertTrue(locked.candidates().isEmpty(), "LOCKED 不附带候选列表");

        BrandDtos.SearchResponse scoped = assetSearchService.search(owner, new BrandDtos.SearchAssetsRequest(
                "瓶标", "asset://brand/" + brandA.getId(), 800, 5, true));
        assertEquals(1, scoped.items().size());
        assertEquals(product.getId(), scoped.items().get(0).nodeId());
        assertEquals(brandA.getId(), scoped.items().get(0).brandNodeId());
        assertTrue(scoped.usedTokens() <= 800);

        BrandDtos.SearchResponse otherScope = assetSearchService.search(owner, new BrandDtos.SearchAssetsRequest(
                "瓶标", "asset://brand/" + brandB.getId(), 800, 5, true));
        assertTrue(otherScope.items().isEmpty(), "品牌范围之外的同名资产不可见");
    }

    @Test
    void shouldReturnAmbiguousCandidatesWhenAliasIsSharedAndUnresolvedWhenNoAliasMatches() {
        AssetNodeEntity brandA = insertNode(100L, rootId, path(rootId), 1, "brand-a", "星云科技", AssetType.SPACE.getCode());
        AssetNodeEntity brandB = insertNode(100L, rootId, path(rootId), 1, "brand-b", "星云影业", AssetType.SPACE.getCode());
        brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                brandA.getId(), "星云科技", null, List.of("星云"), "[品牌] 星云科技", null, null));
        brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                brandB.getId(), "星云影业", null, List.of("星云"), "[品牌] 星云影业", null, null));

        BrandDtos.IdentifyResponse ambiguous = assetIdentifyService.identify(owner, new BrandDtos.IdentifyRequest(
                "星云", null, null, 3));
        assertEquals("AMBIGUOUS", ambiguous.resolution());
        assertEquals("", ambiguous.scope());
        assertEquals(2, ambiguous.candidates().size());
        assertTrue(ambiguous.candidates().stream().anyMatch(c -> "星云科技".equals(c.canonicalName())));
        assertTrue(ambiguous.candidates().stream().anyMatch(c -> "星云影业".equals(c.canonicalName())));
        assertTrue(ambiguous.candidates().stream().allMatch(BrandDtos.CandidateBrand::aliasHit));

        BrandDtos.IdentifyResponse unresolved = assetIdentifyService.identify(owner, new BrandDtos.IdentifyRequest(
                "完全不存在的品牌xyz", null, null, 3));
        assertEquals("UNRESOLVED", unresolved.resolution());
        assertTrue(unresolved.next().contains("asset://tenant"));
    }

    @Test
    void shouldIsolateOtherTenantAndRespectTokenBudget() {
        AssetNodeEntity brand = insertNode(100L, rootId, path(rootId), 1, "brand-private", "私域品牌", AssetType.SPACE.getCode());
        insertNode(100L, brand.getId(), brand.getMaterializedPath(), 2,
                "private-product", "私域品牌产品档案", AssetType.PRODUCT.getCode());
        brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                brand.getId(), "私域品牌", null, List.of("私域"), "[品牌] 私域品牌", null, null));

        PrincipalContext.AuthPrincipal otherTenant = PrincipalContext.resolvePreset("other-tenant");
        BrandDtos.IdentifyResponse isolated = assetIdentifyService.identify(otherTenant,
                new BrandDtos.IdentifyRequest("私域", null, null, null));
        assertEquals("UNRESOLVED", isolated.resolution());

        BrandDtos.SearchResponse tinyBudget = assetSearchService.search(owner, new BrandDtos.SearchAssetsRequest(
                "私域品牌产品档案", "asset://tenant", 50, 5, true));
        assertTrue(tinyBudget.usedTokens() <= 50, "tokenBudget 是硬上限");
        if (!tinyBudget.items().isEmpty()) {
            assertTrue(tinyBudget.items().get(0).tokenEstimate() <= 50);
        }

        BrandDtos.SearchResponse limited = assetSearchService.search(owner, new BrandDtos.SearchAssetsRequest(
                "品牌", "asset://tenant", 800, 1, true));
        assertTrue(limited.items().size() <= 1);
    }

    @Test
    void shouldKeepIdentifySqlCountConstantBetweenOneAndTwentyBrands() {
        AssetNodeEntity first = insertNode(100L, rootId, path(rootId), 1, "brand-0", "品牌0", AssetType.SPACE.getCode());
        brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                first.getId(), "品牌0", null, List.of("别名0"), "[品牌] 品牌0", null, null));

        SqlCountHolder.reset();
        assetIdentifyService.identify(owner, new BrandDtos.IdentifyRequest("别名0", null, null, null));
        int oneBrandSql = SqlCountHolder.getCount();

        List<Long> extraIds = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            AssetNodeEntity extra = insertNode(100L, rootId, path(rootId), 1, "brand-" + i, "品牌" + i, AssetType.SPACE.getCode());
            extraIds.add(extra.getId());
            brandAnchorService.register(owner, new BrandDtos.RegisterBrandRequest(
                    extra.getId(), "品牌" + i, null, List.of("别名" + i), "[品牌] 品牌" + i, null, null));
        }
        assertTrue(extraIds.size() == 20);

        SqlCountHolder.reset();
        assetIdentifyService.identify(owner, new BrandDtos.IdentifyRequest("别名0", null, null, null));
        int twentyBrandSql = SqlCountHolder.getCount();

        assertEquals(oneBrandSql, twentyBrandSql, "identify 查询条数不得随品牌数量增长");
        assertFalse(twentyBrandSql > 20, "identify 应保持 O(1) SQL 条数");
    }

    private AssetNodeEntity insertNode(long tenantId, long parentId, String parentPath, int depth,
                                       String slug, String title, int assetType) {
        AssetNodeEntity node = new AssetNodeEntity();
        node.setTenantId(tenantId);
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
        assetNodeMapper.updateMaterializedPath(tenantId, node.getId(), fullPath);
        return node;
    }

    private String path(long nodeId) {
        return "/" + nodeId + "/";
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
