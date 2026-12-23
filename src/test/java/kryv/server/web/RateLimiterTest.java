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
}
