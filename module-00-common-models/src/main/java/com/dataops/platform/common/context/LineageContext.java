package com.dataops.platform.common.context;

import org.slf4j.MDC;

/**
 * Request-scoped holder for the end-to-end correlation id.
 *
 * <p>The value is stored in a {@link ThreadLocal} (for synchronous code that
 * needs to read it without touching the servlet API) and mirrored into the
 * SLF4J {@link MDC} under the key {@value #MDC_KEY}, so every log line emitted
 * while the request is being served carries the correlation id automatically.
 *
 * <p>{@link #clear()} must always be called at the end of the request (see
 * {@code CorrelationIdFilter}'s {@code finally} block). Thread pools reuse
 * threads, so a leaked value would silently attach one request's id to an
 * unrelated later request.
 */
public final class LineageContext {

    /** MDC key used for log correlation. */
    public static final String MDC_KEY = "correlationId";

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private LineageContext() {
    }

    /**
     * @return the correlation id bound to the current thread, or {@code null}
     *         when the thread is not serving a correlated request.
     */
    public static String getCorrelationId() {
        return CURRENT.get();
    }

    /**
     * Bind a correlation id to the current thread and the SLF4J MDC.
     *
     * <p>A {@code null} or blank value clears both stores rather than binding
     * an empty string.
     */
    public static void setCorrelationId(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            clear();
            return;
        }
        CURRENT.set(correlationId);
        MDC.put(MDC_KEY, correlationId);
    }

    /**
     * Remove the correlation id from both the thread local and the MDC.
     */
    public static void clear() {
        CURRENT.remove();
        MDC.remove(MDC_KEY);
    }
}
