package com.dataops.platform.api.filter;

import com.dataops.platform.common.context.LineageContext;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("CorrelationIdFilter")
class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @AfterEach
    void cleanUp() {
        LineageContext.clear();
    }

    @Test
    @DisplayName("Generates a correlation id when X-Request-ID is absent, exposes it during the request, and clears it")
    void generatesWhenAbsent() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/ingest/json");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> duringChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            duringChain.set(LineageContext.getCorrelationId());
            assertEquals(LineageContext.getCorrelationId(), MDC.get(CorrelationIdFilter.MDC_KEY));
        });

        String echoed = response.getHeader(CorrelationIdFilter.HEADER);
        assertNotNull(echoed, "response must echo the generated X-Request-ID");
        assertEquals(echoed, duringChain.get(), "the same id must be visible inside the request");
        assertNull(LineageContext.getCorrelationId(), "thread local must be cleared after the request");
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY), "MDC must be cleared after the request");
    }

    @Test
    @DisplayName("Preserves and echoes a caller-supplied X-Request-ID")
    void preservesProvidedHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/records");
        request.addHeader(CorrelationIdFilter.HEADER, "  caller-trace-42  ");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> duringChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) ->
                duringChain.set(LineageContext.getCorrelationId()));

        assertEquals("caller-trace-42", response.getHeader(CorrelationIdFilter.HEADER));
        assertEquals("caller-trace-42", duringChain.get());
    }

    @Test
    @DisplayName("Caps an oversized X-Request-ID at 64 characters")
    void capsLength() throws Exception {
        String oversized = "x".repeat(200);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/records");
        request.addHeader(CorrelationIdFilter.HEADER, oversized);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
        });

        String echoed = response.getHeader(CorrelationIdFilter.HEADER);
        assertNotNull(echoed);
        assertEquals(CorrelationIdFilter.MAX_LENGTH, echoed.length());
        assertEquals("x".repeat(CorrelationIdFilter.MAX_LENGTH), echoed);
    }

    @Test
    @DisplayName("Replaces a blank/control-only header with a generated UUID")
    void blankHeaderIsReplaced() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/records");
        request.addHeader(CorrelationIdFilter.HEADER, " \r\n\tt ");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
        });

        String echoed = response.getHeader(CorrelationIdFilter.HEADER);
        assertNotNull(echoed);
        assertEquals("t", echoed, "control characters and whitespace must be stripped");
    }

    @Test
    @DisplayName("Clears the thread local and MDC even when the downstream chain throws")
    void clearsOnFailure() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/ingest/json");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThrows(ServletException.class, () -> filter.doFilter(request, response, (req, res) -> {
            throw new ServletException("boom");
        }));

        assertNull(LineageContext.getCorrelationId());
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
    }
}
