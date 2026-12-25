package kryv.server;

import static kryv.server.TestDevice.change;
import static kryv.server.TestDevice.recordId;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

class SyncTest extends ServerTest {
    @Autowired
    private Cleanup cleanup;

    @Autowired
    private PlatformTransactionManager transactions;

    private static String contents() {
        return Secrets.encode(Secrets.random(300));
    }

    private static TestDevice withProject(String user, String project) {
        TestDevice device = device(user);
        assertThat(device.push(List.of(change(project, project, 0))).status()).isEqualTo(200);
        return device;
    }

    @Test
    void whatADevicePushesAnotherPulls() {
        String user = newUser();
        String project = recordId();
        String record = recordId();
        TestDevice first = device(user);
        TestDevice second = device(user);
        Map<String, Object> sent = change(record, project, 0);
        assertThat(first.push(List.of(change(project, project, 0), sent)).status()).isEqualTo(200);
        assertThat(first.push(List.of(change(record, project, 1))).status()).isEqualTo(200);
        JsonNode page = second.pull(0);
        assertThat(page.path("links").size()).isEqualTo(2);
        assertThat(page.path("records").size()).isEqualTo(2);
        assertThat(page.path("more").asBoolean()).isFalse();
        assertThat(page.path("head").asString()).isEqualTo(Secrets.encode(first.head));
        assertThat(second.pull(1).path("records").size()).isEqualTo(1);
        assertThat(second.pull(2).path("records").size()).isZero();
        assertThat(page.toString()).doesNotContain((String) sent.get("payload"));
    }

    @Test
    void aChangeOnTopOfAnOldRevisionIsAConflict() {
        String user = newUser();
        String project = recordId();
        TestDevice first = withProject(user, project);
        TestDevice second = device(user);
        second.catchUp();
        assertThat(first.push(List.of(change(project, project, 1))).status()).isEqualTo(200);
        TestDevice.Answer late = second.push(List.of(change(project, project, 1)));
        assertError(late, 409, "conflict");
        assertThat(late.json().path("records").get(0).path("rev").asInt()).isEqualTo(2);
        // Without having seen the last change, not even a new record is accepted.
        assertError(second.push(List.of(change(recordId(), project, 0))), 409, "chain");
        second.catchUp();
        assertThat(second.push(List.of(change(project, project, 2))).status()).isEqualTo(200);
    }

