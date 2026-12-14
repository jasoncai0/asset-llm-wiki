package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import site.jasoncai.assetwiki.domain.OutboxEventEntity;

import java.time.LocalDateTime;
import java.util.List;

/** outbox_event 异步事件：0=PENDING、1=PROCESSING、2=DONE、3=FAILED，认领使用 version 乐观锁。 */
@Mapper
public interface OutboxEventMapper {

    @Insert("""
            INSERT INTO outbox_event (
                tenant_id, event_type, aggregate_id, payload_ref_id,
                preferred_provider, event_status, retry_count, error_msg, version
            ) VALUES (
                #{tenantId}, #{eventType}, #{aggregateId}, #{payloadRefId},
                #{preferredProvider}, 0, 0, '', 1
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insertEvent(OutboxEventEntity entity);

    @Select("""
            SELECT id, tenant_id, event_type, aggregate_id, payload_ref_id,
                   preferred_provider, event_status, retry_count, next_retry_at,
                   error_msg, version, created_at, updated_at
            FROM outbox_event
            WHERE event_status = 0
              AND next_retry_at <= CURRENT_TIMESTAMP(3)
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<OutboxEventEntity> selectPendingBatch(@Param("limit") int limit);

    @Update("""
            UPDATE outbox_event
            SET event_status = 1,
                version = version + 1
            WHERE id = #{id}
              AND event_status = 0
              AND version = #{expectedVersion}
            """)
    int claimWithVersion(@Param("id") long id,
                         @Param("expectedVersion") int expectedVersion);

    @Update("""
            UPDATE outbox_event
            SET event_status = 2,
                error_msg = '',
                version = version + 1
            WHERE id = #{id}
            """)
    int markDone(@Param("id") long id);

    @Update("""
            UPDATE outbox_event
            SET event_status = #{nextStatus},
                retry_count = #{retryCount},
                next_retry_at = #{nextRetryAt},
                error_msg = #{errorMsg},
                version = version + 1
            WHERE id = #{id}
            """)
    int markRetryOrFailed(@Param("id") long id,
                          @Param("nextStatus") int nextStatus,
                          @Param("retryCount") int retryCount,
                          @Param("nextRetryAt") LocalDateTime nextRetryAt,
                          @Param("errorMsg") String errorMsg);

    @Select("""
            SELECT COUNT(1)
            FROM outbox_event
            WHERE tenant_id = #{tenantId} AND event_status IN (0, 1)
            """)
    int countPendingForTenant(@Param("tenantId") long tenantId);
}
