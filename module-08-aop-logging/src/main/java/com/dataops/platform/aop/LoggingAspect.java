package com.dataops.platform.aop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Aspect
@Component
@Slf4j
@RequiredArgsConstructor
public class LoggingAspect {

    /** Longest string value emitted verbatim before it is truncated. */
    static final int MAX_STRING_LENGTH = 256;
    /** Maximum number of collection/array elements rendered. */
    static final int MAX_COLLECTION_ITEMS = 10;
    /** Maximum number of map entries / bean fields rendered. */
    static final int MAX_MAP_ENTRIES = 20;
    /** Maximum recursion depth before values are reduced to a type summary. */
    static final int MAX_DEPTH = 3;
    /** Hard cap on the final rendered argument string. */
    static final int MAX_LOG_LENGTH = 4000;

    private static final String MASK = "***";

    /**
     * Normalised (lower-case, alphanumerics only) key fragments that identify
     * sensitive values. Normalising means {@code apiKey}, {@code api_key}, and
     * {@code API-KEY} all match the same token.
     */
    private static final Set<String> SENSITIVE_KEY_TOKENS = Set.of(
            "password", "secret", "token", "apikey", "authorization", "ssn", "creditcard");

    private final ObjectMapper mapper = new ObjectMapper();

    @Pointcut("within(@org.springframework.web.bind.annotation.RestController *)")
    public void controller() {}

    @Pointcut("execution(* com.dataops.platform..service..*(..))")
    public void serviceLayer() {}

    @Around("controller() || serviceLayer()")
    public Object logAround(ProceedingJoinPoint pjp) throws Throwable {
        String method = pjp.getSignature().toShortString();


        log.info("→ {} | args: {}", method, argsToSimpleString(pjp.getArgs()));

        long start = System.nanoTime();
        try {
            Object result = pjp.proceed();
            long durationMs = (System.nanoTime() - start) / 1_000_000;

            log.info("← {} | duration: {} ms", method, durationMs);
            return result;
        } catch (Throwable ex) {
            long durationMs = (System.nanoTime() - start) / 1_000_000;
            log.error("✘ {} | failed after {} ms | {}", method, durationMs, ex.toString());
            throw ex;
        }
    }

    @AfterThrowing(pointcut = "controller() || serviceLayer()", throwing = "ex")
    public void logAfterThrowing(JoinPoint jp, Throwable ex) {
        log.error("✘ {} threw {}", jp.getSignature().toShortString(), ex.toString(), ex);
    }

