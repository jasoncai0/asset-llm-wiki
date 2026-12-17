package site.jasoncai.assetwiki.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.domain.AssetAclEntity;
import site.jasoncai.assetwiki.domain.AssetAliasEntity;
import site.jasoncai.assetwiki.domain.AssetBrandEntity;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.BrandDtos;
import site.jasoncai.assetwiki.mapper.AssetAliasMapper;
import site.jasoncai.assetwiki.mapper.AssetBrandMapper;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** 鉴定门禁的权重下限单元测试，不连接数据库。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AssetIdentifyServiceTest {

    @Mock
    private AssetAliasMapper assetAliasMapper;
    @Mock
    private AssetBrandMapper assetBrandMapper;
    @Mock
    private AssetNodeMapper assetNodeMapper;
    @Mock
    private PermissionTreeGuard permissionTreeGuard;

    private AssetIdentifyService service;
    private PrincipalContext.AuthPrincipal principal;
    private AssetBrandEntity brand;
    private AssetNodeEntity node;

    @BeforeEach
    void setUp() {
        service = new AssetIdentifyService(assetAliasMapper, assetBrandMapper, assetNodeMapper, permissionTreeGuard);
        principal = PrincipalContext.resolvePreset("lovart-owner");
        brand = new AssetBrandEntity();
        brand.setNodeId(42L);
        brand.setTenantId(100L);
        brand.setCanonicalName("星河饮品");
        brand.setStatus(AssetBrandEntity.STATUS_ACTIVE);
        node = new AssetNodeEntity();
        node.setId(42L);
        node.setTenantId(100L);
        node.setTitle("星河饮品");
        node.setMaterializedPath("/42/");
    }

    @Test
    void shouldNotLockASingleAliasBelowTheWeightFloor() {
        stubMatch(0.6);

        BrandDtos.IdentifyResponse response = service.identify(principal,
                new BrandDtos.IdentifyRequest("小星", null, null, null));

        assertEquals("UNRESOLVED", response.resolution());
        assertEquals("", response.scope());
    }

    @Test
    void shouldLockASingleAliasAtTheWeightFloor() {
        stubMatch(0.75);

        BrandDtos.IdentifyResponse response = service.identify(principal,
                new BrandDtos.IdentifyRequest("小星", null, null, null));

        assertEquals("LOCKED", response.resolution());
        assertEquals("asset://brand/42", response.scope());
    }

    private void stubMatch(double weight) {
        AssetAliasEntity alias = new AssetAliasEntity();
        alias.setNodeId(42L);
        alias.setNormalizedAlias("小星");
        alias.setDisplayAlias("小星");
        alias.setAliasType(AssetAliasEntity.TYPE_LLM);
        alias.setWeight(BigDecimal.valueOf(weight));
        when(assetAliasMapper.selectActiveByNormalized(eq(100L), anyList())).thenReturn(List.of(alias));
        when(assetBrandMapper.selectByNodeIds(eq(100L), anyList())).thenReturn(List.of(brand));
        when(assetNodeMapper.selectByIds(eq(100L), anyList())).thenReturn(List.of(node));
        AssetAclEntity grant = new AssetAclEntity();
        grant.setGrantPathPrefix("/");
        grant.setPermMask(PermBit.DISCOVER_L0_L1);
        when(permissionTreeGuard.loadSnapshot(principal))
                .thenReturn(new PermissionTreeGuard.GrantSnapshot(principal, List.of(grant), false, List.of("/")));
    }
}
