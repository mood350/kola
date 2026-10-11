package com.kola.backend.modules.scheduling.repository;

import com.kola.backend.common.enums.ScheduledTaskStatus;
import com.kola.backend.modules.scheduling.entity.ScheduledTask;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScheduledTaskRepository extends JpaRepository<ScheduledTask, UUID> {

    @Query("select t.id from ScheduledTask t where t.status = :status and t.nextRunAt <= :now")
    List<UUID> findDueIds(@Param("status") ScheduledTaskStatus status, @Param("now") Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from ScheduledTask t where t.id = :id")
    Optional<ScheduledTask> findByIdForUpdate(@Param("id") UUID id);

    List<ScheduledTask> findByUserIdOrderByNextRunAtAsc(UUID userId);
}
