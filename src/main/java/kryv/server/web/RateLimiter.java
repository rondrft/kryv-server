package kryv.server.web;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import kryv.server.Settings;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Counts requests in memory, which is enough for one instance. With several, each one allows as much,
 * so the proxy has to limit too.
 */
@Component
public class RateLimiter {
    /** What is limited, with the requests per minute. */
    public enum Kind {
        /** By address: opening a sign-in, exchanging a code, renewing a session. */
        SIGN_IN(30),
        /** By address: recovery codes, which are the only thing that somebody could try to guess. */
        RECOVERY(5),
        /** By address, before knowing who asks. */
        ANY(600),
        /** By device. */
        DEVICE(300),
        /** By device. */
        PUSH(60),
        /** By device: replacing the wrapped keys, which is recorded each time. */
        KEYS(10),
        /** By device: refusals that are recorded. */
        REFUSAL(5);

        private final int perMinute;

        Kind(int perMinute) {
            this.perMinute = perMinute;
        }
    }

    private record Key(Kind kind, String who) {}

    private record Bucket(double tokens, long at) {}

    private static final int MOST = 100_000;
    /** How many networks a range of 48 bits counts as. Anybody can have one. */
    private static final int RANGE = 10;

    private final Clock clock;
    private final int factor;

    // The oldest goes first when there are too many, so nobody can fill the memory.
    private final Map<Key, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Key, Bucket> eldest) {
            return size() > MOST;
        }
    };

    RateLimiter(Clock clock, Settings settings) {
        this.clock = clock;
        this.factor = settings.rateLimitFactor();
    }

    /**
     * Whoever has one IPv6 address has at least 2^64, so they count as one. Devices have an id, which
     * has no colon.
     */
    static String network(String who) {
        if (who.indexOf(':') < 0) {
            return who;
        }
        try {
            // With a colon it can only be an address, so this never asks for a name.
            InetAddress address = InetAddress.getByName(who);
            return address instanceof Inet6Address
                    ? HexFormat.of().formatHex(Arrays.copyOf(address.getAddress(), 8)) + "/64"
                    : address.getHostAddress();
        } catch (UnknownHostException e) {
            return who;
        }
    }

    /** Counts one request, or refuses it. */
    public void check(Kind kind, String who) {
        String network = network(who);
        if (network.endsWith("/64")) {
            count(kind, network.substring(0, 12) + "/48", RANGE);
        }
        count(kind, network, 1);
    }

    private void count(Kind kind, String who, int times) {
        double most = (double) kind.perMinute * factor * times;
        long now = clock.millis();
        synchronized (buckets) {
            Key key = new Key(kind, who);
            Bucket last = buckets.getOrDefault(key, new Bucket(most, now));
            double tokens = Math.min(most, last.tokens() + Math.max(0, now - last.at()) * most / 60_000);
            boolean isAllowed = tokens >= 1;
            buckets.put(key, new Bucket(isAllowed ? tokens - 1 : tokens, now));
            if (!isAllowed) {
                long seconds = (long) Math.ceil((1 - tokens) * 60 / most);
                throw new ApiException(
                        HttpStatus.TOO_MANY_REQUESTS, "slow_down", Map.of("seconds", Math.max(1, seconds)));
            }
        }
    }
}
