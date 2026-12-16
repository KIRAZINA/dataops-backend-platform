package com.dataops.platform.persistence.repository.jpa;

import com.dataops.platform.persistence.entity.DataSchemaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Registry of JSON Schemas, at most one row per {@code (source, type)} pair.
 */
@Repository
public interface JpaDataSchemaRepository extends JpaRepository<DataSchemaEntity, Long> {

    Optional<DataSchemaEntity> findBySourceAndType(String source, String type);

    List<DataSchemaEntity> findAllByOrderBySourceAscTypeAsc();
}
