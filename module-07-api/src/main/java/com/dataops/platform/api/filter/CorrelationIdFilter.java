package com.dataops.platform.api.filter;

import com.dataops.platform.common.context.LineageContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Establishes the request-wide correlation id used by logs, persisted records,
 * the outbox, and Kafka headers.
 *
 * <p>Behaviour:
 * <ul>
 *   <li>Reads {@code X-Request-ID} when present, strips control characters,
 *       trims, and caps it at 64 characters.</li>
 *   <li>Generates a UUID when the header is missing or blank after sanitation.</li>
 *   <li>Binds the id through {@link LineageContext} (ThreadLocal + SLF4J MDC)
 *       and echoes it in the response's {@code X-Request-ID} header.</li>
 *   <li>Always clears the context in a {@code finally} block so pooled request
 *       threads never leak one request's id into another.</li>
 * </ul>
 *
 * <p>Registered with {@link Ordered#HIGHEST_PRECEDENCE} so the id exists before
 * authentication/rate-limiting reject a request and every error response still
 * carries the echo header.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-ID";
    public static final String MDC_KEY = LineageContext.MDC_KEY;

    /** Maximum accepted/echoed length, matching the persisted column width. */
    public static final int MAX_LENGTH = 64;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String correlationId = sanitize(request.getHeader(HEADER));
        if (correlationId == null) {
            correlationId = UUID.randomUUID().toString();
        }

        LineageContext.setCorrelationId(correlationId);
        response.setHeader(HEADER, correlationId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            LineageContext.clear();
        }
    }

    /**
     * Strips control characters (header injection defence), trims surrounding
     * whitespace, and truncates to {@link #MAX_LENGTH}. Returns {@code null}
     * when nothing usable remains.
     */
    static String sanitize(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder cleaned = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!Character.isISOControl(c)) {
                cleaned.append(c);
            }
        }
        String trimmed = cleaned.toString().trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > MAX_LENGTH ? trimmed.substring(0, MAX_LENGTH) : trimmed;
    }
}
