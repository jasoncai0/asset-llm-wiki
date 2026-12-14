package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetAclEntity;

import java.util.List;

/** asset_acl 权限查询：一次取出当前主体在本租户的全部授权，前缀匹配在内存完成。 */
@Mapper
public interface AssetAclMapper {

    int insertGrant(AssetAclEntity entity);

    List<AssetAclEntity> selectGrantsForPrincipal(@Param("tenantId") long tenantId,
                                                  @Param("userId") String userId,
                                                  @Param("roles") List<String> roles);
}
