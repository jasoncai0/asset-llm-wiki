package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import site.jasoncai.assetwiki.domain.IdempotencyRecordEntity;

/** idempotency_record 幂等记录：按租户 + 操作类型 + 幂等键定位已完成请求。 */
@Mapper
public interface IdempotencyRecordMapper {

    @Select("""
            SELECT id, tenant_id, operation_code, idempotency_key, target_entity_id, created_at
            FROM idempotency_record
            WHERE tenant_id = #{tenantId}
              AND operation_code = #{operationCode}
              AND idempotency_key = #{idempotencyKey}
            """)
    IdempotencyRecordEntity selectByKey(@Param("tenantId") long tenantId,
                                        @Param("operationCode") String operationCode,
                                        @Param("idempotencyKey") String idempotencyKey);

    @Insert("""
            INSERT INTO idempotency_record (tenant_id, operation_code, idempotency_key, target_entity_id)
            VALUES (#{tenantId}, #{operationCode}, #{idempotencyKey}, #{targetEntityId})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertRecord(IdempotencyRecordEntity entity);
}
