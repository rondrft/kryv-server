package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import kryv.server.security.Secrets;
import org.junit.jupiter.api.Test;

class SignInTest extends ServerTest {
    private TestDevice fresh() {
        return new TestDevice(URL, ServerTest::now);
    }

    @Test
    void aUserSignsInWithGitHub() {
        TestDevice device = device(newUser());
        TestDevice.Answer account = device.call("GET", "/v1/account");
        assertThat(account.status()).isEqualTo(200);
        assertThat(account.json().path("login").asString()).startsWith("fake-user-");
        assertThat(account.json().path("plan").asString()).isEqualTo("free");
        assertThat(account.json().path("limits").path("projects").asInt()).isEqualTo(5);
        assertThat(account.json().path("used").path("devices").asInt()).isEqualTo(1);
    }

    @Test
    void gitHubIsAskedForNothingButTheIdentity() {
        device(newUser());
        assertThat(GITHUB.seen.get("authorize"))
                .contains("code_challenge_method=S256")
                .doesNotContain("repo")
                .doesNotContain("user%3Aemail")
                .doesNotContain("read%3A");
        assertThat(GITHUB.seen.get("token")).contains("code_verifier=");
    }

    @Test
    void theAccountFollowsTheNumericIdAndNotTheName() {
        TestDevice first = device("7001:fake-old-name");
        TestDevice renamed = device("7001:fake-new-name");
        TestDevice thief = device("7002:fake-old-name");
        assertThat(renamed.account).isEqualTo(first.account);
        assertThat(thief.account).isNotEqualTo(first.account);
        assertThat(first.call("GET", "/v1/account").json().path("login").asString()).isEqualTo("fake-new-name");
    }

    @Test
    void theStateHasToBeTheOneOfThisBrowser() {
        TestDevice victim = fresh();
        TestDevice attacker = fresh();
        victim.start("github");
        String back = attacker.browse(attacker.start("github").location() + "&user=" + newUser()).location();
        // The attacker gives their own answer to the browser of the victim.
        assertThat(victim.browse(back).status()).isEqualTo(400);
        assertThat(attacker.browse(back).status()).isEqualTo(303);
        assertThat(attacker.browse(back).status()).as("works once").isEqualTo(400);
    }

    @Test
    void anInventedStateIsRefused() {
        TestDevice device = fresh();
        device.start("github");
        assertThat(device.browse("/v1/auth/github/callback?code=fake&state=" + Secrets.token()).status())
                .isEqualTo(400);
        assertThat(device.browse("/v1/auth/github/callback").status()).isEqualTo(400);
    }

    @Test
    void anInventedProviderCodeIsRefused() {
        TestDevice device = fresh();
        String back = device.browse(device.start("github").location() + "&user=" + newUser()).location();
        assertThat(device.browse(back.replaceAll("code=[^&]+", "code=fake")).status()).isEqualTo(400);
        assertThat(device.browse("/v1/auth/confirm").status()).isEqualTo(400);
    }

    @Test
    void nothingHappensWithoutAConfirmation() {
        TestDevice device = fresh();
        TestDevice.Answer page = device.reachConfirmation(newUser());
        assertThat(page.body()).contains("PC de prueba");
        TestDevice.Answer forged =
                device.submit("/v1/auth/confirm", Map.of("token", Secrets.token(), "answer", "yes"));
        assertThat(forged.status()).isEqualTo(400);
        TestDevice.Answer refused = device.submit(
                "/v1/auth/confirm", Map.of("token", TestDevice.formToken(page), "answer", "no"));
        assertThat(refused.location()).endsWith("&error=refused");
        assertThat(device.browse("/v1/auth/confirm").status()).isEqualTo(400);
    }

    @Test
    void theNameOfADeviceCannotAddMarkup() {
        TestDevice device = fresh();
        String name = "<img src=x onerror=alert(1)>";
        TestDevice.Answer started = device.start("github", name, 45678);
        String back = device.browse(started.location() + "&user=" + newUser()).location();
        TestDevice.Answer page = device.browse(device.browse(back).location());
        assertThat(page.body()).doesNotContain("<img").contains("&lt;img");
    }

