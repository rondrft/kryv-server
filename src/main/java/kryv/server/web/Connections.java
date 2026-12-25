package kryv.server.web;

import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Limits how many requests of one network are being answered at once. The limit of each minute does not stop
 * somebody who opens a few hundred and sends each one slowly.
 */
@Component
class Connections {
    private static final int EACH = 64;

    /** Gives the place back. */
    interface Place extends AutoCloseable {
        @Override
        void close();
    }

    private final int most;
    private final Map<String, Integer> open = new HashMap<>();

    Connections() {
        this(EACH);
    }

    Connections(int most) {
        this.most = most;
    }

    /** Never waits: whoever has this many open can retry. */
    Place take(String address) {
        String network = RateLimiter.network(address);
        synchronized (open) {
            int now = open.getOrDefault(network, 0);
            if (now >= most) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "slow_down", Map.of("seconds", 1));
            }
            open.put(network, now + 1);
        }
        return () -> {
            synchronized (open) {
                open.computeIfPresent(network, (who, count) -> count > 1 ? count - 1 : null);
            }
        };
    }

    /** How many networks are remembered, which has to go back to none. */
    int networks() {
        synchronized (open) {
            return open.size();
        }
    }
}
