package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class PasskeyTest extends ServerTest {
    private static String ticket(TestDevice device) {
        TestDevice.Answer begin = device.call("POST", "/v1/passkeys", Map.of("name", "Fake key"));
        assertThat(begin.status()).as(begin.body()).isEqualTo(200);
        String url = begin.json().path("url").asString();
        assertThat(url).startsWith(URL + "/v1/passkeys/add#");
        return url.substring(url.indexOf('#') + 1);
    }

    private static JsonNode options(TestDevice device, String ticket) {
        return device.postJson("/v1/passkeys/options", Map.of("ticket", ticket)).json();
    }

    private static TestDevice.Answer finish(TestDevice device, String ticket, String credential) {
        return device.postJson("/v1/passkeys/finish", Map.of("ticket", ticket, "credential", credential));
    }

    private static SoftwareAuthenticator add(TestDevice device) {
        SoftwareAuthenticator key = new SoftwareAuthenticator(URL);
        String ticket = ticket(device);
        JsonNode options = options(device, ticket);
        key.user = Secrets.decode(options.path("user").path("id").asString()).orElseThrow();
        TestDevice.Answer answer = finish(device, ticket, key.create(options.path("challenge").asString()));
        assertThat(answer.status()).as(answer.body()).isEqualTo(204);
        return key;
    }

    private static String challenge(TestDevice device) {
        assertThat(device.start("passkey").status()).isEqualTo(200);
        return device.browse("/v1/auth/passkey/options").json().path("challenge").asString();
    }

    private static TestDevice.Answer use(TestDevice device, String credential) {
        return device.postJson("/v1/auth/passkey", Map.of("credential", credential));
    }

    private static TestDevice fresh() {
        return new TestDevice(URL, ServerTest::now);
    }

    @Test
    void aUserSignsInWithAPasskey() {
        TestDevice first = device(newUser());
        SoftwareAuthenticator key = add(first);
        assertThat(first.call("GET", "/v1/passkeys").json().path("passkeys").size()).isEqualTo(1);
        TestDevice second = fresh();
        TestDevice.Answer used = use(second, key.get(challenge(second)));
        assertThat(used.status()).as(used.body()).isEqualTo(200);
        String next = used.json().path("next").asString();
        second.accept(second.exchange(second.approve(second.browse(next)), null));
        assertThat(second.account).isEqualTo(first.account);
    }

    @Test
    void aPasskeyConfirmsWhoIsThere() {
        TestDevice device = device(newUser());
        SoftwareAuthenticator key = add(device);
        pass(Duration.ofMinutes(11));
        assertError(device.call("POST", "/v1/recovery-codes"), 403, "sign_in_again");
        String before = device.id;
        String next = use(device, key.get(challenge(device))).json().path("next").asString();
        device.accept(device.exchange(device.approve(device.browse(next)), null));
        assertThat(device.id).isEqualTo(before);
        assertThat(device.call("POST", "/v1/recovery-codes").status()).isEqualTo(200);
    }

    @Test
    void anAnswerForAnythingElseIsRefused() {
        TestDevice owner = device(newUser());
        SoftwareAuthenticator key = add(owner);
        TestDevice device = fresh();
        String challenge = challenge(device);
        assertError(use(device, key.get(Secrets.token())), 400, "passkey");

        key.origin = "https://evil.example";
        assertError(use(device, key.get(challenge)), 400, "passkey");
        key.origin = URL;
        key.site = "evil.example";
        assertError(use(device, key.get(challenge)), 400, "passkey");
        key.site = "localhost";
        key.isVerified = false;
        assertError(use(device, key.get(challenge)), 400, "passkey");
        key.isVerified = true;
        byte[] right = key.user;
        key.user = Secrets.random(16);
        assertError(use(device, key.get(challenge)), 400, "passkey");
        key.user = right;
        SoftwareAuthenticator unknown = new SoftwareAuthenticator(URL);
        unknown.user = right;
        assertError(use(device, unknown.get(challenge)), 400, "passkey");
        assertError(use(device, "{}"), 400, "passkey");
        assertError(use(device, "not json"), 400, "passkey");
        String full = key.get(challenge);
        for (String part : List.of("rawId", "clientDataJSON", "authenticatorData", "signature", "response")) {
            assertError(use(device, full.replace("\"" + part + "\"", "\"other\"")), 400, "passkey");
        }

        String answer = key.get(challenge);
        assertThat(use(device, answer).status()).isEqualTo(200);
        assertError(use(device, answer), 400, "invalid");
        TestDevice other = fresh();
        challenge(other);
        assertError(use(other, answer), 400, "passkey");
    }

    @Test
    void aCopiedPasskeyIsNoticed() {
        TestDevice owner = device(newUser());
        SoftwareAuthenticator key = add(owner);
        key.count = 10;
        TestDevice device = fresh();
        assertThat(use(device, key.get(challenge(device))).status()).isEqualTo(200);
        key.count = 3;
        TestDevice thief = fresh();
        assertError(use(thief, key.get(challenge(thief))), 400, "passkey");
        long noticed = db.sql("SELECT count(*) FROM security_event WHERE kind = 'PASSKEY_CLONED' AND account_id = CAST(? AS uuid)")
                .param(owner.account)
                .query(Long.class)
                .single();
        assertThat(noticed).isEqualTo(1);
    }

    @Test
    void aTicketAddsOnePasskeyAndExpires() {
        TestDevice device = device(newUser());
        String ticket = ticket(device);
        String challenge = options(device, ticket).path("challenge").asString();
        SoftwareAuthenticator key = new SoftwareAuthenticator(URL);
        for (String wrong : List.of("{}", "null", "[]", key.create(challenge).replace("attestationObject", "other"))) {
            assertError(finish(device, ticket, wrong), 400, "passkey");
        }
        assertThat(finish(device, ticket, key.create(challenge)).status()).isEqualTo(204);
        SoftwareAuthenticator second = new SoftwareAuthenticator(URL);
        assertError(finish(device, ticket, second.create(challenge)), 400, "passkey");

        String late = ticket(device);
        pass(Duration.ofMinutes(6));
        assertError(device.postJson("/v1/passkeys/options", Map.of("ticket", late)), 400, "passkey");
    }

    @Test
    void aRevokedDeviceLeavesNoPasskeyBehind() {
        String user = newUser();
        TestDevice first = device(user);
        TestDevice stolen = device(user);
        String ticket = ticket(stolen);
        String challenge = options(stolen, ticket).path("challenge").asString();
        assertThat(first.call("DELETE", "/v1/devices/" + stolen.id).status()).isEqualTo(204);
        assertError(finish(stolen, ticket, new SoftwareAuthenticator(URL).create(challenge)), 400, "passkey");
    }

    @Test
    void aPasskeyIsNotRegisteredTwice() {
        SoftwareAuthenticator key = add(device(newUser()));
        TestDevice attacker = device(newUser());
        String ticket = ticket(attacker);
        String challenge = options(attacker, ticket).path("challenge").asString();
        assertError(finish(attacker, ticket, key.create(challenge)), 400, "passkey");
    }

    @Test
    void anAccountCannotLoseEveryWayIn() {
        TestDevice device = device(newUser());
        assertError(device.call("DELETE", "/v1/providers/github"), 409, "last_way_in");
        add(device);
        assertError(device.call("DELETE", "/v1/providers/github"), 409, "last_way_in");
        assertThat(device.call("POST", "/v1/recovery-codes").json().path("codes").size()).isEqualTo(8);
        assertThat(device.call("DELETE", "/v1/providers/github").status()).isEqualTo(204);
        String only = device.call("GET", "/v1/passkeys").json().path("passkeys").get(0).path("id").asString();
        assertError(device.call("DELETE", "/v1/passkeys/" + only), 409, "last_way_in");
        add(device);
        add(device);
        assertThat(device.call("DELETE", "/v1/passkeys/" + only).status()).isEqualTo(204);
        assertError(device.call("DELETE", "/v1/passkeys/" + UUID.randomUUID()), 404, "not_found");
        String foreign = device.call("GET", "/v1/passkeys").json().path("passkeys").get(0).path("id").asString();
        assertError(device(newUser()).call("DELETE", "/v1/passkeys/" + foreign), 404, "not_found");
        assertThat(device.call("GET", "/v1/passkeys").json().path("passkeys")).hasSize(2);
    }

    @Test
    void aRecoveryCodeSignsInOnce() {
        TestDevice owner = device(newUser());
        List<String> codes = owner.call("POST", "/v1/recovery-codes").json().path("codes").valueStream()
                .map(JsonNode::asString)
                .toList();
        TestDevice device = fresh();
        device.start("recovery");
        TestDevice.Answer done = device.submit(
                "/v1/auth/recovery", Map.of("code", codes.get(0).toLowerCase(java.util.Locale.ROOT).replace("-", " ")));
        assertThat(done.status()).isEqualTo(303);
        device.accept(device.exchange(device.approve(device.browse(done.location())), null));
        assertThat(device.account).isEqualTo(owner.account);

        TestDevice again = fresh();
        again.start("recovery");
        assertThat(again.submit("/v1/auth/recovery", Map.of("code", codes.get(0))).status()).isEqualTo(400);
        // Outside a sign-in, a code is not even looked at.
        TestDevice outside = fresh();
        outside.start("passkey");
        assertThat(outside.submit("/v1/auth/recovery", Map.of("code", codes.get(1))).status()).isEqualTo(400);
        assertThat(owner.call("GET", "/v1/account").json().path("recoveryCodes").asInt()).isEqualTo(7);
        // New codes replace the old ones.
        assertThat(owner.call("POST", "/v1/recovery-codes").status()).isEqualTo(200);
        assertThat(again.submit("/v1/auth/recovery", Map.of("code", codes.get(2))).status()).isEqualTo(400);
    }

    @Test
    void ticketsAskedInAdvanceDoNotPassTheLimit() {
        TestDevice device = device(newUser());
        List<String> tickets = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tickets.add(ticket(device));
        }
        for (int i = 0; i < 21; i++) {
            String challenge = options(device, tickets.get(i)).path("challenge").asString();
            TestDevice.Answer answer = finish(device, tickets.get(i), new SoftwareAuthenticator(URL).create(challenge));
            assertThat(answer.status()).isEqualTo(i < 20 ? 204 : 402);
        }
    }

    /** Each of them used to need two connections, so together they stopped the server. */
    @Test
    void manyCopiedPasskeysDoNotStopTheServer() throws Exception {
        TestDevice owner = device(newUser());
        SoftwareAuthenticator key = add(owner);
        key.count = 10;
        TestDevice device = fresh();
        assertThat(use(device, key.get(challenge(device))).status()).isEqualTo(200);
        key.count = 3;
        TestDevice thief = fresh();
        String copied = key.get(challenge(thief));
        List<Callable<Integer>> uses = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            uses.add(() -> use(thief, copied).status());
        }
        long start = System.nanoTime();
        try (var threads = Executors.newFixedThreadPool(40)) {
            for (var result : threads.invokeAll(uses)) {
                assertThat(result.get()).isEqualTo(400);
            }
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
    }
}
