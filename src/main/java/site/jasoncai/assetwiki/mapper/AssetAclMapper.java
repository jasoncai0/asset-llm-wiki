package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetAclEntity;

import java.util.List;

@Mapper
public interface AssetAclMapper {

    int insertGrant(AssetAclEntity entity);

    List<AssetAclEntity> selectGrantsForPrincipal(@Param("tenantId") long tenantId,
                                                  @Param("userId") String userId,
                                                  @Param("roles") List<String> roles);
}