    /**
     * Renders method arguments for logging without dumping unbounded payloads
     * or leaking credentials. Large/binary/stream/servlet types are reduced to
     * a type-and-size summary, maps/beans have sensitive values masked, and the
     * final string is hard-truncated.
     *
     * <p>Package-private so it can be unit-tested directly.
     */
    String argsToSimpleString(Object[] args) {
        if (args == null || args.length == 0) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(", ");
            appendSummarized(sb, args[i], 0);
        }
        sb.append("]");
        return truncate(sb.toString());
    }

    private void appendSummarized(StringBuilder sb, Object value, int depth) {
        if (value == null) {
            sb.append("null");
            return;
        }
        if (value instanceof CharSequence text) {
            appendString(sb, text.toString());
            return;
        }
        if (value instanceof byte[] bytes) {
            sb.append("byte[").append(bytes.length).append(']');
            return;
        }
        if (value instanceof MultipartFile file) {
            sb.append("MultipartFile[name=").append(file.getOriginalFilename())
                    .append(", size=").append(file.getSize()).append(']');
            return;
        }
        if (value instanceof InputStream) {
            sb.append("InputStream");
            return;
        }
        if (value instanceof OutputStream) {
            sb.append("OutputStream");
            return;
        }
        if (value instanceof HttpServletRequest request) {
            sb.append("HttpServletRequest[method=").append(request.getMethod())
                    .append(", uri=").append(request.getRequestURI()).append(']');
            return;
        }
        if (value instanceof HttpServletResponse response) {
            sb.append("HttpServletResponse[status=").append(response.getStatus()).append(']');
            return;
        }
        if (value instanceof Map<?, ?> map) {
            appendMap(sb, map, depth);
            return;
        }
        if (value instanceof Collection<?> collection) {
            appendCollection(sb, collection, depth);
            return;
        }
        if (value.getClass().isArray()) {
            appendArray(sb, value, depth);
            return;
        }
        if (value instanceof Number || value instanceof Boolean
                || value instanceof Character || value instanceof Enum<?>) {
            sb.append(value);
            return;
        }
        appendBean(sb, value, depth);
    }

    private void appendString(StringBuilder sb, String value) {
        if (value.length() > MAX_STRING_LENGTH) {
            sb.append(value, 0, MAX_STRING_LENGTH)
                    .append("...(truncated, total ").append(value.length()).append(" chars)");
        } else {
            sb.append(value);
        }
    }

    private void appendMap(StringBuilder sb, Map<?, ?> map, int depth) {
        sb.append('{');
        int rendered = 0;
        Iterator<? extends Map.Entry<?, ?>> it = map.entrySet().iterator();
        while (it.hasNext() && rendered < MAX_MAP_ENTRIES) {
            Map.Entry<?, ?> entry = it.next();
            if (rendered > 0) sb.append(", ");
            String key = String.valueOf(entry.getKey());
            sb.append(key).append('=');
            if (isSensitiveKey(key)) {
                sb.append('"').append(MASK).append('"');
            } else {
                appendSummarized(sb, entry.getValue(), depth + 1);
            }
            rendered++;
        }
        if (it.hasNext()) {
            sb.append(", ...(").append(map.size()).append(" entries)");
        }
        sb.append('}');
    }

    private void appendCollection(StringBuilder sb, Collection<?> collection, int depth) {
        sb.append('[');
        int rendered = 0;
        Iterator<?> it = collection.iterator();
        while (it.hasNext() && rendered < MAX_COLLECTION_ITEMS) {
            if (rendered > 0) sb.append(", ");
            appendSummarized(sb, it.next(), depth + 1);
            rendered++;
        }
        if (it.hasNext()) {
            sb.append(", ...(").append(collection.size()).append(" items)");
        }
        sb.append(']');
    }

    private void appendArray(StringBuilder sb, Object array, int depth) {
        int length = Array.getLength(array);
        sb.append('[');
        int rendered = 0;
        while (rendered < length && rendered < MAX_COLLECTION_ITEMS) {
            if (rendered > 0) sb.append(", ");
            appendSummarized(sb, Array.get(array, rendered), depth + 1);
            rendered++;
        }
        if (length > rendered) {
            sb.append(", ...(").append(length).append(" items)");
        }
        sb.append(']');
    }

    private void appendBean(StringBuilder sb, Object bean, int depth) {
        if (depth > MAX_DEPTH) {
            sb.append(bean.getClass().getSimpleName());
            return;
        }
        try {
            JsonNode node = mapper.valueToTree(bean);
            appendNode(sb, node, depth);
        } catch (RuntimeException e) {
            // Cycles, unsupported types, or an over-large object graph: fall
            // back to a safe identity summary rather than risk OOM/log flooding.
            sb.append(bean.getClass().getSimpleName())
                    .append('@').append(Integer.toHexString(System.identityHashCode(bean)));
        }
    }

    private void appendNode(StringBuilder sb, JsonNode node, int depth) {
        if (node == null || node.isNull()) {
            sb.append("null");
            return;
        }
        if (node.isTextual()) {
            appendString(sb, node.asText());
            return;
        }
        if (node.isNumber() || node.isBoolean()) {
            sb.append(node.asText());
            return;
        }
        if (node.isBinary()) {
            try {
                sb.append("byte[").append(node.binaryValue().length).append(']');
            } catch (java.io.IOException e) {
                sb.append("byte[]");
            }
            return;
        }
        if (depth > MAX_DEPTH) {
            sb.append(node.getNodeType());
            return;
        }
        if (node.isObject()) {
            sb.append('{');
            int rendered = 0;
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext() && rendered < MAX_MAP_ENTRIES) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (rendered > 0) sb.append(", ");
                sb.append(field.getKey()).append('=');
                if (isSensitiveKey(field.getKey())) {
                    sb.append('"').append(MASK).append('"');
                } else {
                    appendNode(sb, field.getValue(), depth + 1);
                }
                rendered++;
            }
            if (fields.hasNext()) {
                sb.append(", ...(").append(node.size()).append(" fields)");
            }
            sb.append('}');
            return;
        }
        if (node.isArray()) {
            sb.append('[');
            int rendered = 0;
            while (rendered < node.size() && rendered < MAX_COLLECTION_ITEMS) {
                if (rendered > 0) sb.append(", ");
                appendNode(sb, node.get(rendered), depth + 1);
                rendered++;
            }
            if (node.size() > rendered) {
                sb.append(", ...(").append(node.size()).append(" items)");
            }
            sb.append(']');
            return;
        }
        sb.append(node.toString());
    }

    /**
     * True when a map key or bean field name looks sensitive. Matching is
     * case-insensitive and ignores separators, so {@code api_key},
     * {@code apiKey}, and {@code API-KEY} are equivalent.
     */
    static boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        for (String token : SENSITIVE_KEY_TOKENS) {
            if (normalized.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String value) {
        if (value.length() <= MAX_LOG_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_LOG_LENGTH) + "...(truncated)";
    }
}
