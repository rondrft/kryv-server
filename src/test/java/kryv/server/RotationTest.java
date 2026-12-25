package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Changing the vault key: everything is sent again, and takes the place of what there was at once. */
class RotationTest extends ServerTest {
    @Autowired
    private Cleanup cleanup;

    /** A device with a project, a value and a wrapped key. */
    private static TestDevice full(String user) {
        TestDevice device = device(user);
        String project = TestDevice.recordId();
        assertThat(device.push(List.of(
                        TestDevice.change(project, project, 0), TestDevice.change(TestDevice.recordId(), project, 0)))
                .status()).isEqualTo(200);
        assertThat(keys(device, 0, 1, "AAAA").status()).isEqualTo(200);
        return device;
    }

    private static TestDevice.Answer keys(TestDevice device, long base, long generation, String contents) {
        return device.call("PUT", "/v1/keys", Map.of("base", base, "generation", generation, "contents", contents));
    }

    private static TestDevice.Answer start(TestDevice device, long generation) {
        return device.call("POST", "/v1/sync/rotation", Map.of("generation", generation));
    }

    /** The same device, sending the next generation. */
    private static final class Sender {
        final TestDevice device;
        final String id;
        final byte[] replaced;
        final long replacedSeq;

        Sender(TestDevice device) {
            TestDevice.Answer started = start(device, device.generation);
            assertThat(started.status()).as(started.body()).isEqualTo(200);
            this.device = device;
            id = started.json().path("rotation").asString();
            replaced = device.head;
            replacedSeq = device.seq;
            device.generation = started.json().path("generation").asLong();
            device.head = new byte[32];
            device.seq = 0;
        }

        TestDevice.Answer push(List<Map<String, Object>> changes) {
            return device.push("/v1/sync/rotation/" + id + "/push", changes);
        }

        TestDevice.Answer commit(long base) {
            return device.call("POST", "/v1/sync/rotation/commit", Map.of(
                    "rotation", id,
                    "replaced", Secrets.encode(replaced),
                    "head", Secrets.encode(device.head),
                    "keys", Map.of("base", base, "contents", "BBBB")));
        }
    }

    private long count(String table, TestDevice device) {
        return db.sql("SELECT count(*) FROM " + table + " WHERE account_id = CAST(? AS uuid)")
                .param(device.account)
                .query(Long.class)
                .single();
    }

