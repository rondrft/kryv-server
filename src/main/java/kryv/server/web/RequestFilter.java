package kryv.server.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import kryv.server.auth.Sessions;
import kryv.server.security.Secrets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Adds the security headers and reads the whole body before anything else looks at it, because the
 * signature covers it and because of its size limit. A large one is read only for somebody who has a
 * session, because reading it takes memory.
 */
@Component
// After the filter that reads the headers of a proxy, if there is one.
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class RequestFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(RequestFilter.class);
    private static final int SMALL = 16 * 1024;
    private static final int PUSH = 3 * 1024 * 1024;
    /** In total. The server only limits the wait for each part. */
    private static final Duration READING = Duration.ofSeconds(60);
    /** Bytes per second, after a start. The signature comes at the end, so until then it can be anybody. */
    private static final long SLOWEST = 16 * 1024;
    private static final Duration START = Duration.ofSeconds(8);

    private final RateLimiter limiter;
    private final Sessions sessions;
    private final Turns turns;
    private final Connections connections;

    RequestFilter(RateLimiter limiter, Sessions sessions, Turns turns, Connections connections) {
        this.connections = connections;
        this.limiter = limiter;
        this.sessions = sessions;
        this.turns = turns;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Permissions-Policy", "publickey-credentials-create=(self), publickey-credentials-get=(self)");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Strict-Transport-Security", "max-age=63072000; includeSubDomains");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");

        String address = request.getRemoteAddr();
        Connections.Place place = null;
        try {
            place = connections.take(address);
            limiter.check(RateLimiter.Kind.ANY, address);
            String path = request.getRequestURI();
            // The checks here look at the path as it is written, and the methods are found by what it means.
            if (path.indexOf('%') >= 0 || path.indexOf(';') >= 0) {
                throw ApiException.notFound();
            }
            if (path.startsWith("/v1/sync/")) {
                Turns.Turn turn = turns.take(account(request));
                try {
                    read(request, response, chain, path.endsWith("/push") ? PUSH : SMALL);
                } finally {
                    turn.close();
                }
            } else {
                read(request, response, chain, SMALL);
            }
        } catch (ApiException e) {
            refuse(response, e);
        } finally {
            if (place != null) {
                place.close();
            }
        }
    }

    /**
     * Whose the token seems to be. The signature is checked later, because it covers the body.
     *
     * <p>Nothing else handles a failure of the database here. It must not look like a session that ended, because
     * the client would forget its own.
     */
    private UUID account(HttpServletRequest request) {
        try {
            return find(request);
        } catch (DataAccessException e) {
            LOG.error("Unexpected {} looking for a session", e.getClass().getName());
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "internal");
        }
    }

    private UUID find(HttpServletRequest request) {
        String header = Optional.ofNullable(request.getHeader("Authorization")).orElse("");
        Sessions.Found found = Optional.of(header)
                .filter(it -> it.startsWith("Bearer "))
                .map(it -> it.substring("Bearer ".length()))
                .filter(it -> Secrets.decode(it).isPresent())
                .flatMap(sessions::findByAccess)
                .orElseThrow(ApiException::session);
        if (found.isDeviceRevoked()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "revoked");
        }
        if (found.isRevoked() || found.isExpired()) {
            throw ApiException.session();
        }
        return found.account();
    }

    private static void read(HttpServletRequest request, HttpServletResponse response, FilterChain chain, int limit)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > limit) {
            throw tooLarge();
        }
        // Tomcat reads these forms itself, with its own limit, and nobody signs them. It does not read
        // the ones of other methods.
        String type = request.getContentType();
        if ("POST".equals(request.getMethod())
                && type != null
                && type.startsWith("application/x-www-form-urlencoded")) {
            chain.doFilter(request, response);
            return;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long start = System.nanoTime();
        ServletInputStream input = request.getInputStream();
        for (int count = input.read(buffer); count >= 0; count = input.read(buffer)) {
            body.write(buffer, 0, count);
            if (body.size() > limit) {
                throw tooLarge();
            }
            Duration taken = Duration.ofNanos(System.nanoTime() - start);
            Duration allowed = START.plus(Duration.ofMillis(body.size() * 1000L / SLOWEST));
            if (taken.compareTo(allowed) > 0 || taken.compareTo(READING) > 0) {
                throw new ApiException(HttpStatus.REQUEST_TIMEOUT, "slow");
            }
        }
        chain.doFilter(new ReadRequest(request, body.toByteArray()), response);
    }

    private static ApiException tooLarge() {
        return new ApiException(HttpStatus.CONTENT_TOO_LARGE, "too_large");
    }

    private static void refuse(HttpServletResponse response, ApiException error) throws IOException {
        response.setStatus(error.status().value());
        response.setContentType("application/json");
        // The rest of the body was not read.
        response.setHeader("Connection", "close");
        Object seconds = error.details().get("seconds");
        if (seconds != null) {
            response.setHeader("Retry-After", seconds.toString());
        }
        // Only numbers and fixed codes get here.
        String more = seconds == null ? "" : ",\"seconds\":" + seconds;
        String text = "{\"error\":\"" + error.code() + "\"" + more + "}";
        response.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
    }

    /** A request whose body was already read. */
    static final class ReadRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private ReadRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        byte[] body() {
            return body.clone();
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) {
                    return input.read(buffer, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }
            };
        }
    }
}
