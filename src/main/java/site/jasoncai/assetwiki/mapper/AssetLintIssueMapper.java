package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;

import java.util.List;

@Mapper
public interface AssetLintIssueMapper {

    int resolveOpenByPrimaryNode(@Param("tenantId") long tenantId,
                                 @Param("primaryNodeId") long primaryNodeId,
                                 @Param("updatedBy") String updatedBy);

    int resolveOpenStructuralIssues(@Param("tenantId") long tenantId,
                                    @Param("updatedBy") String updatedBy);

    int batchInsertIssues(@Param("issues") List<AssetLintIssueEntity> issues);

    List<AssetLintIssueEntity> selectOpenIssuesKeyset(@Param("tenantId") long tenantId,
                                                      @Param("afterId") long afterId,
                                                      @Param("limit") int limit);

    int resolveIssueById(@Param("tenantId") long tenantId,
                         @Param("id") long id,
                         @Param("updatedBy") String updatedBy);
}
