package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kryv.server.security.Secrets;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;

/** Starting, stopping and losing the database, each with a server and a database of its own. */
@ExtendWith(OutputCaptureExtension.class)
class OperationTest {
    private EmbeddedPostgres database;
    private int port;

    @BeforeEach
    void start() throws IOException {
        database = EmbeddedPostgres.builder().start();
        port = LocalServer.freePort();
    }

    @AfterEach
    void stop() throws IOException {
        database.close();
    }

    private ConfigurableApplicationContext server(String... more) {
        String[] base = {
            "--server.port=" + port,
            "--kryv.public-url=http://localhost:" + port,
            "--spring.datasource.url=" + database.getJdbcUrl("postgres", "postgres"),
            "--spring.datasource.username=postgres",
            "--spring.datasource.hikari.connection-timeout=1000",
            "--KRYV_LOG_FORMAT=logstash",
            "--KRYV_ENV_FILE=none"
        };
        String[] all = java.util.Arrays.copyOf(base, base.length + more.length);
        System.arraycopy(more, 0, all, base.length, more.length);
        return new SpringApplication(KryvServer.class).run(all);
    }

    private int status(String path) {
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpRequest request =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
            return http.send(request, BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }

    @Test
    void withoutTheDatabaseItLivesButIsNotReady() throws Exception {
        try (var server = server()) {
            assertThat(server.isActive()).isTrue();
            assertThat(status("/health/ready")).isEqualTo(200);
            database.close();
            Thread.sleep(2100);
            long start = System.nanoTime();
            assertThat(status("/health/ready")).isEqualTo(503);
            // The image gives up after 5 seconds, as whatever balances the load does.
            assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(5));
            assertThat(status("/health/live")).isEqualTo(200);
        }
    }

    @Test
    void aScheduledTaskThatFailsSaysOnlyWhichErrorItWas(CapturedOutput output) throws Exception {
        try (var server = server()) {
            Runnable task = () -> {
                throw new IllegalStateException("fake-value");
            };
            server.getBean(TaskScheduler.class).schedule(task, Instant.now());
            String line = "A scheduled task failed: java.lang.IllegalStateException";
            for (int at = 0; at < 50 && !output.getAll().contains(line); at++) {
                Thread.sleep(100);
            }
            assertThat(output.getAll()).contains(line).doesNotContain("fake-value");
        }
    }

    /** A client that is told that its session ended forgets it, and the user has to sign in again. */
    @Test
    void losingTheDatabaseDoesNotEndSessions() throws Exception {
        try (var server = server();
                HttpClient http = HttpClient.newHttpClient()) {
            assertThat(server.isActive()).isTrue();
            database.close();
            for (String path : List.of("/v1/sync/pull?generation=1&after=0", "/v1/keys")) {
                HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Authorization", "Bearer " + Secrets.encode(new byte[32]))
                        .header("Kryv-Time", "1700000000000")
                        .header("Kryv-Nonce", Secrets.encode(new byte[16]))
                        .header("Kryv-Signature", Secrets.encode(new byte[64]))
                        .build();
                var response = http.send(request, BodyHandlers.ofString());
                assertThat(response.statusCode()).as(path).isEqualTo(500);
                assertThat(response.body()).isEqualTo("{\"error\":\"internal\"}");
            }
        }
    }

    @Test
    void whatIsBeingAnsweredEndsBeforeTheServerDoes() throws Exception {
        var server = server();
        var source = database.getPostgresDatabase();
        try (var connection = source.getConnection();
                var statement = connection.createStatement()) {
            // A sign-in has to write there, so it waits for this lock.
            connection.setAutoCommit(false);
            statement.execute("LOCK TABLE login IN ACCESS EXCLUSIVE MODE");
            String challenge = "A".repeat(43);
            CompletableFuture<Integer> answer = CompletableFuture.supplyAsync(() -> status("/v1/auth/start?provider=passkey"
                    + "&challenge=" + challenge + "&port=45678&state=" + "s".repeat(20) + "&device=PC"));
            JdbcClient db = JdbcClient.create(source);
            while (db.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() == 0) {
                assertThat(answer).isNotDone();
                Thread.sleep(20);
            }
            CountDownLatch closed = new CountDownLatch(1);
            Thread.ofPlatform().start(() -> {
                server.close();
                closed.countDown();
            });
            assertThat(closed.await(500, TimeUnit.MILLISECONDS)).isFalse();
            connection.rollback();
            assertThat(answer.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(closed.await(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void checkingNeverChangesTheTables() {
        assertThatThrownBy(() -> server("--KRYV_MIGRATE=check").close()).hasStackTraceContaining("not applied");
        assertThatThrownBy(() -> server("--KRYV_MIGRATE=check ").close()).hasStackTraceContaining("not applied");
        assertThatThrownBy(() -> server("--KRYV_MIGRATE=").close()).isInstanceOf(Installation.Wrong.class);
        JdbcClient db = JdbcClient.create(database.getPostgresDatabase());
        assertThat(db.sql("SELECT count(*) FROM information_schema.tables WHERE table_name = 'account'")
                        .query(Long.class)
                        .single())
                .isZero();
        Flyway.configure().dataSource(database.getPostgresDatabase()).load().migrate();
        server("--KRYV_MIGRATE=check").close();
    }

    @Test
    void theTablesOfANewerVersionAreLeftAlone() {
        server().close();
        JdbcClient db = JdbcClient.create(database.getPostgresDatabase());
        db.sql("""
                INSERT INTO flyway_schema_history
                    (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
                VALUES (999, '999', 'later', 'SQL', 'V999__later.sql', 1, 'postgres', 1, true)""").update();
        assertThatThrownBy(() -> server().close()).hasStackTraceContaining("999");
    }

    @Test
    void theLogIsJsonWithTheIdOfTheRequest(CapturedOutput output) {
        try (var server = server()) {
            assertThat(server.isActive()).isTrue();
            assertThat(status("/v1/account")).isEqualTo(401);
        }
        String line = output.getAll().lines().filter(it -> it.contains("\"route\"")).findFirst().orElseThrow();
        var json = TestDevice.JSON.readTree(line);
        assertThat(json.path("route").asString()).isEqualTo("/v1/account");
        assertThat(json.path("status").asInt()).isEqualTo(401);
        assertThat(json.path("request").asString()).hasSize(16);
    }
}
