package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;

class SessionTest extends ServerTest {
    @Test
    void aStolenTokenIsUselessWithoutTheKey() {
        TestDevice device = device(newUser());
        TestDevice thief = new TestDevice(URL, ServerTest::now);
        thief.access = device.access;
        thief.refresh = device.refresh;
        assertError(thief.call("GET", "/v1/account"), 401, "session");
        assertError(thief.renew(), 401, "session");
        assertThat(device.call("GET", "/v1/account").status()).isEqualTo(200);
        assertThat(count("BAD_SIGNATURE", device)).isEqualTo(2);
    }

    private long count(String event, TestDevice device) {
        return db.sql("SELECT count(*) FROM security_event WHERE kind = ? AND account_id = CAST(? AS uuid)")
                .params(event, device.account)
                .query(Long.class)
                .single();
    }

    @Test
    void aRequestCannotBeRepeated() {
        TestDevice device = device(newUser());
        TestDevice.Signed request = device.prepare("GET", "/v1/account", null).sign();
        assertThat(request.send().status()).isEqualTo(200);
        assertError(request.send(), 401, "session");
        assertThat(count("REPLAY", device)).isEqualTo(1);
    }

    @Test
    void aSignatureCoversTheWholeRequest() {
        TestDevice device = device(newUser());
        byte[] none = new byte[0];
        TestDevice.Signed request = device.prepare("GET", "/v1/sync/pull?generation=1&after=0", null).sign();
        assertError(request.send("GET", "/v1/sync/pull?generation=1&after=1", none), 401, "session");
        assertError(request.send("GET", "/v1/account", none), 401, "session");
        assertError(request.send("GET", "/v1/sync/pull?generation=1&after=0", "x".getBytes(StandardCharsets.UTF_8)), 401, "session");
        TestDevice.Signed elsewhere = device.prepare("GET", "/v1/account", null);
        elsewhere.origin = "https://other.example";
        assertError(elsewhere.sign().send(), 401, "session");
        TestDevice.Signed late = device.prepare("GET", "/v1/account", null).sign();
        late.time = String.valueOf(now() + 1);
        assertError(late.send(), 401, "session");
        TestDevice.Signed again = device.prepare("GET", "/v1/account", null).sign();
        again.nonce = Secrets.encode(Secrets.random(16));
        assertError(again.send(), 401, "session");
    }

    @Test
    void anOldRequestIsRefusedAndTheClientLearnsTheTime() {
        TestDevice device = device(newUser());
        for (long wrong : new long[] {-301_000, 301_000}) {
            TestDevice.Signed request = device.prepare("GET", "/v1/account", null);
            request.time = String.valueOf(now() + wrong);
            TestDevice.Answer answer = request.sign().send();
            assertError(answer, 401, "clock");
            assertThat(answer.json().path("now").asLong()).isBetween(now() - 5_000, now() + 5_000);
        }
    }

    @Test
    void accessExpiresAndIsRenewed() {
        TestDevice device = device(newUser());
        pass(Duration.ofMinutes(16));
        assertError(device.call("GET", "/v1/account"), 401, "session");
        device.accept(device.renew());
        assertThat(device.call("GET", "/v1/account").status()).isEqualTo(200);
        pass(Duration.ofDays(61));
        assertError(device.renew(), 401, "session");
    }

    @Test
    void theTokensHaveOnlyTheirUse() {
        TestDevice device = device(newUser());
        TestDevice.Signed renewal = device.prepare("POST", "/v1/auth/renew", null);
        assertError(renewal.sign().send(), 401, "session");
        TestDevice.Signed use = device.prepare("GET", "/v1/account", null);
        use.token = device.refresh;
        assertError(use.sign().send(), 401, "session");
    }

    @Test
    void aLostAnswerCanBeAskedAgainButAReusedTokenEndsTheSession() {
        TestDevice device = device(newUser());
        String old = device.refresh;
        assertThat(device.renew().status()).isEqualTo(200);
        // The first answer got lost.
        device.accept(device.renew());
        assertThat(device.call("GET", "/v1/account").status()).isEqualTo(200);

        String current = device.refresh;
        device.refresh = old;
        assertError(device.renew(), 401, "session");
        device.refresh = current;
        assertError(device.renew(), 401, "session");
        assertError(device.call("GET", "/v1/account"), 401, "session");
        assertThat(count("TOKEN_REUSED", device)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void renewalsAtTheSameTimeLeaveOneSession() throws Exception {
        TestDevice device = device(newUser());
        Callable<TestDevice.Answer> renew = device::renew;
        try (var threads = Executors.newFixedThreadPool(6)) {
            for (var answer : threads.invokeAll(List.of(renew, renew, renew, renew, renew, renew))) {
                assertThat(answer.get().status()).isIn(200, 401);
            }
        }
        long active = db.sql("""
                SELECT count(*) FROM session WHERE device_id = CAST(? AS uuid)
                AND revoked_at IS NULL AND replaced_by IS NULL""")
                .param(device.id)
                .query(Long.class)
                .single();
        assertThat(active).isEqualTo(1);
    }

    @Test
    void signingOutEndsEverything() {
        String user = newUser();
        TestDevice device = device(user);
        TestDevice other = device(user);
        assertThat(device.call("DELETE", "/v1/auth/session").status()).isEqualTo(204);
        assertError(device.call("GET", "/v1/account"), 401, "revoked");
        assertError(device.renew(), 401, "revoked");
        // Its place is free again.
        assertThat(other.call("GET", "/v1/devices").json().get("devices").size()).isEqualTo(1);
    }

    @Test
    void theDatabaseHasNoTokens() {
        TestDevice device = device(newUser());
        for (String token : List.of(device.access, device.refresh)) {
            byte[] bytes = Secrets.decode(token).orElseThrow();
            long found = db.sql("""
                    SELECT count(*) FROM session WHERE access_hash IN (?, ?) OR refresh_hash IN (?, ?)""")
                    .params(bytes, token.getBytes(StandardCharsets.UTF_8), bytes, token.getBytes(StandardCharsets.UTF_8))
                    .query(Long.class)
                    .single();
            assertThat(found).isZero();
        }
    }

    @Test
    void aFormCannotReachASignedMethod() {
        TestDevice device = device(newUser());
        TestDevice.Answer answer = device.submit("/v1/recovery-codes", Map.of("a", "b"));
        assertError(answer, 401, "session");
    }
}
