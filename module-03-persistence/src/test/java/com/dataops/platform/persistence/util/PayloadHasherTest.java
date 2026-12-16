package com.dataops.platform.persistence.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PayloadHasher deterministic SHA-256")
class PayloadHasherTest {

    @Test
    @DisplayName("Same payload hashes identically regardless of map insertion order")
    void insertionOrderDoesNotMatter() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("b", 2);
        first.put("a", 1);
        first.put("nested", nested("z", 26, "a", 1));

        Map<String, Object> second = new LinkedHashMap<>();
        second.put("nested", nested("a", 1, "z", 26));
        second.put("a", 1);
        second.put("b", 2);

        assertEquals(PayloadHasher.hash("api", "JSON", first),
                PayloadHasher.hash("api", "JSON", second));
    }

    @Test
    @DisplayName("Hash is a lowercase 64-character SHA-256 hex digest")
    void hashShape() {
        String hash = PayloadHasher.hash("api", "JSON", Map.of("value", 42));

        assertEquals(PayloadHasher.HASH_LENGTH, hash.length());
        assertTrue(hash.matches("[0-9a-f]{64}"), "unexpected hash format: " + hash);
    }

    @Test
    @DisplayName("Source, type, and payload all contribute to the hash")
    void allInputsContribute() {
        Map<String, Object> payload = Map.of("value", 42);

        String baseline = PayloadHasher.hash("api", "JSON", payload);

        assertNotEquals(baseline, PayloadHasher.hash("csv", "JSON", payload));
        assertNotEquals(baseline, PayloadHasher.hash("api", "XML", payload));
        assertNotEquals(baseline, PayloadHasher.hash("api", "JSON", Map.of("value", 43)));
    }

    @Test
    @DisplayName("Null payload is treated as an empty map")
    void nullPayloadIsEmptyMap() {
        assertEquals(PayloadHasher.hash("api", "JSON", Map.of()),
                PayloadHasher.hash("api", "JSON", null));
    }

    @Test
    @DisplayName("Canonical bytes are stable and contain the source/type envelope")
    void canonicalBytesAreStable() {
        String first = new String(PayloadHasher.canonicalBytes("api", "JSON", Map.of("b", 2, "a", 1)));
        String second = new String(PayloadHasher.canonicalBytes("api", "JSON", Map.of("a", 1, "b", 2)));

        assertEquals(first, second);
        assertTrue(first.contains("\"source\":\"api\""));
        assertTrue(first.contains("\"type\":\"JSON\""));
    }

    private static Map<String, Object> nested(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(k1, v1);
        map.put(k2, v2);
        return map;
    }
}
