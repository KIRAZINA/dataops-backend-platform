package com.dataops.platform.persistence.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deterministic payload hashing for ingestion integrity checks.
 *
 * <p>The hash covers the record's {@code source}, {@code type}, and payload, so
 * two different logical records that happen to share a payload still hash
 * differently. Map entries (including nested maps) are serialised in key order,
 * so the same payload produces the same hash regardless of the order in which
 * the keys were inserted or iterated.
 */
public final class PayloadHasher {

    public static final String ALGORITHM = "SHA-256";

    /** Size of the lowercase hex SHA-256 digest. */
    public static final int HASH_LENGTH = 64;

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true);

    private PayloadHasher() {
    }

    /**
     * @return the lowercase 64-character hex SHA-256 digest of the canonical
     *         {@code (source, type, payload)} representation.
     */
    public static String hash(String source, String type, Map<String, Object> payload) {
        return sha256Hex(canonicalBytes(source, type, payload));
    }

    /**
     * Canonical JSON bytes used as hash input. Exposed so tests (and future
     * integrity checks) can inspect exactly what is hashed.
     */
    public static byte[] canonicalBytes(String source, String type, Map<String, Object> payload) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("source", source == null ? "" : source);
        canonical.put("type", type == null ? "" : type);
        canonical.put("payload", payload == null ? Map.of() : payload);
        try {
            return CANONICAL_MAPPER.writeValueAsBytes(canonical);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to canonicalize payload for hashing", e);
        }
    }

    private static String sha256Hex(byte[] input) {
        try {
            MessageDigest digest = MessageDigest.getInstance(ALGORITHM);
            return HexFormat.of().formatHex(digest.digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available in this JVM", e);
        }
    }
}
