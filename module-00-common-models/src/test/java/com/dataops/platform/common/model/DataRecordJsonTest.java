package com.dataops.platform.common.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DataRecord JSON contract")
class DataRecordJsonTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    @DisplayName("Serialises a single id field sourced from the key")
    void serialisesSingleIdField() throws Exception {
        Instant timestamp = Instant.parse("2026-01-02T03:04:05Z");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("value", 42);

        DataRecord record = DataRecord.builder()
                .key("record-1")
                .source("api")
                .type("JSON")
                .payload(payload)
                .timestamp(timestamp)
                .build();

        JsonNode json = mapper.readTree(mapper.writeValueAsString(record));

        assertEquals("record-1", json.get("id").asText());
        assertEquals("api", json.get("source").asText());
        assertEquals("JSON", json.get("type").asText());
        assertEquals(42, json.get("data").get("value").asInt());
        assertEquals("2026-01-02T03:04:05Z", json.get("ingested_at").asText());

        // The Java helper id() must not produce a second "id" property, and the
        // raw field name "key" must not leak into the JSON contract.
        assertFalse(json.has("key"), "Serialised JSON must not contain a 'key' property");
    }

    @Test
    @DisplayName("Deserialises id back into key and keeps id() in sync")
    void deserialisesIdIntoKey() throws Exception {
        String json = "{\"id\":\"record-2\",\"source\":\"csv\",\"type\":\"CSV\","
                + "\"data\":{\"value\":7},\"ingested_at\":\"2026-05-06T07:08:09Z\"}";

        DataRecord record = mapper.readValue(json, DataRecord.class);

        assertNotNull(record);
        assertEquals("record-2", record.getKey());
        assertEquals("record-2", record.id(), "id() must remain a compatible alias for getKey()");
        assertEquals("csv", record.getSource());
        assertEquals("CSV", record.getType());
        assertEquals(7, ((Number) record.getPayload().get("value")).intValue());
        assertEquals(Instant.parse("2026-05-06T07:08:09Z"), record.getTimestamp());
    }

    @Test
    @DisplayName("Round-trips without conflicting property definitions")
    void roundTripsCleanly() throws Exception {
        DataRecord original = DataRecord.builder()
                .key("abc")
                .source("api")
                .type("XML")
                .payload(Map.of("a", 1))
                .timestamp(Instant.parse("2026-12-31T23:59:59Z"))
                .build();

        String json = mapper.writeValueAsString(original);
        DataRecord copy = mapper.readValue(json, DataRecord.class);

        assertEquals(original.getKey(), copy.getKey());
        assertEquals(original.id(), copy.id());
        assertEquals(original.getSource(), copy.getSource());
        assertEquals(original.getType(), copy.getType());
        assertEquals(original.getPayload(), copy.getPayload());
        assertEquals(original.getTimestamp(), copy.getTimestamp());

        // Exactly one occurrence of the "id" field in the serialised form.
        int occurrences = json.split("\"id\"", -1).length - 1;
        assertEquals(1, occurrences, "JSON must contain exactly one 'id' field: " + json);
        assertTrue(json.contains("\"id\":\"abc\""), json);
    }
}
