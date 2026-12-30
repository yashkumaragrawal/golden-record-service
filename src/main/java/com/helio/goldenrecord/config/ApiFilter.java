package com.helio.goldenrecord.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/** Authentication (closed by default) plus one structured log line per request. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger("access");
    private static final Set<String> PUBLIC =
            Set.of("/", "/health", "/health/liveness", "/health/readiness", "/favicon.ico");
    private static final long MAX_BODY_BYTES = 5_000_000;

    private final ApiKeys keys;

    public ApiFilter(ApiKeys keys) {
        this.keys = keys;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        String requestId = UUID.randomUUID().toString();
        MDC.put("request_id", requestId);
        res.setHeader("X-Request-Id", requestId);
        res.setHeader("Cache-Control", "no-store");
        boolean open = PUBLIC.contains(req.getRequestURI());
        Caller caller = open ? null : keys.find(req.getHeader("X-API-Key"));
        try {
            if (!open && caller == null) {
                reject(res, 401, "INVALID_API_KEY");
            } else if (req.getContentLengthLong() > MAX_BODY_BYTES) {
                reject(res, 413, "BODY_TOO_LARGE");
            } else if (req.getRequestURI().startsWith("/metrics") && caller.role() != Caller.Role.ADMIN) {
                reject(res, 403, "ADMIN_ROLE_REQUIRED");
            } else {
                req.setAttribute(Caller.ATTRIBUTE, caller);
                chain.doFilter(req, res);
            }
        } finally {
            if (!req.getRequestURI().startsWith("/health")) {
                // The route template only. The raw path or query could carry whatever a client typed.
                Object route = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                log.atInfo().addKeyValue("event", "http_request").addKeyValue("method", req.getMethod())
                        .addKeyValue("route", route == null ? "unmatched" : route.toString())
                        .addKeyValue("status", res.getStatus())
                        .addKeyValue("tenant", caller == null ? "none" : caller.tenant())
                        .addKeyValue("duration_ms", (System.nanoTime() - start) / 1_000_000).log("request");
            }
            MDC.clear();
        }
    }

    private static void reject(HttpServletResponse res, int status, String code) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + code + "\"}");
    }
}
