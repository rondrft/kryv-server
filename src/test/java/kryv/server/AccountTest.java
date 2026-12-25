package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;

class AccountTest extends ServerTest {
    @Test
    void aRevokedDeviceLosesAccessAtOnce() {
        String user = newUser();
        TestDevice first = device(user);
        TestDevice second = device(user);
        assertThat(second.call("GET", "/v1/account").status()).isEqualTo(200);
        assertThat(first.call("DELETE", "/v1/devices/" + second.id).status()).isEqualTo(204);
        assertError(second.call("GET", "/v1/account"), 401, "revoked");
        assertError(second.call("GET", "/v1/sync/pull?generation=1&after=0"), 401, "revoked");
        assertError(second.renew(), 401, "revoked");
        // Its key does not come back, not even with a new sign-in.
        assertError(second.exchange(second.approve(second.reachConfirmation(user)), null), 409, "device_key");
        assertThat(first.call("GET", "/v1/devices").json().path("devices").size()).isEqualTo(1);
    }

    @Test
    void theDevicesOfOthersDoNotExist() {
        TestDevice victim = device(newUser());
        TestDevice attacker = device(newUser());
        TestDevice.Answer foreign = attacker.call("DELETE", "/v1/devices/" + victim.id);
        TestDevice.Answer invented = attacker.call("DELETE", "/v1/devices/" + UUID.randomUUID());
        assertError(foreign, 404, "not_found");
        assertThat(foreign.body()).isEqualTo(invented.body());
        assertError(attacker.call("PATCH", "/v1/devices/" + victim.id, Map.of("name", "Mine")), 404, "not_found");
        assertThat(victim.call("GET", "/v1/account").status()).isEqualTo(200);
    }

    @Test
    void aDeviceChangesItsName() {
        TestDevice device = device(newUser());
        String path = "/v1/devices/" + device.id;
        assertThat(device.call("PATCH", path, Map.of("name", "Laptop")).status()).isEqualTo(204);
        assertThat(device.call("GET", "/v1/devices").body()).contains("Laptop");
        for (String wrong : List.of("", " ", "a".repeat(65), "two\nlines", "back\u202Ewards")) {
            assertError(device.call("PATCH", path, Map.of("name", wrong)), 400, "invalid");
        }
    }

    @Test
    void thePlanLimitsTheDevicesAndLetsReplaceALostOne() {
        String user = newUser();
        TestDevice lost = device(user);
        device(user);
        TestDevice third = new TestDevice(URL, ServerTest::now);
        String code = third.approve(third.reachConfirmation(user));
        TestDevice.Answer full = third.exchange(code, null);
        assertError(full, 402, "limit");
        assertThat(full.json().path("limit").asString()).isEqualTo("devices");
        assertThat(full.json().path("most").asInt()).isEqualTo(2);
        assertThat(full.json().path("devices").size()).isEqualTo(2);
        // The device of somebody else does not make room.
        assertError(third.exchange(code, device(newUser()).id), 402, "limit");
        pass(Duration.ofMinutes(4));
        third.accept(third.exchange(code, lost.id));
        assertError(lost.call("GET", "/v1/account"), 401, "revoked");
        assertThat(third.call("GET", "/v1/devices").json().path("devices").size()).isEqualTo(2);
    }

    @Test
    void devicesAtTheSameTimeDoNotGoOverTheLimit() throws Exception {
        String user = newUser();
        device(user);
        List<Callable<Integer>> attempts = java.util.stream.IntStream.range(0, 4)
                .mapToObj(number -> {
                    TestDevice device = new TestDevice(URL, ServerTest::now);
                    String code = device.approve(device.reachConfirmation(user));
                    return (Callable<Integer>) () -> device.exchange(code, null).status();
                })
                .toList();
        int accepted = 0;
        try (var threads = Executors.newFixedThreadPool(4)) {
            for (var result : threads.invokeAll(attempts)) {
                accepted += result.get() == 200 ? 1 : 0;
            }
        }
        assertThat(accepted).isEqualTo(1);
    }

    @Test
    void deletingAnAccountDeletesEverything() {
        TestDevice device = device(newUser());
        String project = TestDevice.recordId();
        assertThat(device.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        assertThat(device.call("PUT", "/v1/keys", Map.of("base", 0, "generation", 1, "contents", "AAAA")).status()).isEqualTo(200);
        assertThat(device.call("POST", "/v1/recovery-codes").status()).isEqualTo(200);
        assertThat(device.call("DELETE", "/v1/account").status()).isEqualTo(204);
        assertError(device.call("GET", "/v1/account"), 401, "session");
        assertError(device.renew(), 401, "session");
        for (String table : List.of("identity", "device", "record", "link", "wrapped_keys", "recovery_code",
                "security_event", "passkey")) {
            long left = db.sql("SELECT count(*) FROM " + table + " WHERE account_id = CAST(? AS uuid)")
                    .param(device.account)
                    .query(Long.class)
                    .single();
            assertThat(left).as(table).isZero();
        }
        long sessions = db.sql("SELECT count(*) FROM session WHERE device_id = CAST(? AS uuid)")
                .param(device.id)
                .query(Long.class)
                .single();
        assertThat(sessions).isZero();
    }

    @Test
    void whatCannotBeUndoneNeedsARecentSignIn() {
        String user = newUser();
        TestDevice device = device(user);
        TestDevice other = device(user);
        pass(Duration.ofMinutes(11));
        assertError(device.call("DELETE", "/v1/account"), 403, "sign_in_again");
        assertError(device.call("DELETE", "/v1/devices/" + other.id), 403, "sign_in_again");
        assertError(device.call("POST", "/v1/recovery-codes"), 403, "sign_in_again");
        assertError(device.call("POST", "/v1/passkeys", Map.of("name", "Key")), 403, "sign_in_again");
        // Renewing is not signing in.
        device.accept(device.renew());
        assertError(device.call("DELETE", "/v1/account"), 403, "sign_in_again");
        String before = device.id;
        device.verifier = Secrets.token();
        device.signIn(user);
        assertThat(device.id).as("it is still the same device").isEqualTo(before);
        assertThat(device.call("DELETE", "/v1/devices/" + other.id).status()).isEqualTo(204);
    }

    @Test
    void theKeysAreReplacedOnlyByWhoSawTheLastOnes() {
        String user = newUser();
        TestDevice device = device(user);
        TestDevice other = device(user);
        assertError(device.call("GET", "/v1/keys"), 404, "not_found");
        String first = Secrets.encode(Secrets.random(200));
        assertThat(device.call("PUT", "/v1/keys", Map.of("base", 0, "generation", 1, "contents", first)).status()).isEqualTo(200);
        TestDevice.Answer late = other.call("PUT", "/v1/keys", Map.of("base", 0, "generation", 1, "contents", "AAAA"));
        assertError(late, 409, "conflict");
        assertThat(late.json().path("version").asInt()).isEqualTo(1);
        assertThat(other.call("GET", "/v1/keys").json().path("contents").asString()).isEqualTo(first);
        String large = Secrets.encode(Secrets.random(1025));
        assertError(device.call("PUT", "/v1/keys", Map.of("base", 1, "generation", 1, "contents", large)), 400, "invalid");
        assertError(device(newUser()).call("GET", "/v1/keys"), 404, "not_found");
    }
}
