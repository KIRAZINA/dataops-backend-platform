package com.dataops.platform.aop;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("LoggingAspect argument sanitisation")
class LoggingAspectTest {

    private final LoggingAspect aspect = new LoggingAspect();

    @Test
    @DisplayName("Sensitive map keys are masked (case/separator insensitive)")
    void sensitiveMapKeysAreMasked() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("username", "alice");
        payload.put("password", "super-secret-password");
        payload.put("apiKey", "key-123");
        payload.put("api_key", "key-456");
        payload.put("Authorization", "Bearer abcdef");
        payload.put("token", "tok-789");
        payload.put("creditCard", "4111111111111111");
        payload.put("userSecret", "hidden");
        payload.put("ssn", "123-45-6789");

        String rendered = aspect.argsToSimpleString(new Object[]{payload});

        assertTrue(rendered.contains("username=alice"), rendered);
        assertTrue(rendered.contains("***"), rendered);
        assertFalse(rendered.contains("super-secret-password"), rendered);
        assertFalse(rendered.contains("key-123"), rendered);
        assertFalse(rendered.contains("key-456"), rendered);
        assertFalse(rendered.contains("Bearer abcdef"), rendered);
        assertFalse(rendered.contains("tok-789"), rendered);
        assertFalse(rendered.contains("4111111111111111"), rendered);
        assertFalse(rendered.contains("hidden"), rendered);
        assertFalse(rendered.contains("123-45-6789"), rendered);
    }

    @Test
    @DisplayName("Sensitive bean fields are masked, ordinary fields preserved")
    void sensitiveBeanFieldsAreMasked() {
        Credentials credentials = new Credentials("alice", "bean-password-value", "bean-token-value");

        String rendered = aspect.argsToSimpleString(new Object[]{credentials});

        assertTrue(rendered.contains("username=alice"), rendered);
        assertTrue(rendered.contains("***"), rendered);
        assertFalse(rendered.contains("bean-password-value"), rendered);
        assertFalse(rendered.contains("bean-token-value"), rendered);
    }

    @Test
    @DisplayName("Large strings are truncated with a length marker")
    void largeStringIsTruncated() {
        String huge = "a".repeat(10_000);

        String rendered = aspect.argsToSimpleString(new Object[]{huge});

        assertTrue(rendered.contains("truncated"), rendered);
        assertTrue(rendered.contains("total 10000 chars"), rendered);
        assertTrue(rendered.length() < huge.length(), "Rendered log must be shorter than the payload");
    }

    @Test
    @DisplayName("Byte arrays are summarised by size, not content")
    void byteArrayIsSummarised() {
        String rendered = aspect.argsToSimpleString(new Object[]{new byte[5000]});

        assertEquals("[byte[5000]]", rendered);
    }

    @Test
    @DisplayName("Streams are summarised by type")
    void streamsAreSummarised() {
        String rendered = aspect.argsToSimpleString(new Object[]{
                new ByteArrayInputStream(new byte[]{1, 2, 3}),
                new ByteArrayOutputStream()
        });

        assertEquals("[InputStream, OutputStream]", rendered);
    }

    @Test
    @DisplayName("MultipartFile is summarised by name and size")
    void multipartFileIsSummarised() {
        MockMultipartFile file = new MockMultipartFile("file", "data.json", "application/json", new byte[1234]);

        String rendered = aspect.argsToSimpleString(new Object[]{file});

        assertTrue(rendered.contains("MultipartFile[name=data.json, size=1234]"), rendered);
    }

    @Test
    @DisplayName("Servlet request/response are summarised without bodies")
    void servletTypesAreSummarised() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/ingest/json");
        request.setContent("{\"password\":\"leak-me\"}".getBytes());
        MockHttpServletResponse response = new MockHttpServletResponse();

        String rendered = aspect.argsToSimpleString(new Object[]{request, response});

        assertTrue(rendered.contains("HttpServletRequest[method=POST, uri=/api/v1/ingest/json]"), rendered);
        assertTrue(rendered.contains("HttpServletResponse[status=200]"), rendered);
        assertFalse(rendered.contains("leak-me"), rendered);
    }

    @Test
    @DisplayName("Huge collections are capped and annotated with their total size")
    void hugeCollectionIsCapped() {
        List<Integer> values = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            values.add(i);
        }

        String rendered = aspect.argsToSimpleString(new Object[]{values});

        assertTrue(rendered.contains("1000 items"), rendered);
        assertTrue(rendered.length() < 500, "Rendered collection must be bounded, was " + rendered.length());
    }

    @Test
    @DisplayName("Null args and primitives remain readable")
    void nullAndPrimitivesAreReadable() {
        assertEquals("[null, 42, true, x]", aspect.argsToSimpleString(new Object[]{null, 42, true, 'x'}));
        assertEquals("[]", aspect.argsToSimpleString(new Object[0]));
        assertEquals("[]", aspect.argsToSimpleString(null));
    }

    @Test
    @DisplayName("Final rendered string is hard-truncated")
    void finalStringIsHardTruncated() {
        Object[] args = new Object[100];
        for (int i = 0; i < args.length; i++) {
            args[i] = "x".repeat(200);
        }

        String rendered = aspect.argsToSimpleString(args);

        assertTrue(rendered.length() <= LoggingAspect.MAX_LOG_LENGTH + "...(truncated)".length(),
                "Final rendered string must be bounded");
        assertTrue(rendered.endsWith("...(truncated)"), rendered);
    }

    static class Credentials {
        private final String username;
        private final String password;
        private final String token;

        Credentials(String username, String password, String token) {
            this.username = username;
            this.password = password;
            this.token = token;
        }

        public String getUsername() {
            return username;
        }

        public String getPassword() {
            return password;
        }

        public String getToken() {
            return token;
        }
    }
}
