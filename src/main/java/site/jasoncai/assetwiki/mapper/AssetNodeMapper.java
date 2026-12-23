package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;

import java.time.LocalDateTime;
import java.util.List;

/** asset_node 读写：所有查询显式带 tenant_id，使用 keyset 分页、批量 IN 与乐观锁版本更新。 */
@Mapper
public interface AssetNodeMapper {

    int insertNode(AssetNodeEntity entity);

    int updateMaterializedPath(@Param("tenantId") long tenantId,
                               @Param("id") long id,
                               @Param("materializedPath") String materializedPath);

    AssetNodeEntity selectById(@Param("tenantId") long tenantId,
                               @Param("id") long id);

    AssetNodeEntity selectBySlug(@Param("tenantId") long tenantId,
                                 @Param("slug") String slug);

    List<AssetNodeEntity> selectByIds(@Param("tenantId") long tenantId,
                                      @Param("ids") List<Long> ids);

    List<AssetNodeEntity> selectBySlugs(@Param("tenantId") long tenantId,
                                        @Param("slugs") List<String> slugs);

    List<AssetNodeEntity> selectTenantCatalogKeyset(@Param("tenantId") long tenantId,
                                                    @Param("afterId") long afterId,
                                                    @Param("limit") int limit);

    List<AssetNodeEntity> selectSubtreesCatalogKeyset(@Param("tenantId") long tenantId,
                                                      @Param("prefixes") List<String> prefixes,
                                                      @Param("afterId") long afterId,
                                                      @Param("limit") int limit);

    int markPendingCompileWithVersion(@Param("tenantId") long tenantId,
                                      @Param("id") long id,
                                      @Param("latestRawId") long latestRawId,
                                      @Param("updatedBy") String updatedBy,
                                      @Param("expectedVersion") int expectedVersion);

    default int updateCompiledWithVersion(long tenantId,
                                          long id,
                                          int compileStatus,
                                          String l0Summary,
                                          String primaryColorHex,
                                          int tokenL0,
                                          int tokenL1,
                                          int tokenL2,
                                          String updatedBy,
                                          int expectedVersion) {
        return updateCompiledWithVersion(tenantId, id, compileStatus, 1, l0Summary, primaryColorHex,
                "", tokenL0, tokenL1, tokenL2, null, null, updatedBy, expectedVersion);
    }

    int updateCompiledWithVersion(@Param("tenantId") long tenantId,
                                  @Param("id") long id,
                                  @Param("compileStatus") int compileStatus,
                                  @Param("freshnessStatus") int freshnessStatus,
                                  @Param("l0Summary") String l0Summary,
                                  @Param("primaryColorHex") String primaryColorHex,
                                  @Param("factFingerprint") String factFingerprint,
                                  @Param("tokenL0") int tokenL0,
                                  @Param("tokenL1") int tokenL1,
                                  @Param("tokenL2") int tokenL2,
                                  @Param("lastVerifiedAt") LocalDateTime lastVerifiedAt,
                                  @Param("nextReviewAt") LocalDateTime nextReviewAt,
                                  @Param("updatedBy") String updatedBy,
                                  @Param("expectedVersion") int expectedVersion);

    int batchUpdateStatus(@Param("tenantId") long tenantId,
                          @Param("ids") List<Long> ids,
                          @Param("compileStatus") int compileStatus,
                          @Param("updatedBy") String updatedBy);

    int batchUpdateFreshnessStatus(@Param("tenantId") long tenantId,
                                   @Param("ids") List<Long> ids,
                                   @Param("freshnessStatus") int freshnessStatus,
                                   @Param("updatedBy") String updatedBy);

    int batchUpdateAutoRecompiledAt(@Param("tenantId") long tenantId,
                                    @Param("ids") List<Long> ids,
                                    @Param("autoRecompiledAt") LocalDateTime autoRecompiledAt,
                                    @Param("updatedBy") String updatedBy);

    int markSupersededBy(@Param("tenantId") long tenantId,
                         @Param("id") long id,
                         @Param("supersededByNodeId") long supersededByNodeId,
                         @Param("updatedBy") String updatedBy);

    int updateVerifyWithVersion(@Param("tenantId") long tenantId,
                                @Param("id") long id,
                                @Param("freshnessStatus") int freshnessStatus,
                                @Param("validUntil") LocalDateTime validUntil,
                                @Param("lastVerifiedAt") LocalDateTime lastVerifiedAt,
                                @Param("nextReviewAt") LocalDateTime nextReviewAt,
                                @Param("updatedBy") String updatedBy,
                                @Param("expectedVersion") int expectedVersion);

    int updateAuthorityTierWithVersion(@Param("tenantId") long tenantId,
                                       @Param("id") long id,
                                       @Param("authorityTier") int authorityTier,
                                       @Param("updatedBy") String updatedBy,
                                       @Param("expectedVersion") int expectedVersion);

    int updateLifecycleWithVersion(@Param("tenantId") long tenantId,
                                   @Param("id") long id,
                                   @Param("authorityTier") int authorityTier,
                                   @Param("validFrom") LocalDateTime validFrom,
                                   @Param("validUntil") LocalDateTime validUntil,
                                   @Param("reviewIntervalDays") int reviewIntervalDays,
                                   @Param("nextReviewAt") LocalDateTime nextReviewAt,
                                   @Param("updatedBy") String updatedBy,
                                   @Param("expectedVersion") int expectedVersion);

    List<Long> selectDistinctTenantIds(@Param("limit") int limit);

    int updateStatusWithVersion(@Param("tenantId") long tenantId,
                                @Param("id") long id,
                                @Param("compileStatus") int compileStatus,
                                @Param("updatedBy") String updatedBy,
                                @Param("expectedVersion") int expectedVersion);

    int softDeleteNodeWithVersion(@Param("tenantId") long tenantId,
                                  @Param("id") long id,
                                  @Param("deletedAt") long deletedAt,
                                  @Param("updatedBy") String updatedBy,
                                  @Param("expectedVersion") int expectedVersion);

    int batchRestoreStaleToVerified(@Param("tenantId") long tenantId,
                                    @Param("ids") List<Long> ids,
                                    @Param("updatedBy") String updatedBy);
}
