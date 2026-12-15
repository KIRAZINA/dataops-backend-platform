package com.dataops.platform.api.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

@Configuration
public class RateLimitConfig implements WebMvcConfigurer {

    /**
     * Whether the client IP may be taken from the {@code X-Forwarded-For}
     * header. Only enable this when the application is deployed behind a
     * trusted reverse proxy that overwrites/sanitises the header. When false
     * (the default) the header is ignored entirely, because a client can
     * spoof it to obtain a fresh rate-limit bucket per request.
     */
    @Value("${app.api.rate-limit.trust-forwarded-for:false}")
    private boolean trustForwardedFor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RateLimitInterceptor(trustForwardedFor))
                .addPathPatterns("/api/**");
    }

    static class RateLimitInterceptor implements HandlerInterceptor {

        private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3}\\.){3}\\d{1,3}$");
        private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:.]+$");

        private final boolean trustForwardedFor;

        private final com.github.benmanes.caffeine.cache.Cache<String, AtomicInteger> rateLimitCache =
                Caffeine.newBuilder()
                        .expireAfterWrite(1, TimeUnit.MINUTES)
                        // Hard cap so IP spoofing / DDoS traffic cannot grow the
                        // cache without bound. 100k entries is far above any real
                        // client population while remaining a few MB at most.
                        .maximumSize(100_000)
                        .build();

        RateLimitInterceptor(boolean trustForwardedFor) {
            this.trustForwardedFor = trustForwardedFor;
        }

        @Override
        public boolean preHandle(HttpServletRequest request,
                                 HttpServletResponse response,
                                 Object handler) throws IOException {

            String clientIp = getClientIp(request);
            AtomicInteger counter = rateLimitCache.get(clientIp, k -> new AtomicInteger(0));
            int current = counter.incrementAndGet();

            response.setHeader("X-RateLimit-Limit", "100");
            response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, 100 - current)));
            response.setHeader("X-RateLimit-Reset", String.valueOf(Instant.now().plusSeconds(60).getEpochSecond()));

            if (current > 100) {
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value()); // 429
                response.setContentType("application/json");
                response.getWriter().write(
                        "{\"error\":\"Too Many Requests\",\"message\":\"Rate limit exceeded. Try again in 60 seconds.\"}"
                );
                return false;
            }

            return true;
        }

        private String getClientIp(HttpServletRequest request) {
            if (trustForwardedFor) {
                String xff = request.getHeader("X-Forwarded-For");
                if (xff != null && !xff.isBlank()) {
                    for (String candidate : xff.split(",")) {
                        String trimmed = candidate.trim();
                        if (isValidIp(trimmed)) {
                            return trimmed;
                        }
                    }
                }
            }
            return request.getRemoteAddr();
        }

        /**
         * Syntactic IP validation only — deliberately avoids DNS resolution so
         * a hostile header cannot trigger outbound lookups or introduce latency.
         */
        private static boolean isValidIp(String candidate) {
            if (candidate == null || candidate.isBlank()) {
                return false;
            }
            if (IPV4.matcher(candidate).matches()) {
                for (String part : candidate.split("\\.")) {
                    int value = Integer.parseInt(part);
                    if (value < 0 || value > 255) {
                        return false;
                    }
                }
                return true;
            }
            return candidate.indexOf(':') >= 0 && IPV6.matcher(candidate).matches();
        }
    }
}
