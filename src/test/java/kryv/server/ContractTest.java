package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import kryv.server.web.Open;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;

/** What has to be true for every method, also for the ones that do not exist yet. */
@ExtendWith(OutputCaptureExtension.class)
class ContractTest extends ServerTest {
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    private final TestDevice nobody = new TestDevice(URL, ServerTest::now);

    private TestDevice.Answer plain(String method, String path) {
        return nobody.send(HttpRequest.newBuilder(URI.create(URL + path)).method(method, BodyPublishers.noBody()));
    }

    @Test
    void everythingNeedsASessionUnlessItSaysOtherwise() {
        Set<String> open = new TreeSet<>();
        mappings.getHandlerMethods().forEach((mapping, method) -> {
            String path = mapping.getPatternValues().iterator().next();
            if (!path.startsWith("/v1")) {
                return;
            }
            String verb = mapping.getMethodsCondition().getMethods().iterator().next().name();
            if (method.hasMethodAnnotation(Open.class)) {
                open.add(verb + " " + path);
                return;
            }
            String real = path.replace("{id}", UUID.randomUUID().toString()).replace("{name}", "github");
            assertError(plain(verb, real), 401, "session");
        });
        assertThat(open).containsExactlyInAnyOrder(
                "GET /v1/auth/start",
                "GET /v1/auth/{provider}/callback",
                "GET /v1/auth/confirm",
                "POST /v1/auth/confirm",
                "GET /v1/auth/passkey/options",
                "POST /v1/auth/passkey",
                "POST /v1/auth/recovery",
                "GET /v1/auth/passkey.js",
                "GET /v1/auth/style.css",
                "POST /v1/auth/session",
                "GET /v1/passkeys/add",
                "POST /v1/passkeys/options",
                "POST /v1/passkeys/finish");
    }

    @Test
    void theDocumentationHasEveryMethodAndNoOther() throws IOException {
        Set<String> real = new TreeSet<>();
        mappings.getHandlerMethods().keySet().forEach(mapping -> {
            String path = mapping.getPatternValues().iterator().next();
            if (path.startsWith("/v1")) {
                real.add(mapping.getMethodsCondition().getMethods().iterator().next().name() + " " + path);
            }
        });
        Set<String> documented = new TreeSet<>();
        try (Reader reader = Files.newBufferedReader(Path.of("docs/openapi.yaml"))) {
            Map<String, Object> document = new Yaml().load(reader);
            ((Map<?, ?>) document.get("paths")).forEach((path, methods) -> ((Map<?, ?>) methods)
                    .keySet()
                    .forEach(method -> documented.add(method.toString().toUpperCase(java.util.Locale.ROOT) + " " + path)));
        }
        assertThat(documented).isEqualTo(real);
    }

    @Test
    void everyAnswerHasTheSecurityHeaders() {
        for (TestDevice.Answer answer : new TestDevice.Answer[] {
            plain("GET", "/v1/account"), plain("GET", "/other"), nobody.start("passkey"), plain("GET", "/v1/auth/style.css")
        }) {
            var headers = answer.response().headers();
            assertThat(headers.firstValue("Content-Security-Policy").orElse("")).contains("default-src 'none'");
            assertThat(headers.allValues("Content-Security-Policy")).hasSize(1);
            assertThat(headers.firstValue("X-Content-Type-Options")).contains("nosniff");
            assertThat(headers.firstValue("Strict-Transport-Security")).isPresent();
            assertThat(headers.firstValue("Referrer-Policy")).contains("no-referrer");
            assertThat(headers.firstValue("Cache-Control").orElse("")).contains("no-store");
            assertThat(headers.firstValue("Server")).isEmpty();
        }
    }

    @Test
    void otherSitesCannotCallIt() {
        TestDevice.Answer answer = nobody.send(HttpRequest.newBuilder(URI.create(URL + "/v1/account"))
                .header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "GET")
                .method("OPTIONS", BodyPublishers.noBody()));
        assertThat(answer.response().headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertThat(answer.status()).isGreaterThanOrEqualTo(400);
    }

    @Test
    void errorsSayNothingAboutTheInside() {
        for (String path : new String[] {"/", "/error", "/actuator", "/v1", "/v1/devices/not-an-id", "/v1/../etc"}) {
            TestDevice.Answer answer = plain("GET", path);
            assertThat(answer.status()).as(path).isBetween(400, 499);
            assertThat(answer.body()).doesNotContainIgnoringCase("exception").doesNotContain("kryv.server");
        }
    }

    @Test
    void healthSaysOnlyYesOrNo() {
        for (String path : new String[] {"/health/live", "/health/ready"}) {
            TestDevice.Answer answer = plain("GET", path);
            assertThat(answer.status()).isEqualTo(200);
            assertThat(answer.body()).isEqualTo("{\"status\":\"ok\"}");
        }
        assertThat(plain("GET", "/health").status()).isEqualTo(404);
    }

    @Test
    void everyRequestHasAnIdOfTheServer(CapturedOutput output) {
        TestDevice.Answer first = nobody.send(HttpRequest.newBuilder(URI.create(URL + "/v1/account"))
                .header("Kryv-Request", "invented-outside")
                .GET());
        String id = first.response().headers().firstValue("Kryv-Request").orElse("");
        assertThat(id).matches("[A-Za-z0-9_-]{16}");
        assertThat(plain("GET", "/v1/account").response().headers().firstValue("Kryv-Request").orElse("")).isNotEqualTo(id);
        assertThat(output.getAll()).contains("request").doesNotContain("invented-outside");
    }

    @Test
    void theLogNeverHasThePathNorTheQuery(CapturedOutput output) {
        String id = UUID.randomUUID().toString();
        plain("DELETE", "/v1/devices/" + id);
        plain("GET", "/v1/auth/github/callback?code=fake-code-1&state=fake-state-1");
        plain("GET", "/fake-path-1");
        assertThat(output.getAll()).doesNotContain(id, "fake-code-1", "fake-state-1", "fake-path-1");
    }

    @Test
    void theLogHasNoTokensNorNames(CapturedOutput output) {
        String user = newUser();
        TestDevice device = device(user);
        device.call("POST", "/v1/sync/push", Map.of("wrong", device.access));
        device.renew();
        device.call("GET", "/v1/sync/pull?generation=1&after=no");
        assertThat(output.getAll())
                .doesNotContain(device.access, device.refresh, device.verifier, user.split(":")[1])
                .doesNotContain(SimulatedGitHub.CLIENT_SECRET);
    }
}
