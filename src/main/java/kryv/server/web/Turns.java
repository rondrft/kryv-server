package kryv.server.web;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Limits how many synchronizations happen at once. They are large and wait for each other in the
 * database, so without this a single account could keep all the memory or all the connections. Whoever
 * waits here has neither.
 */
@Component
class Turns {
    private static final int EACH = 2;
    private static final int ALL = 64;

    /** Gives the turn back. */
    interface Turn extends AutoCloseable {
        @Override
        void close();
    }

    private static final class Line {
        private final Semaphore places = new Semaphore(EACH, true);
        private int users;
    }

    private final Duration patience;
    private final Semaphore all = new Semaphore(ALL, true);
    private final Map<UUID, Line> lines = new HashMap<>();

    Turns() {
        this(Duration.ofSeconds(20));
    }

    Turns(Duration patience) {
        this.patience = patience;
    }

    Turn take(UUID account) {
        Line line = join(account);
        try {
            acquire(line.places);
            try {
                acquire(all);
            } catch (ApiException e) {
                line.places.release();
                throw e;
            }
        } catch (ApiException e) {
            leave(account, line);
            throw e;
        }
        return () -> {
            all.release();
            line.places.release();
            leave(account, line);
        };
    }

    private Line join(UUID account) {
        synchronized (lines) {
            Line line = lines.computeIfAbsent(account, it -> new Line());
            line.users++;
            return line;
        }
    }

    private void leave(UUID account, Line line) {
        synchronized (lines) {
            line.users--;
            if (line.users == 0) {
                lines.remove(account);
            }
        }
    }

    private void acquire(Semaphore semaphore) {
        try {
            if (semaphore.tryAcquire(patience.toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "slow_down", Map.of("seconds", 5));
    }
}
