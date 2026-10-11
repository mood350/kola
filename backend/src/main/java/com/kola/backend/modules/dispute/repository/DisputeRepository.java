package com.kola.backend.modules.dispute.repository;

import com.kola.backend.modules.dispute.entity.Dispute;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface DisputeRepository extends JpaRepository<Dispute, UUID> {

    Optional<Dispute> findByTransactionReference(String transactionReference);

    boolean existsByTransactionReference(String transactionReference);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Dispute d where d.transactionReference = :reference")
    Optional<Dispute> findByTransactionReferenceForUpdate(@Param("reference") String reference);

    List<Dispute> findAllByOrderByCreatedAtDesc();
}
