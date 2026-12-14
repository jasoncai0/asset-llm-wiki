package site.jasoncai.assetwiki.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.CompileStatus;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetAclMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;

import java.util.List;

/**
 * Seeds the Lovart AI Design Agent workspace story on startup if Tenant 100 is empty.
 * Demonstrates:
 * - Multi-role Permission Tree (Owner full tree vs External Contractor restricted to /public-kit/)
 * - Pre-compiled Brand Spec v1 (#0044CC), Character IP, Product Doc, Packaging Material, and Confidentiality Spec
 * - Ready for interactive 1-click v2 Brand Spec Contradiction Ingest (#00C896) and Compounding Artifact Writeback!
 */
@Component
public class DemoSeedRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoSeedRunner.class);

    private final boolean seedEnabled;
    private final AssetNodeMapper assetNodeMapper;
    private final AssetAclMapper assetAclMapper;
    private final OutboxCompileService outboxCompileService;

    public DemoSeedRunner(@Value("${asset-wiki.seed-demo-data:true}") boolean seedEnabled,
                          AssetNodeMapper assetNodeMapper,
                          AssetAclMapper assetAclMapper,
                          OutboxCompileService outboxCompileService) {
        this.seedEnabled = seedEnabled;
        this.assetNodeMapper = assetNodeMapper;
        this.assetAclMapper = assetAclMapper;
        this.outboxCompileService = outboxCompileService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!seedEnabled) {
            return;
        }
        List<AssetNodeEntity> existing = assetNodeMapper.selectTenantCatalogKeyset(100L, 0L, 5);
        if (!existing.isEmpty()) {
            log.info("Tenant 100 demo assets already seeded (found {}+ nodes), skipping seed.", existing.size());
            return;
        }

        log.info("Seeding Lovart AI Design Agent demo workspace for Tenant 100...");
        // Create Root Space & Subspaces
        AssetNodeEntity rootSpace = createSpace(100L, 0L, "/", 0, "lovart-xinghe-root", "星河饮品品牌资产空间 (Lovart Workspace)");
        AssetNodeEntity coreBrandDir = createSpace(100L, rootSpace.getId(), rootSpace.getMaterializedPath(), 1,
                "core-brand-vault", "核心品牌规范与配方库 (内部核心区)");
        AssetNodeEntity publicKitDir = createSpace(100L, rootSpace.getId(), rootSpace.getMaterializedPath(), 1,
                "public-collab-kit", "外部联名与视觉素材库 (外包协同开放区)");

        // Grant ACLs:
        // 1. ROLE_BRAND_OWNER gets FULL_CONTROL on "/"
        grantRole(100L, "ROLE_BRAND_OWNER", 0L, "/", PermBit.FULL_CONTROL);
        // 2. ROLE_CONTRACTOR gets READ_ALL + WRITE_INGEST ONLY on publicKitDir subtree! (Cannot see coreBrandDir!)
        grantRole(100L, "ROLE_CONTRACTOR", publicKitDir.getId(), publicKitDir.getMaterializedPath(),
                PermBit.READ_ALL | PermBit.WRITE_INGEST);
        // 3. Tenant 200 isolated admin
        AssetNodeEntity rivalRoot = createSpace(200L, 0L, "/", 0, "tenant200-space", "极光数码租户独立空间 (Tenant 200)");
        grantRole(200L, "ROLE_TENANT_ADMIN", rivalRoot.getId(), rivalRoot.getMaterializedPath(), PermBit.FULL_CONTROL);

        // Run initial asset ingestion & compilation using deterministic compiler so startup never depends on network
        try {
            PrincipalContext.set(PrincipalContext.resolvePreset("lovart-owner"));

            outboxCompileService.ingestAndOptionallyCompile(new WikiDtos.IngestAssetRequest(
                    coreBrandDir.getId(),
                    "brand-spec-v1",
                    "星河饮品品牌视觉规范 v1",
                    AssetType.BRAND_SPEC.getCode(),
                    "brand_visual_guideline_v1.md",
                    """
                    # 星河饮品品牌视觉规范 v1（2026 春季现行版）
                    - 品牌标准主色：深海星蓝 #0044CC，辅助点缀色为银白 #F5F7FA。
                    - 字体规范：标题统一使用思源黑体 Bold，正文行高 1.6，留白比例不低于版面 28%。
                    - 禁用红线：严禁在主视觉大面积使用高饱和荧光绿或霓虹撞色，保持克制清透的科技饮品调性。
                    - 适用范围：所有瓶身包装、线下灯箱海报及电商首图均须严格遵循本规范。
                    """,
                    "seed-brand-spec-v1",
                    "deterministic",
                    true
            ));

            outboxCompileService.ingestAndOptionallyCompile(new WikiDtos.IngestAssetRequest(
                    coreBrandDir.getId(),
                    "secret-formula-2026",
                    "星河气泡水保密风味配方档案 (内部绝密)",
                    AssetType.PRODUCT.getCode(),
                    "confidential_formula_q3.md",
                    """
                    # 星河零糖气泡水核心配方与成本结构（仅内部主理人可见）
                    - 核心风味基底：冷萃白桃浓缩液 3.2% + 天然赤藓糖醇配比方案 B4。
                    - 单瓶包材与灌装综合 BOM 成本上限：1.18 元/瓶，毛利红线 68%。
                    - 关联视觉：量产装遵循 [[brand-spec-v1]] 深海星蓝主色调。
                    """,
                    "seed-secret-formula",
                    "deterministic",
                    true
            ));

            outboxCompileService.ingestAndOptionallyCompile(new WikiDtos.IngestAssetRequest(
                    publicKitDir.getId(),
                    "ip-star-cat",
                    "IP角色设定：星河漫游猫 (StarCat)",
                    AssetType.CHARACTER.getCode(),
                    "character_star_cat.md",
                    """
                    # IP角色设定：星河漫游猫 (StarCat)
                    - 角色外观：佩戴透明宇航头盔的银白短毛猫，耳尖带星芒几何纹样，胸前徽章采用品牌色徽标。
                    - 性格与动作约束：好奇、松弛、轻盈漂浮姿态；禁止出现凶狠表情或杂乱机甲武器元素。
                    - 协同授权：已开放至外部联名设计目录，供海报、周边贴纸与联名礼盒创编调用，视觉配色参考 [[brand-spec-v1]]。
                    """,
                    "seed-ip-star-cat",
                    "deterministic",
                    true
            ));

            outboxCompileService.ingestAndOptionallyCompile(new WikiDtos.IngestAssetRequest(
                    publicKitDir.getId(),
                    "spring-bottle-pack",
                    "2026春季主力瓶标与海报素材包",
                    AssetType.MATERIAL.getCode(),
                    "spring_bottle_material.md",
                    """
                    # 2026春季主力瓶标与KV海报素材包
                    - 当前瓶身主视觉采用 [[brand-spec-v1]] 规定的深海星蓝 #0044CC 渐变底纹。
                    - 画面中心融合 [[ip-star-cat]] 星河漫游猫漂浮插画，转化率在春季大促点击率提升 22%。
                    - 图层组件：含 300DPI 刀版图、透明通道角色贴图与标准 Slogan 字标。
                    """,
                    "seed-spring-bottle-pack",
                    "deterministic",
                    true
            ));

            outboxCompileService.ingestAndOptionallyCompile(new WikiDtos.IngestAssetRequest(
                    publicKitDir.getId(),
                    "legacy-unlinked-note",
                    "历史遗留线下展架尺寸备忘 (未关联孤儿笔记)",
                    AssetType.MATERIAL.getCode(),
                    "old_standee_memo.md",
                    """
                    # 2024旧版商场易拉宝尺寸备忘
                    - 常规展架尺寸 80cm x 200cm，底部预留 15cm 防遮挡安全区，无任何当前品牌与角色引用。
                    """,
                    "seed-orphan-memo",
                    "deterministic",
                    true
            ));

            log.info("Lovart demo workspace seeded successfully.");
        } finally {
            PrincipalContext.clear();
        }
    }

    private AssetNodeEntity createSpace(long tenantId, long parentId, String parentPath, int depth, String slug, String title) {
        AssetNodeEntity space = new AssetNodeEntity();
        space.setTenantId(tenantId);
        space.setParentId(parentId);
        space.setMaterializedPath(parentPath);
        space.setDepth(depth);
        space.setAssetType(AssetType.SPACE.getCode());
        space.setCompileStatus(CompileStatus.ACTIVE_VERIFIED.getCode());
        space.setSlug(slug);
        space.setTitle(title);
        space.setL0Summary("[空间目录] " + title);
        space.setPrimaryColorHex("");
        space.setLatestRawId(0L);
        space.setTokenEstimateL0(12);
        space.setTokenEstimateL1(12);
        space.setTokenEstimateL2(12);
        space.setCreatedBy("seed");
        space.setUpdatedBy("seed");
        assetNodeMapper.insertNode(space);

        String path = parentPath + space.getId() + "/";
        space.setMaterializedPath(path);
        assetNodeMapper.updateMaterializedPath(tenantId, space.getId(), path);
        return space;
    }

    private void grantRole(long tenantId, String roleCode, long nodeId, String pathPrefix, int permMask) {
        AssetAclEntity acl = new AssetAclEntity();
        acl.setTenantId(tenantId);
        acl.setSubjectType(2); // ROLE
        acl.setSubjectId(roleCode);
        acl.setGrantNodeId(nodeId);
        acl.setGrantPathPrefix(pathPrefix);
        acl.setPermMask(permMask);
        acl.setCreatedBy("seed");
        assetAclMapper.insertGrant(acl);
    }
}