    @Test
    void theAnswerGoesOnlyToThisComputer() {
        for (String port : new String[] {"80", "0", "-1", "65536", "80@evil.example", "evil.example"}) {
            TestDevice device = fresh();
            String challenge = Secrets.encode(Secrets.sha256(device.verifier));
            assertError(
                    device.browse("/v1/auth/start?provider=github&challenge=" + challenge + "&port=" + port
                            + "&state=" + device.state + "&device=PC"),
                    400,
                    "invalid");
        }
        TestDevice device = fresh();
        String challenge = Secrets.encode(Secrets.sha256(device.verifier));
        assertError(
                device.browse("/v1/auth/start?provider=github&challenge=" + challenge
                        + "&port=5000&state=a%26code%3Dother&device=PC"),
                400,
                "invalid");
    }

    @Test
    void aCodeNeedsItsVerifierAndIsBurnedWithoutIt() {
        TestDevice device = fresh();
        String code = device.approve(device.reachConfirmation(newUser()));
        String right = device.verifier;
        device.verifier = Secrets.token();
        assertError(device.exchange(code, null), 400, "code");
        device.verifier = right;
        assertError(device.exchange(code, null), 400, "code");
    }

    @Test
    void aCodeWorksOnce() {
        TestDevice device = fresh();
        String code = device.approve(device.reachConfirmation(newUser()));
        device.accept(device.exchange(code, null));
        assertError(device.exchange(code, null), 400, "code");
    }

    @Test
    void aCodeExpires() {
        TestDevice device = fresh();
        String code = device.approve(device.reachConfirmation(newUser()));
        pass(Duration.ofSeconds(61));
        assertError(device.exchange(code, null), 400, "code");
    }

    @Test
    void theDeviceHasToProveThatItHasTheKey() {
        TestDevice device = fresh();
        TestDevice other = fresh();
        String code = device.approve(device.reachConfirmation(newUser()));
        String signature = other.sign("anything");
        TestDevice.Answer answer = device.postJson(
                "/v1/auth/session",
                Map.of("code", code, "verifier", device.verifier, "key", device.publicKey(), "signature", signature));
        assertError(answer, 400, "code");
    }

    @Test
    void aKeyBelongsToOneAccount() {
        TestDevice first = device(newUser());
        TestDevice second = fresh();
        second.keys = first.keys;
        assertError(second.exchange(second.approve(second.reachConfirmation(newUser())), null), 409, "device_key");
    }

    @Test
    void theCookieIsOnlyForThisHostAndOverTls() {
        TestDevice device = fresh();
        String cookie = device.start("github").response().headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie).startsWith("__Host-").contains("Secure", "HttpOnly", "SameSite=Lax", "Path=/");
        assertThat(cookie).doesNotContain("Domain");
    }

    @Test
    void anUnknownProviderIsRefused() {
        assertError(fresh().start("other"), 404, "provider");
    }

    /** Asking again and again must not keep the code alive, nor make the sign-in look recent. */
    @Test
    void theTimeToChooseADeviceDoesNotGrow() {
        String user = newUser();
        TestDevice first = device(user);
        device(user);
        TestDevice third = fresh();
        String code = third.approve(third.reachConfirmation(user));
        assertError(third.exchange(code, null), 402, "limit");
        pass(Duration.ofMinutes(4));
        assertError(third.exchange(code, null), 402, "limit");
        pass(Duration.ofMinutes(2));
        assertError(third.exchange(code, first.id), 400, "code");
    }

    @Test
    void theSignInIsAsOldAsItsProof() {
        TestDevice device = fresh();
        TestDevice.Answer page = device.reachConfirmation(newUser());
        pass(Duration.ofMinutes(9));
        String code = device.approve(page);
        device.accept(device.exchange(code, null));
        assertThat(device.call("POST", "/v1/recovery-codes").status()).isEqualTo(200);
        pass(Duration.ofMinutes(2));
        assertError(device.call("POST", "/v1/recovery-codes"), 403, "sign_in_again");
    }

    @Test
    void closingADoorEndsTheSignInsThatAreHalfway() {
        String user = newUser();
        TestDevice owner = device(user);
        TestDevice lost = device(user);
        for (List<String> change : List.of(
                List.of("DELETE", "/v1/devices/" + lost.id), List.of("POST", "/v1/recovery-codes"))) {
            TestDevice thief = fresh();
            String code = thief.approve(thief.reachConfirmation(user));
            assertThat(owner.call(change.get(0), change.get(1)).status()).isLessThan(300);
            assertError(thief.exchange(code, null), 400, "code");
        }
    }
}
