package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import site.jasoncai.assetwiki.domain.AssetLintIssueEntity;

import java.util.List;

/** asset_lint_issue 治理问题单：支持按主节点关闭、结构性告警整批重算、keyset 分页与手工关闭。 */
@Mapper
public interface AssetLintIssueMapper {

    int resolveOpenByPrimaryNode(@Param("tenantId") long tenantId,
                                 @Param("primaryNodeId") long primaryNodeId,
                                 @Param("updatedBy") String updatedBy);

    int resolveOpenStructuralIssues(@Param("tenantId") long tenantId,
                                    @Param("updatedBy") String updatedBy);

    int resolveOpenByTypes(@Param("tenantId") long tenantId,
                           @Param("issueTypes") List<Integer> issueTypes,
                           @Param("updatedBy") String updatedBy);

    int batchInsertIssues(@Param("issues") List<AssetLintIssueEntity> issues);

    List<AssetLintIssueEntity> selectOpenIssuesKeyset(@Param("tenantId") long tenantId,
                                                      @Param("afterId") long afterId,
                                                      @Param("limit") int limit);

    int resolveIssueById(@Param("tenantId") long tenantId,
                         @Param("id") long id,
                         @Param("updatedBy") String updatedBy);

    int batchResolveByIds(@Param("tenantId") long tenantId,
                          @Param("ids") List<Long> ids,
                          @Param("updatedBy") String updatedBy);
}