    @Test
    void nobodySeesTheNewContentsUntilTheEnd() {
        String user = newUser();
        TestDevice device = full(user);
        TestDevice other = device(user);
        String before = other.pull(0).toString();
        Sender sender = new Sender(device);
        String project = TestDevice.recordId();
        assertThat(sender.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        assertThat(other.pull(0).toString()).isEqualTo(before);
        assertThat(other.call("GET", "/v1/keys").json().path("contents").asString()).isEqualTo("AAAA");

        TestDevice.Answer done = sender.commit(1);
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        assertThat(done.json().path("generation").asLong()).isEqualTo(2);
        assertThat(done.json().path("version").asLong()).isEqualTo(2);
        TestDevice.Answer late = other.call("GET", "/v1/sync/pull?generation=1&after=0");
        assertError(late, 409, "rotated");
        assertThat(late.json().path("generation").asLong()).isEqualTo(2);
        other.generation = 2;
        assertThat(other.pull(0).path("records")).hasSize(1);
        var keys = other.call("GET", "/v1/keys").json();
        assertThat(keys.path("contents").asString()).isEqualTo("BBBB");
        assertThat(keys.path("generation").asLong()).isEqualTo(2);
        // Nothing encrypted with the previous key is left.
        assertThat(count("record", device)).isEqualTo(1);
        assertThat(count("link", device)).isEqualTo(1);
        assertThat(count("rotation", device)).isZero();
        assertThat(device.push(List.of(TestDevice.change(TestDevice.recordId(), project, 0))).status()).isEqualTo(200);
    }

    @Test
    void aDeviceWithThePreviousKeyCannotWriteAnything() {
        String user = newUser();
        TestDevice device = full(user);
        TestDevice other = device(user);
        other.catchUp();
        Sender sender = new Sender(device);
        assertThat(sender.commit(1).status()).isEqualTo(200);
        String project = TestDevice.recordId();
        assertError(other.push(List.of(TestDevice.change(project, project, 0))), 409, "rotated");
        // It knows the right version, because it asked, but not that the key is another one.
        assertError(keys(other, 2, 1, "CCCC"), 409, "rotated");
        assertThat(keys(other, 2, 2, "CCCC").status()).isEqualTo(200);
        assertError(start(other, 1), 409, "rotated");
    }

    @Test
    void whatArrivesInTheMeantimeIsNotLost() {
        String user = newUser();
        TestDevice device = full(user);
        TestDevice other = device(user);
        other.catchUp();
        Sender sender = new Sender(device);
        String project = TestDevice.recordId();
        assertThat(other.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        assertError(sender.commit(1), 409, "chain");
        assertThat(other.pull(0).path("records")).hasSize(3);
        assertThat(other.call("GET", "/v1/keys").json().path("version").asLong()).isEqualTo(1);
    }

    @Test
    void aPasswordThatChangesInTheMeantimeIsNotLost() {
        TestDevice device = full(newUser());
        Sender sender = new Sender(device);
        assertThat(keys(device, 1, 1, "CCCC").status()).isEqualTo(200);
        assertError(sender.commit(1), 409, "conflict");
        // The whole change is undone, not only the key.
        device.generation = 1;
        assertThat(device.pull(0).path("records")).hasSize(2);
        assertThat(device.call("GET", "/v1/keys").json().path("contents").asString()).isEqualTo("CCCC");
    }

    @Test
    void onlyTheDeviceThatStartedItAndTheLastAttemptCount() {
        String user = newUser();
        TestDevice device = full(user);
        TestDevice other = device(user);
        Sender first = new Sender(device);
        String project = TestDevice.recordId();
        assertThat(first.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        assertError(
                other.call("POST", "/v1/sync/rotation/commit", Map.of(
                        "rotation", first.id,
                        "replaced", Secrets.encode(first.replaced),
                        "head", Secrets.encode(device.head),
                        "keys", Map.of("base", 1, "contents", "CCCC"))),
                404,
                "not_found");
        other.catchUp();
        new Sender(other);
        assertError(first.push(List.of(TestDevice.change(TestDevice.recordId(), project, 0))), 404, "not_found");
        assertError(first.commit(1), 404, "not_found");
        // What the first one sent is not there any more.
        assertThat(count("record", device)).isEqualTo(2);
    }

    @Test
    void aRevokedDeviceCannotFinishIt() {
        String user = newUser();
        TestDevice device = full(user);
        TestDevice other = device(user);
        Sender sender = new Sender(device);
        assertThat(other.call("DELETE", "/v1/devices/" + device.id).status()).isEqualTo(204);
        assertError(sender.commit(1), 401, "revoked");
        other.pull(0);
    }

    @Test
    void itNeedsARecentSignIn() {
        TestDevice device = full(newUser());
        pass(Duration.ofMinutes(11));
        assertError(start(device, 1), 403, "sign_in_again");
    }

    @Test
    void oneThatNeverEndsIsForgotten() {
        TestDevice device = full(newUser());
        Sender sender = new Sender(device);
        String project = TestDevice.recordId();
        assertThat(sender.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        cleanup.run();
        assertThat(count("record", device)).isEqualTo(3);
        pass(Duration.ofHours(25));
        cleanup.run();
        assertThat(count("record", device)).isEqualTo(2);
        assertThat(count("link", device)).isEqualTo(1);
        assertThat(count("rotation", device)).isZero();
    }

    @Test
    void anAccountOverItsPlanCanStillChangeItsKey() {
        TestDevice device = full(newUser());
        db.sql("UPDATE account SET plan = 'pro' WHERE id = CAST(? AS uuid)").param(device.account).update();
        for (int count = 0; count < 6; count++) {
            String project = TestDevice.recordId();
            assertThat(device.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        }
        db.sql("UPDATE account SET plan = 'free' WHERE id = CAST(? AS uuid)").param(device.account).update();
        Sender sender = new Sender(device);
        for (int count = 0; count < 7; count++) {
            String project = TestDevice.recordId();
            assertThat(sender.push(List.of(TestDevice.change(project, project, 0))).status()).isEqualTo(200);
        }
        String extra = TestDevice.recordId();
        assertError(sender.push(List.of(TestDevice.change(extra, extra, 0))), 402, "limit");
        assertThat(sender.commit(1).status()).isEqualTo(200);
    }

    @Test
    void twoEndsAtOnceMakeOneChange() throws Exception {
        TestDevice device = full(newUser());
        Sender sender = new Sender(device);
        var first = CompletableFuture.supplyAsync(() -> sender.commit(1).status());
        var second = CompletableFuture.supplyAsync(() -> sender.commit(1).status());
        assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(200, 404);
    }
}