    @Test
    void onlyOneOfSeveralPushesAtTheSameTimeWins() throws Exception {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        byte[] head = device.head.clone();
        List<Callable<Integer>> pushes = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            pushes.add(() -> device.call("POST", "/v1/sync/push", Map.of(
                    "generation", 1,
                    "previous", Secrets.encode(head),
                    "link", contents(),
                    "code", Secrets.encode(Secrets.random(32)),
                    "records", List.of(change(project, project, 1)))).status());
        }
        List<Integer> results = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(6)) {
            for (var result : threads.invokeAll(pushes)) {
                results.add(result.get());
            }
        }
        assertThat(results).containsOnlyOnce(200).containsOnly(200, 409);
    }

    @Test
    void aPushIsAcceptedWholeOrNotAtAll() {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        String record = recordId();
        assertError(device.push(List.of(change(record, project, 0), change(project, project, 7))), 409, "conflict");
        assertThat(device.pull(0).path("records").size()).isEqualTo(1);
    }

    @Test
    void anAccountNeverSeesAnother() {
        String project = recordId();
        TestDevice victim = withProject(newUser(), project);
        TestDevice attacker = device(newUser());
        assertThat(attacker.pull(0).path("records").size()).isZero();
        // The same ids are other records, and tell nothing about the ones of the victim.
        assertThat(attacker.push(List.of(change(project, project, 0))).status()).isEqualTo(200);
        assertError(attacker.push(List.of(change(project, project, 5))), 409, "conflict");
        assertThat(victim.pull(0).path("records").get(0).path("rev").asInt()).isEqualTo(1);
    }

    @Test
    void thePlanLimitsTheProjects() {
        TestDevice device = device(newUser());
        List<String> projects = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            projects.add(recordId());
            assertThat(device.push(List.of(change(projects.get(i), projects.get(i), 0))).status()).isEqualTo(200);
        }
        String extra = recordId();
        TestDevice.Answer refused = device.push(List.of(change(extra, extra, 0)));
        assertError(refused, 402, "limit");
        assertThat(refused.json().path("limit").asString()).isEqualTo("projects");
        assertThat(refused.json().path("most").asInt()).isEqualTo(5);
        // What is there can still change, and a project that goes away makes room.
        String first = projects.get(0);
        assertThat(device.push(List.of(change(first, first, 1))).status()).isEqualTo(200);
        assertThat(device.push(List.of(change(first, first, 2, true, false, contents()))).status()).isEqualTo(200);
        assertThat(device.push(List.of(change(extra, extra, 0))).status()).isEqualTo(200);
        // Coming back counts again.
        assertError(device.push(List.of(change(first, first, 3))), 402, "limit");
    }

    @Test
    void aProjectCannotHideFromTheLimit() {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        String record = recordId();
        String other = recordId();
        assertError(device.push(List.of(change(record, other, 0))), 400, "invalid");
        assertThat(device.push(List.of(change(record, project, 0))).status()).isEqualTo(200);
        assertThat(device.push(List.of(change(other, other, 0))).status()).isEqualTo(200);
        assertError(device.push(List.of(change(record, other, 1))), 400, "invalid");
        assertError(device.push(List.of(change(recordId(), recordId(), 0, false, true, contents()))), 400, "invalid");
        // As history, a project would not count.
        String hidden = recordId();
        assertError(device.push(List.of(change(hidden, hidden, 0, false, true, contents()))), 400, "invalid");
        assertThat(device.push(List.of(change(project, project, 1, true, false, contents()))).status())
                .isEqualTo(200);
        assertError(device.push(List.of(change(record, project, 1))), 400, "invalid");
    }

    @Test
    void aSmallerPlanStillLetsChangeWhatIsThere() {
        TestDevice device = device(newUser());
        db.sql("UPDATE account SET plan = 'pro' WHERE id = CAST(? AS uuid)").param(device.account).update();
        List<Map<String, Object>> changes = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            String project = recordId();
            changes.add(change(project, project, 0));
        }
        assertThat(device.push(changes).status()).isEqualTo(200);
        db.sql("UPDATE account SET plan = 'free' WHERE id = CAST(? AS uuid)").param(device.account).update();
        String first = (String) changes.get(0).get("id");
        assertThat(device.push(List.of(change(first, first, 1))).status()).isEqualTo(200);
        String extra = recordId();
        assertError(device.push(List.of(change(extra, extra, 0))), 402, "limit");
    }

    @Test
    void whatIsTooLargeOrMalformedIsRefused() {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        String record = recordId();
        String large = Secrets.encode(Secrets.random(256 * 1024 + 1));
        assertError(device.push(List.of(change(record, project, 0, false, false, large))), 400, "invalid");
        assertError(device.push(List.of(change(record, project, 0, false, false, "AAAA"))), 400, "invalid");
        assertError(device.push(List.of(change(record, project, 0, false, false, null))), 400, "invalid");
        assertError(device.push(List.of(change(record, project, -1))), 400, "invalid");
        assertError(device.push(List.of()), 400, "invalid");
        assertError(device.push(List.of(change("AAAA", project, 0))), 400, "invalid");
        assertError(device.push(List.of(change("%%%", project, 0))), 400, "invalid");
        assertError(device.push(List.of(change(record, project, 0), change(record, project, 0))), 400, "invalid");
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 501; i++) {
            many.add(change(recordId(), project, 0));
        }
        assertError(device.push(many), 400, "invalid");
        Map<String, Object> huge = Map.of("previous", "A".repeat(3 * 1024 * 1024));
        assertError(device.call("POST", "/v1/sync/push", huge), 413, "too_large");
        assertError(device.call("PUT", "/v1/keys", Map.of("contents", "A".repeat(17 * 1024))), 413, "too_large");
        assertError(device.call("POST", "/v1/sync/push", List.of(1, 2)), 400, "invalid");
        assertError(device.call("GET", "/v1/sync/pull?generation=1&after=-1"), 400, "invalid");
        assertError(device.call("GET", "/v1/sync/pull?generation=1&after=x"), 400, "invalid");
        assertError(device.call("GET", "/v1/sync/pull"), 400, "invalid");
    }

    @Test
    void longChangesComeInPages() {
        String project = recordId();
        String user = newUser();
        TestDevice device = withProject(user, project);
        String large = Secrets.encode(Secrets.random(256 * 1024));
        for (int i = 0; i < 3; i++) {
            List<Map<String, Object>> changes = new ArrayList<>();
            for (int j = 0; j < 7; j++) {
                changes.add(change(recordId(), project, 0, false, false, large));
            }
            assertThat(device.push(changes).status()).isEqualTo(200);
        }
        TestDevice other = device(user);
        long after = 0;
        int records = 0;
        int pages = 0;
        boolean isMore = true;
        while (isMore) {
            JsonNode page = other.pull(after);
            after += page.path("links").size();
            records += page.path("records").size();
            isMore = page.path("more").asBoolean();
            pages++;
        }
        assertThat(records).isEqualTo(22);
        assertThat(pages).isGreaterThan(1);
        assertThat(after).isEqualTo(4);
    }

    @Test
    void thePlanDecidesHowLongPreviousValuesLast() {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        String old = recordId();
        assertThat(device.push(List.of(change(old, project, 0, false, true, contents()))).status()).isEqualTo(200);
        assertError(device.push(List.of(change(old, project, 1, false, true, contents()))), 400, "invalid");
        cleanup.run();
        assertThat(device.pull(0).path("records").size()).isEqualTo(2);
        pass(Duration.ofDays(31));
        cleanup.run();
        device.accept(device.renew());
        JsonNode page = device.pull(0);
        assertThat(page.path("records").size()).isEqualTo(1);
        assertThat(page.path("links").size()).isEqualTo(2);
    }

    @Test
    void aProjectCanStopBeingSynchronized() {
        String project = recordId();
        String record = recordId();
        TestDevice device = withProject(newUser(), project);
        assertThat(device.push(List.of(change(record, project, 0))).status()).isEqualTo(200);
        assertThat(device.push(List.of(
                                change(project, project, 1, false, false, null),
                                change(record, project, 1, false, false, null)))
                        .status())
                .isEqualTo(200);
        assertThat(device.pull(0).path("records").size()).isZero();
        JsonNode used = device.call("GET", "/v1/account").json().path("used");
        assertThat(used.path("projects").asInt()).isZero();
        // Only the links, which are never deleted.
        assertThat(used.path("bytes").asInt()).isEqualTo(300 + 3 * 128);
        assertThat(used.path("records").asInt()).isEqualTo(2);
    }

    /** The links are never deleted, so they cannot be free storage. */
    @Test
    void aLinkIsOnlyAsLargeAsItsRecordsNeed() {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        TestDevice.Answer refused = device.call("POST", "/v1/sync/push", Map.of(
                    "generation", 1,
                "previous", Secrets.encode(device.head),
                "link", Secrets.encode(Secrets.random(400)),
                "code", Secrets.encode(Secrets.random(32)),
                "records", List.of(change(project, project, 1))));
        assertError(refused, 400, "invalid");
    }

    @Test
    void theLinksCountAsStorage() {
        String project = recordId();
        TestDevice device = withProject(newUser(), project);
        db.sql("UPDATE account SET link_bytes = 52428800 WHERE id = CAST(? AS uuid)").param(device.account).update();
        assertError(device.push(List.of(change(project, project, 1))), 402, "limit");
        // A full account can still remove what it has.
        assertThat(device.push(List.of(change(project, project, 1, false, false, null))).status()).isEqualTo(200);
        db.sql("UPDATE account SET link_bytes = 104857600 WHERE id = CAST(? AS uuid)").param(device.account).update();
        assertError(device.push(List.of(change(project, project, 2, false, false, null))), 402, "limit");
    }

    @Test
    void onlyAProjectCanBeAProject() {
        String project = recordId();
        String record = recordId();
        TestDevice device = withProject(newUser(), project);
        assertThat(device.push(List.of(change(record, project, 0))).status()).isEqualTo(200);
        assertError(device.push(List.of(change(recordId(), record, 0))), 400, "invalid");
    }

    @Test
    void whatIsLeftInADeletedProjectStillCounts() {
        String project = recordId();
        String record = recordId();
        TestDevice device = withProject(newUser(), project);
        assertThat(device.push(List.of(change(record, project, 0))).status()).isEqualTo(200);
        assertThat(device.push(List.of(change(project, project, 1, true, false, contents()))).status()).isEqualTo(200);
        JsonNode used = device.call("GET", "/v1/account").json().path("used");
        assertThat(used.path("projects").asInt()).isEqualTo(1);
        assertThat(device.push(List.of(change(record, project, 1, true, false, contents()))).status()).isEqualTo(200);
        assertThat(device.call("GET", "/v1/account").json().path("used").path("projects").asInt()).isZero();
    }

    @Test
    void aBodyIsNotReadWithoutASession() {
        TestDevice stranger = new TestDevice(URL, ServerTest::now);
        assertError(stranger.postJson("/v1/sync/push", Map.of("previous", "A".repeat(4 * 1024 * 1024))), 401, "session");
        assertError(stranger.postJson("/v1/sync/push", Map.of()), 401, "session");
    }

    /** A request that was waiting for the account when its device was revoked. */
    @Test
    void aRevokedDeviceDoesNotFinishWhatItStarted() throws Exception {
        String user = newUser();
        String project = recordId();
        TestDevice stolen = withProject(user, project);
        TestDevice other = device(user);
        long[] waiting = {0};
        try (var threads = Executors.newFixedThreadPool(1)) {
            var push = new TransactionTemplate(transactions).execute(status -> {
                db.sql("SELECT id FROM account WHERE id = CAST(? AS uuid) FOR UPDATE").param(stolen.account)
                        .query((row, number) -> true).single();
                var sent = threads.submit(() -> stolen.push(List.of(change(project, project, 1))));
                for (int i = 0; i < 100 && waiting[0] == 0; i++) {
                    sleep();
                    waiting[0] = db.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                            .query(Long.class).single();
                }
                db.sql("UPDATE device SET revoked_at = now() WHERE id = CAST(? AS uuid)").param(stolen.id).update();
                return sent;
            });
            assertThat(waiting[0]).isPositive();
            assertError(push.get(20, TimeUnit.SECONDS), 401, "revoked");
        }
        assertThat(other.pull(0).path("seq").asInt()).isEqualTo(1);
    }

    private static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
