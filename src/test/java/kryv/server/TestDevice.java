package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kryv.server.security.DeviceSignature;
import kryv.server.security.Secrets;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A client written for the tests, with its browser. */
final class TestDevice {
    static final JsonMapper JSON = JsonMapper.shared();
    private static final Pattern FORM_TOKEN = Pattern.compile("name=\"token\" value=\"([^\"]+)\"");

    record Answer(int status, String body, HttpResponse<String> response) {
        JsonNode json() {
            return JSON.readTree(body);
        }

        String location() {
            return response.headers().firstValue("Location").orElse("");
        }
    }

    final HttpClient http = HttpClient.newHttpClient();
    final String url;
    final LongSupplier clock;
    KeyPair keys = newKeys();
    String verifier = Secrets.token();
    final String state = Secrets.token();
    String cookie = "";
    String access;
    String refresh;
    String id;
    String account;
    long generation = 1;
    long seq;
    byte[] head = new byte[32];

    TestDevice(String url, LongSupplier clock) {
        this.url = url;
        this.clock = clock;
    }

    static KeyPair newKeys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String publicKey() {
        byte[] encoded = keys.getPublic().getEncoded();
        return Secrets.encode(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length));
    }

    String sign(String message) {
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(keys.getPrivate());
            signer.update(message.getBytes(StandardCharsets.UTF_8));
            return Secrets.encode(signer.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    Answer send(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.build(), BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.body(), response);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // The browser.

    Answer browse(String target) {
        String full = target.startsWith("http") ? target : url + target;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(full));
        if (full.startsWith(url) && !cookie.isEmpty()) {
            request.header("Cookie", cookie);
        }
        return keepCookie(send(request.GET()));
    }

    Answer submit(String path, Map<String, String> form) {
        StringBuilder body = new StringBuilder();
        form.forEach((name, value) -> body.append(body.isEmpty() ? "" : "&")
                .append(name)
                .append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return keepCookie(send(HttpRequest.newBuilder(URI.create(url + path))
                .header("Cookie", cookie)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString(body.toString()))));
    }

    Answer postJson(String path, Object body) {
        return send(HttpRequest.newBuilder(URI.create(url + path))
                .header("Cookie", cookie)
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }

    private Answer keepCookie(Answer answer) {
        answer.response().headers().firstValue("Set-Cookie").ifPresent(it -> cookie = it.split(";")[0]);
        return answer;
    }

    Answer start(String provider) {
        return start(provider, "PC de prueba", 45678);
    }

    Answer start(String provider, String name, int port) {
        return browse("/v1/auth/start?provider=" + provider + "&challenge="
                + Secrets.encode(Secrets.sha256(verifier)) + "&port=" + port + "&state=" + state + "&device="
                + URLEncoder.encode(name, StandardCharsets.UTF_8));
    }

    /** Goes through GitHub up to the page that asks for a confirmation. */
    Answer reachConfirmation(String user) {
        Answer toGitHub = start("github");
        assertThat(toGitHub.status()).as(toGitHub.body()).isEqualTo(303);
        Answer back = browse(toGitHub.location() + "&user=" + user);
        Answer returned = browse(back.location());
        assertThat(returned.status()).as(returned.body()).isEqualTo(303);
        return browse(returned.location());
    }

    static String formToken(Answer page) {
        Matcher matcher = FORM_TOKEN.matcher(page.body());
        assertThat(matcher.find()).as(page.body()).isTrue();
        return matcher.group(1);
    }

    /** Accepts the confirmation and returns the code that reaches the application. */
    String approve(Answer page) {
        Answer answer = submit("/v1/auth/confirm", Map.of("token", formToken(page), "answer", "yes"));
        assertThat(answer.status()).as(answer.body()).isEqualTo(303);
        assertThat(answer.location()).startsWith("http://127.0.0.1:45678/callback?state=" + state + "&code=");
        return answer.location().replaceAll(".*code=", "");
    }

    Answer exchange(String code, String replace) {
        Map<String, Object> body = new HashMap<>();
        body.put("code", code);
        body.put("verifier", verifier);
        body.put("key", publicKey());
        body.put("signature", sign(DeviceSignature.registration(url, code, publicKey())));
        body.put("replace", replace);
        return postJson("/v1/auth/session", body);
    }

    void signIn(String user) {
        accept(exchange(approve(reachConfirmation(user)), null));
    }

    void accept(Answer session) {
        assertThat(session.status()).as(session.body()).isEqualTo(200);
        access = session.json().path("access").asString();
        refresh = session.json().path("refresh").asString();
        id = session.json().path("device").asString();
        account = session.json().path("account").asString();
    }

    // Signed requests.

    /** A request that can be changed before sending it, to attack the server. */
    final class Signed {
        final String method;
        final String target;
        final byte[] body;
        String token = access;
        String time = String.valueOf(clock.getAsLong());
        String nonce = Secrets.encode(Secrets.random(16));
        String origin = url;
        String signature;

        Signed(String method, String target, byte[] body) {
            this.method = method;
            this.target = target;
            this.body = body;
        }

        Signed sign() {
            signature = TestDevice.this.sign(
                    DeviceSignature.request(origin, method, target, body, time, nonce, token));
            return this;
        }

        Answer send() {
            return send(method, target, body);
        }

        Answer send(String method, String target, byte[] body) {
            return TestDevice.this.send(HttpRequest.newBuilder(URI.create(url + target))
                    .header("Authorization", "Bearer " + token)
                    .header("Kryv-Time", time)
                    .header("Kryv-Nonce", nonce)
                    .header("Kryv-Signature", signature)
                    .header("Content-Type", "application/json")
                    .method(method, BodyPublishers.ofByteArray(body)));
        }
    }

    Signed prepare(String method, String target, Object body) {
        byte[] bytes = body == null ? new byte[0] : JSON.writeValueAsBytes(body);
        return new Signed(method, target, bytes);
    }

    Answer call(String method, String target, Object body) {
        return prepare(method, target, body).sign().send();
    }

    Answer call(String method, String target) {
        return call(method, target, null);
    }

    Answer renew() {
        Signed request = prepare("POST", "/v1/auth/renew", null);
        request.token = refresh;
        return request.sign().send();
    }

    // Synchronization. The contents are random, because the server cannot tell.

    static String recordId() {
        return Secrets.encode(Secrets.random(16));
    }

    static Map<String, Object> change(String id, String project, long base) {
        return change(id, project, base, false, false, Secrets.encode(Secrets.random(300)));
    }

    static Map<String, Object> change(
            String id, String project, long base, boolean isDeleted, boolean isHistory, String payload) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("id", id);
        change.put("project", project);
        change.put("base", base);
        change.put("deleted", isDeleted);
        change.put("history", isHistory);
        change.put("payload", payload);
        return change;
    }

    Answer push(List<Map<String, Object>> changes) {
        return push("/v1/sync/push", changes);
    }

    Answer push(String path, List<Map<String, Object>> changes) {
        byte[] link = Secrets.random(100);
        byte[] code = Secrets.random(32);
        Answer answer = call("POST", path, Map.of(
                "generation", generation,
                "previous", Secrets.encode(head),
                "link", Secrets.encode(link),
                "code", Secrets.encode(code),
                "records", changes));
        if (answer.status() == 200) {
            seq = answer.json().path("seq").asLong();
            head = Secrets.sha256(link, code);
            assertThat(answer.json().path("head").asString()).isEqualTo(Secrets.encode(head));
        }
        return answer;
    }

    JsonNode pull(long after) {
        Answer answer = call("GET", "/v1/sync/pull?generation=" + generation + "&after=" + after);
        assertThat(answer.status()).as(answer.body()).isEqualTo(200);
        return answer.json();
    }

    /** Receives everything, without looking at it. */
    void catchUp() {
        JsonNode page = pull(seq);
        seq = page.path("seq").asLong();
        head = Secrets.decode(page.path("head").asString()).orElseThrow();
    }
}
