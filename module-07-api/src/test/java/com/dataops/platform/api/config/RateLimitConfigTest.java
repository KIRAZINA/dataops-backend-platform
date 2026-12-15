package com.dataops.platform.api.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * RateLimitConfig integration test driving the real interceptor end-to-end.
 *
 * <p>Uses {@link MockMvc} with a stub {@code /api/v1/ping} controller so we can
 * dispatch 100+ requests quickly without depending on real network I/O.
 *
 * <p>The interceptor only trusts {@code X-Forwarded-For} when
 * {@code app.api.rate-limit.trust-forwarded-for=true}. These tests cover both
 * the secure default (header ignored) and the trusted-proxy configuration.
 */
@DisplayName("RateLimitConfig enforcement")
class RateLimitConfigTest {

    private static final String XFF = "X-Forwarded-For";

    private MockMvc mockMvc(boolean trustForwardedFor) {
        return MockMvcBuilders.standaloneSetup(new PingController())
                .addInterceptors(new RateLimitConfig.RateLimitInterceptor(trustForwardedFor))
                .build();
    }

    @Test
    @DisplayName("Single IP under 100 requests is allowed")
    void underLimitIsAllowed() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        for (int i = 0; i < 99; i++) {
            MvcResult res = mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.1"))
                    .andReturn();
            assertEquals(200, res.getResponse().getStatus(),
                    "Request " + (i + 1) + " should be allowed but got " + res.getResponse().getStatus());
        }
    }

    @Test
    @DisplayName("Single IP over 100 requests returns 429 with structured JSON body")
    void overLimitReturns429() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        // burn through 100 allowed
        for (int i = 0; i < 100; i++) {
            mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.2"))
                    .andReturn();
        }
        // 101st should be rate-limited
        MvcResult rejected = mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.2"))
                .andReturn();
        assertEquals(429, rejected.getResponse().getStatus(),
                "101st request from same IP should be rejected with 429");
        String body = rejected.getResponse().getContentAsString();
        assertNotNull(body);
        assertTrue(body.contains("Too Many Requests"),
                "429 body should mention Too Many Requests but was: " + body);
        assertTrue(body.contains("Rate limit exceeded"),
                "429 body should explain the cause but was: " + body);
    }

    @Test
    @DisplayName("Different IPs have independent rate-limit buckets")
    void differentIpsAreIndependent() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        // exhaust bucket for IP A
        for (int i = 0; i < 101; i++) {
            mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.3"))
                    .andReturn();
        }
        // IP B should still be unaffected
        for (int i = 0; i < 50; i++) {
            MvcResult res = mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.4"))
                    .andReturn();
            assertEquals(200, res.getResponse().getStatus(),
                    "Different IP should not be affected by another IP's bucket");
        }
    }

    @Test
    @DisplayName("Rate-limit response carries X-RateLimit-* headers on every response")
    void rateLimitHeadersAlwaysPresent() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        MvcResult res = mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.5"))
                .andReturn();
        assertEquals(200, res.getResponse().getStatus());
        assertNotNull(res.getResponse().getHeader("X-RateLimit-Limit"));
        assertNotNull(res.getResponse().getHeader("X-RateLimit-Remaining"));
        assertNotNull(res.getResponse().getHeader("X-RateLimit-Reset"));
        assertEquals("100", res.getResponse().getHeader("X-RateLimit-Limit"));
        assertEquals("99", res.getResponse().getHeader("X-RateLimit-Remaining"),
                "Remaining should drop by 1 per request");
    }

    @Test
    @DisplayName("Falls back to remoteAddr when X-Forwarded-For is absent")
    void fallsBackToRemoteAddr() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        // No X-Forwarded-For header set — remoteAddr defaults to "127.0.0.1" in MockMvc.
        // Two requests from the same remoteAddr share a bucket.
        MvcResult r1 = mockMvc.perform(get("/api/v1/ping")).andReturn();
        MvcResult r2 = mockMvc.perform(get("/api/v1/ping")).andReturn();
        assertEquals(200, r1.getResponse().getStatus());
        assertEquals(200, r2.getResponse().getStatus());
        assertEquals("98", r2.getResponse().getHeader("X-RateLimit-Remaining"),
                "Without XFF header, the interceptor must still count requests against a single bucket");
    }

    @Test
    @DisplayName("Default mode ignores X-Forwarded-For (spoofed headers share the remoteAddr bucket)")
    void defaultModeIgnoresForwardedFor() throws Exception {
        MockMvc mockMvc = mockMvc(false);
        // 100 requests, each with a *different* spoofed XFF value. If the header
        // were trusted these would map to 100 separate buckets and all succeed.
        for (int i = 0; i < 100; i++) {
            MvcResult res = mockMvc.perform(get("/api/v1/ping").header(XFF, "203.0.113." + (i % 250 + 1)))
                    .andReturn();
            assertEquals(200, res.getResponse().getStatus(),
                    "Request " + (i + 1) + " should be allowed");
        }
        // The 101st request, with yet another fresh spoofed IP, must still be
        // rejected because all requests share the MockMvc remoteAddr bucket.
        MvcResult rejected = mockMvc.perform(get("/api/v1/ping").header(XFF, "198.51.100.42"))
                .andReturn();
        assertEquals(429, rejected.getResponse().getStatus(),
                "X-Forwarded-For must be ignored when trust-forwarded-for is false");
    }

    @Test
    @DisplayName("Trusted-proxy mode uses the first valid IP from X-Forwarded-For")
    void trustedProxyUsesFirstValidIp() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        // Exhaust the bucket for 10.0.0.9 using a header whose first token is
        // invalid and whose second token is the real client IP.
        for (int i = 0; i < 101; i++) {
            mockMvc.perform(get("/api/v1/ping").header(XFF, "not-an-ip, 10.0.0.9")).andReturn();
        }
        MvcResult rejected = mockMvc.perform(get("/api/v1/ping").header(XFF, "not-an-ip, 10.0.0.9"))
                .andReturn();
        assertEquals(429, rejected.getResponse().getStatus(),
                "The first valid IP in X-Forwarded-For should identify the bucket");

        // A different valid IP is unaffected.
        MvcResult other = mockMvc.perform(get("/api/v1/ping").header(XFF, "10.0.0.10")).andReturn();
        assertEquals(200, other.getResponse().getStatus(),
                "A different client IP must have its own bucket");
    }

    @Test
    @DisplayName("Trusted-proxy mode rejects entirely invalid X-Forwarded-For and falls back to remoteAddr")
    void trustedProxyFallsBackWhenHeaderInvalid() throws Exception {
        MockMvc mockMvc = mockMvc(true);
        MvcResult r1 = mockMvc.perform(get("/api/v1/ping").header(XFF, "definitely-not-an-ip")).andReturn();
        MvcResult r2 = mockMvc.perform(get("/api/v1/ping").header(XFF, "also-not-an-ip")).andReturn();
        assertEquals(200, r1.getResponse().getStatus());
        assertEquals(200, r2.getResponse().getStatus());
        assertEquals("98", r2.getResponse().getHeader("X-RateLimit-Remaining"),
                "Invalid XFF entries must fall back to remoteAddr");
    }

    @RestController
    @RequestMapping("/api/v1")
    static class PingController {
        @GetMapping("/ping")
        public String ping() {
            return "pong";
        }
    }
}
