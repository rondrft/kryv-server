package kryv.server;

import static kryv.server.TestDevice.change;
import static kryv.server.TestDevice.recordId;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/** What somebody would do to stop the server, or to come in through a door that is being closed. */
// What is held is only there to be closed.
@SuppressWarnings("try")
class HostileTest extends ServerTest {
    @Value("${spring.datasource.url}")
    private String database;

    @Autowired
    private Cleanup cleanup;

    /** Keeps some rows locked, so that the requests of a test wait for them in a known order. */
    private Connection hold(String sql) throws SQLException {
        Connection connection = DriverManager.getConnection(database, "postgres", "");
        connection.setAutoCommit(false);
        connection.createStatement().executeQuery(sql);
        return connection;
    }

    private Connection holdAccount(TestDevice device) throws SQLException {
        return hold("SELECT 1 FROM account WHERE id = '" + device.account + "' FOR UPDATE");
    }

    private void awaitWaiting(int count) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            long waiting = db.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                    .query(Long.class)
                    .single();
            if (waiting >= count) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("nobody waits");
    }

    private static CompletableFuture<TestDevice.Answer> later(Supplier<TestDevice.Answer> request) {
        return CompletableFuture.supplyAsync(request, task -> new Thread(task).start());
    }

    private static TestDevice fresh() {
        return new TestDevice(URL, ServerTest::now);
    }

    private static Socket connect(String request) throws IOException {
        Socket socket = new Socket("localhost", URI.create(URL).getPort());
        socket.setSoTimeout(20_000);
        write(socket, request);
        return socket;
    }

    private static void write(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    /** Starts a push with only a token, and sends the rest as slowly as possible. */
    private static Socket drip(String token) throws IOException {
        Socket socket = connect("POST /v1/sync/push HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer " + token
                + "\r\nContent-Type: application/json\r\nContent-Length: 3000000\r\n\r\n{");
        Thread.ofVirtual().start(() -> {
            try {
                while (!socket.isClosed()) {
                    Thread.sleep(1000);
                    write(socket, " ");
                }
            } catch (IOException | InterruptedException e) {
                // The server or the test closed it.
            }
        });
        return socket;
    }

    @Test
    void aFormIsLimitedWithAnyMethod() throws IOException {
        for (String method : List.of("PUT", "PATCH", "DELETE", "POST")) {
            try (Socket socket = connect(method + " /v1/nothing HTTP/1.1\r\nHost: x\r\n"
                    + "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 17000\r\n\r\n")) {
                write(socket, "a".repeat(17_000));
                byte[] answer = socket.getInputStream().readNBytes(12);
                assertThat(new String(answer, StandardCharsets.US_ASCII)).as(method).isEqualTo("HTTP/1.1 413");
            }
        }
    }

    @Test
    void oldTokensDoNotTakeTheTurnOfAnybody() throws Exception {
        String user = newUser();
        TestDevice owner = device(user);
        TestDevice thief = device(user);
        assertThat(owner.call("DELETE", "/v1/devices/" + thief.id).status()).isEqualTo(204);
        try (Socket one = drip(thief.access);
                Socket two = drip(thief.access)) {
            assertThat(new String(one.getInputStream().readNBytes(12), StandardCharsets.US_ASCII))
                    .isEqualTo("HTTP/1.1 401");
            assertThat(owner.call("GET", "/v1/sync/pull?generation=1&after=0").status()).isEqualTo(200);
        }
        String old = owner.access;
        pass(Duration.ofHours(1));
        try (Socket one = drip(old)) {
            assertThat(new String(one.getInputStream().readNBytes(12), StandardCharsets.US_ASCII))
                    .isEqualTo("HTTP/1.1 401");
        }
    }

    @Test
    void aBodyThatHardlyArrivesGivesItsTurnBack() throws Exception {
        TestDevice owner = device(newUser());
        try (Socket one = drip(owner.access);
                Socket two = drip(owner.access)) {
            Thread.sleep(500);
            assertThat(owner.call("GET", "/v1/sync/pull?generation=1&after=0").status()).isEqualTo(200);
        }
    }

    @Test
    void anotherWayToWriteAPathIsNotAPath() {
        TestDevice device = device(newUser());
        for (String path : List.of("/v1/%73ync/pull?generation=1&after=0", "/v1/sync;a/pull?generation=1&after=0", "/v1/account;a=b")) {
            assertError(device.call("GET", path), 404, "not_found");
        }
    }

    @Test
    void aRequestThatWaitsWhileItsDeviceIsRevokedDoesNothing() throws Exception {
        String user = newUser();
        TestDevice owner = device(user);
        for (String target : List.of("/v1/account", "/v1/devices/" + owner.id)) {
            TestDevice thief = device(user);
            CompletableFuture<TestDevice.Answer> revoke;
            CompletableFuture<TestDevice.Answer> attack;
            try (Connection held = holdAccount(owner)) {
                revoke = later(() -> owner.call("DELETE", "/v1/devices/" + thief.id));
                awaitWaiting(1);
                attack = later(() -> thief.call("DELETE", target));
                awaitWaiting(2);
                held.rollback();
            }
            assertThat(revoke.get().status()).isEqualTo(204);
            assertError(attack.get(), 401, "revoked");
            assertThat(owner.call("GET", "/v1/account").status()).isEqualTo(200);
        }
    }

    @Test
    void revokingDoesNotCollideWithASignIn() throws Exception {
        String user = newUser();
        TestDevice owner = device(user);
        TestDevice lost = device(user);
        TestDevice thief = fresh();
        String code = thief.approve(thief.reachConfirmation(user));
        CompletableFuture<TestDevice.Answer> revoke;
        CompletableFuture<TestDevice.Answer> exchange;
        try (Connection held = holdAccount(owner)) {
            revoke = later(() -> owner.call("DELETE", "/v1/devices/" + lost.id));
            awaitWaiting(1);
            exchange = later(() -> thief.exchange(code, null));
            awaitWaiting(2);
            held.rollback();
        }
        assertThat(revoke.get().status()).isEqualTo(204);
        assertError(exchange.get(), 400, "code");
    }

    private static String ticket(TestDevice device) {
        String url = device.call("POST", "/v1/passkeys", Map.of("name", "Fake")).json().path("url").asString();
        return url.replaceAll(".*#", "");
    }

    private static SoftwareAuthenticator add(TestDevice device) {
        String ticket = ticket(device);
        SoftwareAuthenticator key = new SoftwareAuthenticator(URL);
        JsonNode options = device.postJson("/v1/passkeys/options", Map.of("ticket", ticket)).json();
        key.user = Secrets.decode(options.path("user").path("id").asString()).orElseThrow();
        String credential = key.create(options.path("challenge").asString());
        assertThat(device.postJson("/v1/passkeys/finish", Map.of("ticket", ticket, "credential", credential)).status())
                .isEqualTo(204);
        return key;
    }

    private static String challenge(TestDevice device) {
        device.start("passkey");
        return device.browse("/v1/auth/passkey/options").json().path("challenge").asString();
    }

    @Test
    void aSignInWithAPasskeyDoesNotSurviveItsRemoval() throws Exception {
        TestDevice owner = device(newUser());
        SoftwareAuthenticator key = add(owner);
        String id = owner.call("GET", "/v1/passkeys").json().path("passkeys").get(0).path("id").asString();
        TestDevice thief = fresh();
        String credential = key.get(challenge(thief));
        CompletableFuture<TestDevice.Answer> remove;
        CompletableFuture<TestDevice.Answer> use;
        try (Connection held = hold("SELECT 1 FROM passkey WHERE id = '" + id + "' FOR UPDATE")) {
            use = later(() -> thief.postJson("/v1/auth/passkey", Map.of("credential", credential)));
            awaitWaiting(1);
            remove = later(() -> owner.call("DELETE", "/v1/passkeys/" + id));
            awaitWaiting(2);
            held.rollback();
        }
        assertThat(use.get().status()).isEqualTo(200);
        assertThat(remove.get().status()).isEqualTo(204);
        assertThat(thief.browse("/v1/auth/confirm").status()).isEqualTo(400);
    }

    @Test
    void aSignInWithARecoveryCodeDoesNotSurviveNewCodes() throws Exception {
        TestDevice owner = device(newUser());
        String code = owner.call("POST", "/v1/recovery-codes").json().path("codes").get(0).asString();
        TestDevice thief = fresh();
        thief.start("recovery");
        CompletableFuture<TestDevice.Answer> replace;
        try (Connection held = hold(
                "SELECT 1 FROM recovery_code WHERE account_id = '" + owner.account + "' FOR UPDATE")) {
            CompletableFuture<TestDevice.Answer> use =
                    later(() -> thief.submit("/v1/auth/recovery", Map.of("code", code)));
            awaitWaiting(1);
            replace = later(() -> owner.call("POST", "/v1/recovery-codes"));
            awaitWaiting(2);
            held.rollback();
            use.get();
        }
        assertThat(replace.get().status()).isEqualTo(200);
        assertThat(thief.browse("/v1/auth/confirm").status()).isEqualTo(400);
    }

    @Test
    void deletingAnAccountEndsItsSignIns() {
        String user = newUser();
        TestDevice owner = device(user);
        TestDevice pending = fresh();
        String code = pending.approve(pending.reachConfirmation(user));
        assertThat(owner.call("DELETE", "/v1/account").status()).isEqualTo(204);
        assertError(pending.exchange(code, null), 400, "code");
        long left = db.sql("SELECT count(*) FROM login WHERE subject = ?")
                .param(Long.valueOf(user.split(":")[0]))
                .query(Long.class)
                .single();
        assertThat(left).isZero();
    }

    @Test
    void theCleanupDoesNotWaitForAPush() throws Exception {
        TestDevice device = device(newUser());
        String project = recordId();
        String old = recordId();
        device.push(List.of(change(project, project, 0), change(old, project, 0, false, true, "A".repeat(400))));
        pass(Duration.ofDays(31));
        String payload = "SELECT count(*) FROM record WHERE payload IS NOT NULL AND is_history AND account_id = '"
                + device.account + "'";
        try (Connection held = hold("SELECT 1 FROM record WHERE account_id = '" + device.account + "' FOR UPDATE")) {
            cleanup.run();
            assertThat(db.sql(payload).query(Long.class).single()).isEqualTo(1);
            held.rollback();
        }
        cleanup.run();
        assertThat(db.sql(payload).query(Long.class).single()).isZero();
    }

    private long events(TestDevice device) {
        return db.sql("SELECT count(*) FROM security_event WHERE account_id = CAST(? AS uuid)")
                .param(device.account)
                .query(Long.class)
                .single();
    }

    @Test
    void aRevokedDeviceDoesNotFillTheLogOfItsOwner() {
        String user = newUser();
        TestDevice owner = device(user);
        TestDevice thief = device(user);
        owner.call("DELETE", "/v1/devices/" + thief.id);
        long before = events(owner);
        for (int i = 0; i < 5; i++) {
            TestDevice.Signed request = thief.prepare("GET", "/v1/account", null).sign();
            request.signature = Secrets.encode(new byte[64]);
            assertError(request.send(), 401, "session");
        }
        assertThat(events(owner)).isEqualTo(before);
    }

    @Test
    void everyLinkTakesRoom() {
        TestDevice device = device(newUser());
        String project = recordId();
        device.push(List.of(change(project, project, 0)));
        long before = device.call("GET", "/v1/account").json().path("used").path("bytes").asLong();
        byte[] link = Secrets.random(1);
        assertThat(device.call(
                                "POST",
                                "/v1/sync/push",
                                Map.of(
                                        "generation", 1,
                                        "previous", Secrets.encode(device.head),
                                        "link", Secrets.encode(link),
                                        "code", Secrets.encode(Secrets.random(32)),
                                        "records", List.of(change(project, project, 1))))
                        .status())
                .isEqualTo(200);
        long after = device.call("GET", "/v1/account").json().path("used").path("bytes").asLong();
        assertThat(after - before).isGreaterThan(100);
    }

    @Test
    void theNameOfARevokedDeviceIsForgotten() {
        String user = newUser();
        TestDevice owner = device(user);
        TestDevice old = device(user);
        owner.call("DELETE", "/v1/devices/" + old.id);
        pass(Duration.ofDays(91));
        cleanup.run();
        String sql = "SELECT name FROM device WHERE id = CAST(? AS uuid)";
        assertThat(db.sql(sql).param(old.id).query(String.class).single()).isEmpty();
        assertThat(db.sql(sql).param(owner.id).query(String.class).single()).isNotEmpty();
    }

    /** Otherwise somebody could offer their own account, and it would look like the one of the user. */
    @Test
    void anAccountWithoutAProviderCanBeToldApart() {
        TestDevice owner = device(newUser());
        SoftwareAuthenticator key = add(owner);
        owner.call("POST", "/v1/recovery-codes");
        assertThat(owner.call("DELETE", "/v1/providers/github").status()).isEqualTo(204);
        String name = owner.call("GET", "/v1/account").json().path("login").asString();
        assertThat(name).contains(owner.account.substring(0, 8));
        TestDevice other = fresh();
        String next = other.postJson("/v1/auth/passkey", Map.of("credential", key.get(challenge(other))))
                .json()
                .path("next")
                .asString();
        assertThat(other.browse(next).body()).contains(name);
    }

    @Test
    void anImpossiblePasskeyIsRefused() {
        TestDevice device = fresh();
        SoftwareAuthenticator key = new SoftwareAuthenticator(URL);
        key.user = Secrets.random(16);
        String credential = key.get(challenge(device));
        // The data of a passkey says that a map of extensions comes next, and it is something else.
        String broken = credential.replaceAll(
                "\"authenticatorData\":\"[^\"]*\"",
                "\"authenticatorData\":\"" + Secrets.encode(withFalseExtensions()) + "\"");
        assertError(device.postJson("/v1/auth/passkey", Map.of("credential", broken)), 400, "passkey");
    }

    private static byte[] withFalseExtensions() {
        byte[] data = new byte[38];
        data[32] = (byte) 0x85;
        data[37] = 0x01;
        return data;
    }

    @Test
    void aNameWithoutAnythingToSeeIsRefused() {
        TestDevice device = device(newUser());
        for (String name : List.of("\u3164", "\u00a0", "\u2800", "\u115f\u1160")) {
            assertError(device.call("PATCH", "/v1/devices/" + device.id, Map.of("name", name)), 400, "invalid");
        }
    }
}
