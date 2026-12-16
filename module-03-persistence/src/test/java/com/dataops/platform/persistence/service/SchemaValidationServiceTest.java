package com.dataops.platform.persistence.service;

import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.persistence.entity.DataSchemaEntity;
import com.dataops.platform.persistence.repository.jpa.JpaDataSchemaRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the schema gate itself, independent of the HTTP layer.
 *
 * <p>The contract under test is deliberately small:
 * <ul>
 *   <li>a payload that satisfies the active schema produces no issues;</li>
 *   <li>a payload missing a required property or using the wrong type
 *       produces at least one issue;</li>
 *   <li>a {@code (source, type)} pair without an active schema is
 *       pass-through — this is what keeps every existing pipeline working.</li>
 * </ul>
 */
@DisplayName("SchemaValidationService")
class SchemaValidationServiceTest {

    private static final String SOURCE = "orders";
    private static final String TYPE = "JSON";

    private static final String ORDER_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "orderId": { "type": "string" },
                "amount": { "type": "number" }
              },
              "required": ["orderId", "amount"]
            }
            """;

    private JpaDataSchemaRepository repository;
    private SchemaValidationService service;

    @BeforeEach
    void setUp() {
        repository = mock(JpaDataSchemaRepository.class);
        service = new SchemaValidationService(repository, new ObjectMapper());
    }

    private void register(String definition, boolean active) {
        when(repository.findBySourceAndType(SOURCE, TYPE)).thenReturn(Optional.of(
                DataSchemaEntity.builder()
                        .id(1L)
                        .source(SOURCE)
                        .type(TYPE)
                        .version(1)
                        .schemaDefinition(definition)
                        .active(active)
                        .build()));
    }

    @Test
    @DisplayName("valid payload produces no issues")
    void validPayloadPasses() {
        register(ORDER_SCHEMA, true);

        List<ValidationIssue> issues = service.validate(SOURCE, TYPE,
                Map.of("orderId", "A-1", "amount", 42));

        assertTrue(issues.isEmpty(), "a conforming payload must pass: " + issues);
    }

    @Test
    @DisplayName("missing required property produces an issue naming the field")
    void missingRequiredPropertyFails() {
        register(ORDER_SCHEMA, true);

        List<ValidationIssue> issues = service.validate(SOURCE, TYPE,
                Map.of("orderId", "A-1"));

        assertFalse(issues.isEmpty(), "a payload missing 'amount' must be rejected");
        assertTrue(issues.stream().anyMatch(issue ->
                        (issue.field() != null && issue.field().contains("amount"))
                                || issue.message().contains("amount")),
                "the issue must point at the missing property: " + issues);
    }

    @Test
    @DisplayName("wrong property type produces an issue")
    void wrongTypeFails() {
        register(ORDER_SCHEMA, true);

        List<ValidationIssue> issues = service.validate(SOURCE, TYPE,
                Map.of("orderId", "A-1", "amount", "not-a-number"));

        assertFalse(issues.isEmpty(), "a string 'amount' must fail a numeric schema");
        assertTrue(issues.stream().anyMatch(issue ->
                        (issue.field() != null && issue.field().contains("amount"))
                                || issue.message().toLowerCase().contains("number")
                                || issue.message().toLowerCase().contains("integer")),
                "the issue must describe the type mismatch: " + issues);
    }

    @Test
    @DisplayName("unregistered source/type is pass-through")
    void unregisteredPairPassesThrough() {
        when(repository.findBySourceAndType("legacy", "JSON")).thenReturn(Optional.empty());

        List<ValidationIssue> issues = service.validate("legacy", "JSON",
                Map.of("anything", "goes"));

        assertTrue(issues.isEmpty(),
                "pairs without a schema must never be gated (backward compatibility)");
    }

    @Test
    @DisplayName("deactivated schema is pass-through")
    void inactiveSchemaPassesThrough() {
        register(ORDER_SCHEMA, false);

        List<ValidationIssue> issues = service.validate(SOURCE, TYPE, Map.of("orderId", "A-1"));

        assertTrue(issues.isEmpty(), "an inactive schema must stop gating immediately");
    }

    @Test
    @DisplayName("cache invalidation picks up a new schema revision")
    void invalidationPicksUpNewRevision() {
        DataSchemaEntity entity = DataSchemaEntity.builder()
                .id(1L)
                .source(SOURCE)
                .type(TYPE)
                .version(1)
                .schemaDefinition(ORDER_SCHEMA)
                .active(true)
                .build();
        when(repository.findBySourceAndType(SOURCE, TYPE)).thenReturn(Optional.of(entity));

        Map<String, Object> payload = Map.of("orderId", "A-1", "amount", 1);
        assertTrue(service.validate(SOURCE, TYPE, payload).isEmpty());

        // Tighten the schema (amount must now be > 0 is not representable
        // without a numeric exclusiveMinimum, so switch to requiring a third
        // property) and bump the version, exactly like the registry does.
        entity.setVersion(2);
        entity.setSchemaDefinition("""
                {
                  "type": "object",
                  "properties": {
                    "orderId": { "type": "string" },
                    "amount": { "type": "number" },
                    "currency": { "type": "string" }
                  },
                  "required": ["orderId", "amount", "currency"]
                }
                """);
        service.invalidateAll();

        assertFalse(service.validate(SOURCE, TYPE, payload).isEmpty(),
                "the compiled schema cache must be invalidated on registry writes");
    }

    @Test
    @DisplayName("non-object schema documents are rejected before they can be stored")
    void nonObjectSchemaDocumentIsRejected() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.assertValidSchema(
                        new ObjectMapper().readTree("\"not-a-schema\"")));
    }
}
