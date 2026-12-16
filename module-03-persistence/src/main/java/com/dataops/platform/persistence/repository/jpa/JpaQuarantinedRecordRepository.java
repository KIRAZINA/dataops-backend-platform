package com.dataops.platform.persistence.repository.jpa;

import com.dataops.platform.persistence.entity.QuarantineStatus;
import com.dataops.platform.persistence.entity.QuarantinedRecordEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * Quarantined payloads awaiting replay or discard.
 */
@Repository
public interface JpaQuarantinedRecordRepository extends JpaRepository<QuarantinedRecordEntity, Long> {

    Page<QuarantinedRecordEntity> findByStatusOrderByCreatedAtDesc(QuarantineStatus status,
                                                                   Pageable pageable);

    Page<QuarantinedRecordEntity> findBySourceAndStatusOrderByCreatedAtDesc(String source,
                                                                            QuarantineStatus status,
                                                                            Pageable pageable);

    long countByStatus(QuarantineStatus status);
}
