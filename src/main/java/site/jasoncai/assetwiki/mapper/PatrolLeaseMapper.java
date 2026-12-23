package site.jasoncai.assetwiki.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/** 轻量级定时巡检分布式租约 Mapper，支持按租户抢占与长巡检分页续租。 */
@Mapper
public interface PatrolLeaseMapper {

    @Insert("""
            INSERT IGNORE INTO patrol_lease (lease_key, owner_instance, lease_until, version)
            VALUES (#{leaseKey}, #{ownerInstance}, #{initialLeaseUntil}, 1)
            """)
    int initLeaseIfAbsent(@Param("leaseKey") String leaseKey,
                          @Param("ownerInstance") String ownerInstance,
                          @Param("initialLeaseUntil") LocalDateTime initialLeaseUntil);

    @Update("""
            UPDATE patrol_lease
            SET owner_instance = #{ownerInstance},
                lease_until = #{newLeaseUntil},
                version = version + 1
            WHERE lease_key = #{leaseKey}
              AND (lease_until <= #{nowUtc} OR owner_instance = #{ownerInstance})
            """)
    int tryAcquireLease(@Param("leaseKey") String leaseKey,
                        @Param("ownerInstance") String ownerInstance,
                        @Param("nowUtc") LocalDateTime nowUtc,
                        @Param("newLeaseUntil") LocalDateTime newLeaseUntil);

    @Update("""
            UPDATE patrol_lease
            SET lease_until = #{newLeaseUntil},
                version = version + 1
            WHERE lease_key = #{leaseKey}
              AND owner_instance = #{ownerInstance}
            """)
    int renewLease(@Param("leaseKey") String leaseKey,
                   @Param("ownerInstance") String ownerInstance,
                   @Param("newLeaseUntil") LocalDateTime newLeaseUntil);
}
