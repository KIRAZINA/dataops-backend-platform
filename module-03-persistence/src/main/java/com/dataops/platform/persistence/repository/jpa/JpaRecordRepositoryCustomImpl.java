package com.dataops.platform.persistence.repository.jpa;

import com.dataops.platform.persistence.entity.PersistedRecord;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Native PostgreSQL implementation of
 * {@link JpaRecordRepositoryCustom#findByPayloadFilter}. Only invoked when
 * Hibernate is configured with {@code PostgreSQLDialect}; H2 and other
 * fallback databases use the in-memory payload matcher in
 * {@code PersistenceService}.
 */
public class JpaRecordRepositoryCustomImpl implements JpaRecordRepositoryCustom {

    private static final String PAYLOAD_CONTAINMENT =
            "payload @> jsonb_build_object(CAST(:payloadKey AS text), CAST(:payloadValue AS text))";

    @jakarta.persistence.PersistenceContext
    private EntityManager entityManager;

    @Override
    public Page<PersistedRecord> findByPayloadFilter(
            String source,
            String type,
            Instant from,
            Instant to,
            String payloadKey,
            String payloadValue,
            Pageable pageable) {

        StringBuilder where = new StringBuilder(" WHERE ").append(PAYLOAD_CONTAINMENT);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("payloadKey", payloadKey);
        params.put("payloadValue", payloadValue);

        if (source != null && !source.isBlank()) {
            where.append(" AND source = :source");
            params.put("source", source);
        }
        if (type != null && !type.isBlank()) {
            where.append(" AND type = :type");
            params.put("type", type);
        }
        if (from != null) {
            where.append(" AND ingested_at >= :from");
            params.put("from", LocalDateTime.ofInstant(from, ZoneOffset.UTC));
        }
        if (to != null) {
            where.append(" AND ingested_at <= :to");
            params.put("to", LocalDateTime.ofInstant(to, ZoneOffset.UTC));
        }

        Query dataQuery = entityManager.createNativeQuery(
                "SELECT * FROM persisted_record" + where + orderBy(pageable.getSort()),
                PersistedRecord.class);
        Query countQuery = entityManager.createNativeQuery(
                "SELECT COUNT(*) FROM persisted_record" + where);

        for (Map.Entry<String, Object> entry : params.entrySet()) {
            dataQuery.setParameter(entry.getKey(), entry.getValue());
            countQuery.setParameter(entry.getKey(), entry.getValue());
        }

        if (!pageable.isUnpaged()) {
            dataQuery.setFirstResult((int) pageable.getOffset());
            dataQuery.setMaxResults(pageable.getPageSize());
        }

        @SuppressWarnings("unchecked")
        List<PersistedRecord> content = dataQuery.getResultList();
        long total = ((Number) countQuery.getSingleResult()).longValue();
        return new PageImpl<>(content, pageable, total);
    }

    /**
     * Maps the whitelisted API sort properties to physical columns and always
     * appends {@code id} as the final tiebreaker. Because only fixed strings are
     * appended to {@code ORDER BY}, user-supplied sort input cannot inject SQL.
     */
    private static String orderBy(Sort sort) {
        List<String> clauses = new ArrayList<>();
        if (sort == null || sort.isUnsorted()) {
            clauses.add("id ASC");
        } else {
            for (Sort.Order order : sort) {
                String column = switch (order.getProperty()) {
                    case "ingestedAt" -> "ingested_at";
                    case "id" -> "id";
                    default -> throw new IllegalArgumentException(
                            "Unsupported sort property for native payload query: " + order.getProperty());
                };
                clauses.add(column + (order.isAscending() ? " ASC" : " DESC"));
            }
            if (sort.stream().noneMatch(order -> "id".equals(order.getProperty()))) {
                Sort.Order primary = sort.iterator().next();
                clauses.add("id " + (primary.isAscending() ? "ASC" : "DESC"));
            }
        }
        return " ORDER BY " + String.join(", ", clauses);
    }
}
