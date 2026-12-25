package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** A real server over HTTP, with a real database and a simulated GitHub. All the tests share it. */
@SpringBootTest(webEnvironment = WebEnvironment.DEFINED_PORT)
@Import(ServerTest.Time.class)
abstract class ServerTest {
    protected static final SimulatedGitHub GITHUB;
    protected static final String URL;
    private static final EmbeddedPostgres DATABASE;
    private static final int PORT;
    private static final AtomicLong AHEAD = new AtomicLong();
    private static final AtomicLong NEXT_USER = new AtomicLong(1_000_000);

    static {
        try {
            GITHUB = new SimulatedGitHub();
            DATABASE = EmbeddedPostgres.builder().start();
            PORT = LocalServer.freePort();
            URL = "http://localhost:" + PORT;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Autowired
    protected JdbcClient db;

    /** A clock that tests can move, which also keeps going. */
    @TestConfiguration
    static class Time {
        @Bean
        @Primary
        Clock testClock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneId.of("UTC");
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return Instant.now().plusMillis(AHEAD.get());
                }
            };
        }
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        registry.add("KRYV_ENV_FILE", () -> "none");
        registry.add("server.port", () -> PORT);
        registry.add("kryv.public-url", () -> URL);
        registry.add("kryv.rate-limit-factor", () -> 1000);
        registry.add("kryv.github.client-id", () -> SimulatedGitHub.CLIENT_ID);
        registry.add("kryv.github.client-secret", () -> SimulatedGitHub.CLIENT_SECRET);
        registry.add("kryv.github.authorize-url", () -> GITHUB.url() + "/authorize");
        registry.add("kryv.github.token-url", () -> GITHUB.url() + "/token");
        registry.add("kryv.github.user-url", () -> GITHUB.url() + "/user");
        registry.add("spring.datasource.url", () -> DATABASE.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    protected static void pass(Duration time) {
        AHEAD.addAndGet(time.toMillis());
    }

    protected static long now() {
        return System.currentTimeMillis() + AHEAD.get();
    }

    @AfterEach
    void resetClock() {
        AHEAD.set(0);
    }

    /** A user that no other test has. */
    protected static String newUser() {
        long id = NEXT_USER.incrementAndGet();
        return id + ":fake-user-" + id;
    }

    protected static TestDevice device(String user) {
        TestDevice device = new TestDevice(URL, ServerTest::now);
        device.signIn(user);
        return device;
    }

    protected static void assertError(TestDevice.Answer answer, int status, String code) {
        assertThat(answer.status()).as(answer.body()).isEqualTo(status);
        assertThat(answer.json().path("error").asString("")).isEqualTo(code);
    }
}
