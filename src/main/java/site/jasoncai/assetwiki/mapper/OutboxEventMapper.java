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

/** outbox_event 异步事件：0=PENDING、1=PROCESSING、2=DONE、3=FAILED，认领使用 version 乐观锁 + locked_until 僵死租约回收。 */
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

    /**
     * 使用 UNION 分别命中 idx_outbox_poll 与 idx_outbox_locked：
     * 1) 正常待消费事件 (event_status=0 且已到 next_retry_at)
     * 2) 进程崩溃遗留的僵死事件 (event_status=1 且 locked_until 已过期)
     */
    @Select("""
            SELECT id, tenant_id, event_type, aggregate_id, payload_ref_id,
                   preferred_provider, event_status, retry_count, next_retry_at,
                   locked_until, error_msg, version, created_at, updated_at
            FROM (
                SELECT id, tenant_id, event_type, aggregate_id, payload_ref_id,
                       preferred_provider, event_status, retry_count, next_retry_at,
                       locked_until, error_msg, version, created_at, updated_at
                FROM outbox_event
                WHERE event_status = 0
                  AND next_retry_at <= CURRENT_TIMESTAMP(3)
                UNION
                SELECT id, tenant_id, event_type, aggregate_id, payload_ref_id,
                       preferred_provider, event_status, retry_count, next_retry_at,
                       locked_until, error_msg, version, created_at, updated_at
                FROM outbox_event
                WHERE event_status = 1
                  AND locked_until IS NOT NULL
                  AND locked_until <= CURRENT_TIMESTAMP(3)
            ) AS due_events
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<OutboxEventEntity> selectPendingBatch(@Param("limit") int limit);

    @Update("""
            UPDATE outbox_event
            SET event_status = 1,
                locked_until = #{lockedUntil},
                version = version + 1
            WHERE id = #{id}
              AND (
                  event_status = 0
                  OR (event_status = 1 AND locked_until IS NOT NULL AND locked_until <= #{nowUtc})
              )
              AND version = #{expectedVersion}
            """)
    int claimWithVersion(@Param("id") long id,
                         @Param("expectedVersion") int expectedVersion,
                         @Param("nowUtc") LocalDateTime nowUtc,
                         @Param("lockedUntil") LocalDateTime lockedUntil);

    @Update("""
            UPDATE outbox_event
            SET event_status = 2,
                locked_until = NULL,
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
                locked_until = NULL,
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
