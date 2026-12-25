package kryv.server.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import kryv.server.security.Secrets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Gives each request an id, which the answer and every line of the log have, and writes one line for each.
 * The line has the pattern of the method that answered and never the path as it was sent, its query, an
 * address or an account: a path can have an id, and a query a code.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class RequestLog extends OncePerRequestFilter {
    static final String HEADER = "Kryv-Request";
    private static final Logger LOG = LoggerFactory.getLogger(RequestLog.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Always our own. One that came from outside could have anything in it.
        String id = Secrets.encode(Secrets.random(12));
        response.setHeader(HEADER, id);
        MDC.put("request", id);
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            // Probes come every few seconds and say nothing.
            if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern)) {
                write(request, "none", response.getStatus(), start);
            } else if (!pattern.startsWith("/health/")) {
                write(request, pattern, response.getStatus(), start);
            }
            MDC.remove("request");
        }
    }

    private static void write(HttpServletRequest request, String pattern, int status, long start) {
        LOG.atInfo()
                .addKeyValue("method", method(request.getMethod()))
                .addKeyValue("route", pattern)
                .addKeyValue("status", status)
                .addKeyValue("ms", (System.nanoTime() - start) / 1_000_000)
                .log("request");
    }

    /** Whoever asks can invent a method too. */
    private static String method(String text) {
        return switch (text) {
            case "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS" -> text;
            default -> "other";
        };
    }
}
