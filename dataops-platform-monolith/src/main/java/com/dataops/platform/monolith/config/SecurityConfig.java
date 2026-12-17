package com.dataops.platform.monolith.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Authentication and role-based authorization for the platform API.
 *
 * <h3>API keys -&gt; roles</h3>
 * Three optional keys can be configured:
 * <ul>
 *   <li>{@code app.security.api-key} ({@code API_KEY}) -&gt; {@code ROLE_PLATFORM_ADMIN}
 *       (full access; this is the original single-key behaviour and remains the
 *       only key required to boot the application);</li>
 *   <li>{@code app.security.writer-api-key} ({@code WRITER_API_KEY}) -&gt;
 *       {@code ROLE_INGEST_WRITER} (ingest only);</li>
 *   <li>{@code app.security.reader-api-key} ({@code READER_API_KEY}) -&gt;
 *       {@code ROLE_DATA_READER} (read/query/export only).</li>
 * </ul>
 *
 * <p>Keys are compared in constant time and accepted only via the
 * {@code X-API-Key} header. A blank/unknown key, or the placeholder
 * {@code change-me}, is rejected with {@code 401}. Requests authenticated with
 * a key whose role is insufficient for the target route are rejected with a
 * JSON {@code 403} envelope by the configured {@code AccessDeniedHandler}.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    static final String ROLE_PLATFORM_ADMIN = "ROLE_PLATFORM_ADMIN";
    static final String ROLE_INGEST_WRITER = "ROLE_INGEST_WRITER";
    static final String ROLE_DATA_READER = "ROLE_DATA_READER";

    /**
     * Profiles in which a missing/blank API key is permitted (e.g. local developer startup).
     * In any other profile, the application fails fast at startup with a clear error.
     */
    private static final Set<String> RELAXED_PROFILES = new HashSet<>(Arrays.asList("dev", "local", "test"));

    @Value("${app.security.api-key:}")
    private String apiKey;

    @Value("${app.security.writer-api-key:}")
    private String writerApiKey;

    @Value("${app.security.reader-api-key:}")
    private String readerApiKey;

    private final Environment environment;

    public SecurityConfig(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void validateApiKey() {
        boolean relaxed = Arrays.stream(environment.getActiveProfiles())
                .anyMatch(RELAXED_PROFILES::contains);
        if (apiKey == null || apiKey.isBlank()) {
            if (relaxed) {
                return;
            }
            throw new IllegalStateException(
                    "app.security.api-key is not configured. Set the API_KEY environment variable "
                            + "(or app.security.api-key property) before starting the application in a non-dev profile.");
        }
        if ("change-me".equals(apiKey)) {
            throw new IllegalStateException(
                    "app.security.api-key is set to the insecure default value 'change-me'. "
                            + "Configure a real API key via the API_KEY environment variable.");
        }
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        // Operational / documentation endpoints stay public.
                        .requestMatchers(
                                new AntPathRequestMatcher("/actuator/health"),
                                new AntPathRequestMatcher("/actuator/info"),
                                new AntPathRequestMatcher("/actuator/prometheus"),
                                new AntPathRequestMatcher("/swagger-ui/**"),
                                new AntPathRequestMatcher("/swagger-ui.html"),
                                new AntPathRequestMatcher("/v3/api-docs/**")).permitAll()

                        // Writers (and admins) may ingest.
                        .requestMatchers(new AntPathRequestMatcher("/api/v1/ingest/**", "POST"))
                        .hasAnyRole("INGEST_WRITER", "PLATFORM_ADMIN")

                        // Readers (and admins) may browse records, analytics,
                        // exports and the schema registry.
                        .requestMatchers(
                                new AntPathRequestMatcher("/api/v1/records/**", "GET"),
                                new AntPathRequestMatcher("/api/v1/analytics/**", "GET"),
                                new AntPathRequestMatcher("/api/v1/storage/export/**", "GET"),
                                new AntPathRequestMatcher("/api/v1/schemas/**", "GET"))
                        .hasAnyRole("DATA_READER", "PLATFORM_ADMIN")

                        // Everything else under /api/** (outbox, quarantine,
                        // schema writes, record deletion, ...) is admin-only.
                        .requestMatchers(new AntPathRequestMatcher("/api/**"))
                        .hasRole("PLATFORM_ADMIN")

                        .anyRequest().permitAll()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                writeError(response, HttpStatus.UNAUTHORIZED, "Unauthorized",
                                        "Authentication required"))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeError(response, HttpStatus.FORBIDDEN, "Forbidden",
                                        "Access denied: the supplied API key does not grant access to this resource")))
                .addFilterBefore(new ApiKeyAuthFilter(apiKey, writerApiKey, readerApiKey),
                        UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * Writes the platform's uniform JSON error envelope from the security
     * filter chain (the {@code @RestControllerAdvice} handlers are not reached
     * for authorization failures, which happen before controller dispatch).
     */
    static void writeError(HttpServletResponse response, HttpStatus status,
                           String error, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"status\":" + status.value()
                + ",\"error\":\"" + error + "\""
                + ",\"message\":\"" + message + "\"}");
    }

    /**
     * Authenticates {@code X-API-Key} requests and attaches the matching role.
     */
    static class ApiKeyAuthFilter extends OncePerRequestFilter {

        private static final String API_KEY_HEADER = "X-API-Key";
        private static final String INSECURE_PLACEHOLDER = "change-me";

        private final String adminKey;
        private final String writerKey;
        private final String readerKey;

        ApiKeyAuthFilter(String adminKey, String writerKey, String readerKey) {
            this.adminKey = adminKey;
            this.writerKey = writerKey;
            this.readerKey = readerKey;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                throws ServletException, IOException {
            if (!request.getRequestURI().startsWith("/api/")) {
                filterChain.doFilter(request, response);
                return;
            }

            // API keys are accepted ONLY via the X-API-Key header. Reading them
            // from a query parameter (e.g. ?apiKey=) would leak the credential
            // into access logs, proxy logs, and browser history.
            String token = request.getHeader(API_KEY_HEADER);
            String role = resolveRole(token);

            if (role == null) {
                writeError(response, HttpStatus.UNAUTHORIZED, "Unauthorized", "Invalid API key");
                return;
            }

            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            role, null, List.of(new SimpleGrantedAuthority(role)))
            );
            filterChain.doFilter(request, response);
        }

        /**
         * Maps a presented key to its role, or {@code null} when the key is
         * blank, unknown, or one of the insecure placeholders. Admin is checked
         * first so a deployment that (mis)configures the same secret for two
         * roles still grants the strongest one.
         */
        private String resolveRole(String token) {
            if (token == null || token.isBlank() || INSECURE_PLACEHOLDER.equals(token)) {
                return null;
            }
            if (matches(adminKey, token)) {
                return ROLE_PLATFORM_ADMIN;
            }
            if (matches(writerKey, token)) {
                return ROLE_INGEST_WRITER;
            }
            if (matches(readerKey, token)) {
                return ROLE_DATA_READER;
            }
            return null;
        }

        private static boolean matches(String configuredKey, String token) {
            return configuredKey != null
                    && !configuredKey.isBlank()
                    && !INSECURE_PLACEHOLDER.equals(configuredKey)
                    && constantTimeEquals(configuredKey, token);
        }

        /**
         * Compares two secrets in constant time to avoid leaking information
         * about the expected key through response-timing differences.
         */
        private static boolean constantTimeEquals(String expected, String actual) {
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    actual.getBytes(StandardCharsets.UTF_8));
        }
    }
}
