package kryv.server.auth;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import kryv.server.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * GitHub as an OAuth application, without any scope: that is enough to read the public profile. It is
 * not OpenID Connect, so there is no identity token and nothing repeats the nonce. The state, the
 * cookie and PKCE do that work.
 */
@Component
class GitHubProvider implements OAuthProvider {
    private static final Logger LOG = LoggerFactory.getLogger(GitHubProvider.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int LARGEST_ANSWER = 256 * 1024;

    private final Settings.GitHub settings;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    GitHubProvider(Settings settings, JsonMapper json) {
        this.settings = settings.github();
        this.json = json;
    }

    @Override
    public String name() {
        return "github";
    }

    @Override
    public boolean isEnabled() {
        return !settings.clientId().isEmpty() && !settings.clientSecret().isEmpty();
    }

    @Override
    public URI authorize(String state, String nonce, String challenge, URI redirect) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("client_id", settings.clientId());
        query.put("redirect_uri", redirect.toString());
        query.put("state", state);
        query.put("code_challenge", challenge);
        query.put("code_challenge_method", "S256");
        query.put("allow_signup", "false");
        return URI.create(settings.authorizeUrl() + "?" + form(query));
    }

    @Override
    public Optional<Identity> identify(String code, String verifier, URI redirect) {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("client_id", settings.clientId());
        body.put("client_secret", settings.clientSecret());
        body.put("code", code);
        body.put("redirect_uri", redirect.toString());
        body.put("code_verifier", verifier);
        HttpRequest exchange = HttpRequest.newBuilder(settings.tokenUrl())
                .timeout(TIMEOUT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(body)))
                .build();
        return send(exchange)
                .map(answer -> answer.path("access_token").asString(""))
                .filter(token -> token.matches("[A-Za-z0-9_.-]{1,512}"))
                .flatMap(this::user);
    }

    private Optional<Identity> user(String token) {
        HttpRequest request = HttpRequest.newBuilder(settings.userUrl())
                .timeout(TIMEOUT)
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + token)
                .header("User-Agent", "kryv-server")
                .GET()
                .build();
        return send(request).flatMap(GitHubProvider::identity);
    }

    /** Reads only an integer: a text or a decimal could be read as the id of somebody else. */
    static Optional<Identity> identity(JsonNode user) {
        JsonNode id = user.path("id");
        String login = user.path("login").asString("");
        if (!id.isIntegralNumber()
                || !id.canConvertToLong()
                || id.asLong() <= 0
                || !login.matches("[A-Za-z0-9_-]{1,64}(\\[bot\\])?")) {
            return Optional.empty();
        }
        return Optional.of(new Identity(id.asLong(), login, Optional.empty()));
    }

    private Optional<JsonNode> send(HttpRequest request) {
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                byte[] bytes = body.readNBytes(LARGEST_ANSWER + 1);
                if (response.statusCode() != 200 || bytes.length > LARGEST_ANSWER) {
                    LOG.warn("GitHub answered {} with {} bytes", response.statusCode(), bytes.length);
                    return Optional.empty();
                }
                return Optional.of(json.readTree(bytes));
            }
        } catch (IOException | JacksonException e) {
            LOG.warn("GitHub could not be asked: {}", e.getClass().getSimpleName());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static String form(Map<String, String> values) {
        return values.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
