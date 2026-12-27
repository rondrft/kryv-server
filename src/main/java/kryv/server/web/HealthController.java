package kryv.server.web;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tells whoever runs the server whether it lives and whether it can work. Anybody can ask, so it says only
 * yes or no: not the version, nor what is wrong.
 */
@RestController
class HealthController {
    /** How long an answer about the database is valid, so that asking many times costs nothing. */
    private static final Duration FRESH = Duration.ofSeconds(2);

    /** Longer than a database that works needs, and shorter than what whoever asks waits. */
    private static final Duration PATIENCE = Duration.ofSeconds(3);

    private record Seen(boolean isReady, long at) {}

    private final JdbcTemplate db;
    private final AtomicReference<Seen> last = new AtomicReference<>();
    private final AtomicBoolean isAsking = new AtomicBoolean();
    private final AtomicBoolean isStopping = new AtomicBoolean();

    HealthController(DataSource source) {
        // Its own, because the limit of time is only for this question.
        this.db = new JdbcTemplate(source);
        this.db.setQueryTimeout(3);
    }

    /** From here on, what balances the load has to send the requests somewhere else. */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        isStopping.set(true);
    }

    @Open
    @GetMapping("/health/live")
    Map<String, String> live() {
        return Map.of("status", "ok");
    }

    @Open
    @GetMapping("/health/ready")
    ResponseEntity<Map<String, String>> ready() {
        return !isStopping.get() && isDatabaseThere()
                ? ResponseEntity.ok(Map.of("status", "ok"))
                : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "unavailable"));
    }

    private boolean isDatabaseThere() {
        Seen seen = last.get();
        boolean isFresh = seen != null && System.nanoTime() - seen.at() < FRESH.toNanos();
        // Only one asks at a time: the others repeat what is known instead of waiting for a connection.
        if (isFresh || !isAsking.compareAndSet(false, true)) {
            return seen != null && seen.isReady();
        }
        // A connection to a database that is gone is waited for longer than this.
        CompletableFuture<Boolean> answer = new CompletableFuture<>();
        Thread.startVirtualThread(() -> answer.complete(ask()));
        try {
            return answer.get(PATIENCE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            last.set(new Seen(false, System.nanoTime()));
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean ask() {
        boolean isReady = false;
        try {
            isReady = Integer.valueOf(1).equals(db.queryForObject("SELECT 1", Integer.class));
        } catch (DataAccessException | CannotCreateTransactionException e) {
            // It is not ready, and Hikari writes why.
        } finally {
            last.set(new Seen(isReady, System.nanoTime()));
            isAsking.set(false);
        }
        return isReady;
    }
}
