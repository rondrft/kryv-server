package kryv.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import kryv.server.Settings;
import org.junit.jupiter.api.Test;

class RateLimiterTest {
    private Instant now = Instant.EPOCH;

    private RateLimiter limiter() {
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        };
        Settings.Plan plan = new Settings.Plan(1, 1, Duration.ofDays(1), 1, 1);
        return new RateLimiter(
                clock, new Settings(URI.create("https://kryv.example"), null, Map.of("free", plan, "pro", plan), 1));
    }

    @Test
    void whoAsksTooMuchHasToWait() {
        RateLimiter limiter = limiter();
        for (int i = 0; i < 5; i++) {
            limiter.check(RateLimiter.Kind.RECOVERY, "a");
        }
        assertThatThrownBy(() -> limiter.check(RateLimiter.Kind.RECOVERY, "a"))
                .isInstanceOfSatisfying(ApiException.class, error -> {
                    assertThat(error.status().value()).isEqualTo(429);
                    assertThat(error.details()).containsEntry("seconds", 12L);
                });
        limiter.check(RateLimiter.Kind.RECOVERY, "b");
        limiter.check(RateLimiter.Kind.SIGN_IN, "a");
        now = now.plusSeconds(12);
        limiter.check(RateLimiter.Kind.RECOVERY, "a");
        assertThatThrownBy(() -> limiter.check(RateLimiter.Kind.RECOVERY, "a")).isInstanceOf(ApiException.class);
    }

    @Test
    void anIpv6NetworkCountsAsOne() {
        assertThat(RateLimiter.network("2001:db8:1:2::1")).isEqualTo(RateLimiter.network("2001:db8:1:2:ffff::9"));
        assertThat(RateLimiter.network("2001:db8:1:2::1")).isNotEqualTo(RateLimiter.network("2001:db8:1:3::1"));
        assertThat(RateLimiter.network("::ffff:192.0.2.1")).isEqualTo("192.0.2.1");
        assertThat(RateLimiter.network("192.0.2.1")).isEqualTo("192.0.2.1");
        assertThat(RateLimiter.network("not:an:address")).isEqualTo("not:an:address");
    }

    /** A provider gives a whole range of 48 bits to anybody, which is 65536 networks. */
    @Test
    void aRangeOfIpv6NetworksHasALimitToo() {
        RateLimiter limiter = limiter();
        int allowed = 0;
        for (int i = 0; i < 1000; i++) {
            try {
                limiter.check(RateLimiter.Kind.RECOVERY, "2001:db8:1:" + Integer.toHexString(i) + "::1");
                allowed++;
            } catch (ApiException e) {
                // Over the limit.
            }
        }
        assertThat(allowed).isEqualTo(50);
        limiter.check(RateLimiter.Kind.RECOVERY, "2001:db8:2::1");
    }

    /** In a data center, the other networks of a range belong to other people. */
    @Test
    void whoIsOverTheLimitDoesNotUseUpTheRangeOfItsNeighbours() {
        RateLimiter limiter = limiter();
        for (int i = 0; i < 1000; i++) {
            try {
                limiter.check(RateLimiter.Kind.RECOVERY, "2001:db8:1:1::1");
            } catch (ApiException e) {
                // Over the limit.
            }
        }
        limiter.check(RateLimiter.Kind.RECOVERY, "2001:db8:1:2::1");
    }
}
