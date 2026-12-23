package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetFactClaimEntity;

import java.util.List;

@Mapper
public interface AssetFactClaimMapper {

    int softDeleteByNode(@Param("tenantId") long tenantId,
                         @Param("nodeId") long nodeId,
                         @Param("deletedAt") long deletedAt);

    int batchInsertClaims(@Param("claims") List<AssetFactClaimEntity> claims);

    List<AssetFactClaimEntity> selectByNodeId(@Param("tenantId") long tenantId,
                                              @Param("nodeId") long nodeId);

    List<AssetFactClaimEntity> selectActiveByTenantAndKeys(@Param("tenantId") long tenantId,
                                                           @Param("factKeys") List<String> factKeys,
                                                           @Param("limit") int limit);
}
