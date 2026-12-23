package kryv.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import kryv.server.security.Secrets;

/**
 * What the server uses of GitHub: the page that asks the user, the exchange of the code and the
 * profile. Anyone can be anyone here, so it listens only on this computer.
 */
public final class SimulatedGitHub implements AutoCloseable {
    public static final String CLIENT_ID = "fake-client-id";
    public static final String CLIENT_SECRET = "fake-client-secret";

    private record Grant(String user, String challenge, String redirect) {}

    private final HttpServer server;
    private final Map<String, Grant> codes = new ConcurrentHashMap<>();
    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    /** The last request to each path, to check what the server sends. */
    public final Map<String, String> seen = new ConcurrentHashMap<>();

    public SimulatedGitHub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/authorize", this::authorize);
        server.createContext("/token", this::token);
        server.createContext("/user", this::user);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void authorize(HttpExchange exchange) throws IOException {
        String raw = exchange.getRequestURI().getRawQuery();
        seen.put("authorize", raw);
        Map<String, String> query = form(raw);
        if (!CLIENT_ID.equals(query.get("client_id")) || !"S256".equals(query.get("code_challenge_method"))) {
            answer(exchange, 400, "text/plain", "wrong client or no PKCE");
            return;
        }
        String user = query.get("user");
        if (user == null) {
            StringBuilder page = new StringBuilder("<!doctype html><title>Simulated GitHub</title><h1>Sign in as</h1>");
            for (String name : new String[] {"1001:fake-ana", "1002:fake-luis"}) {
                page.append("<p><a href=\"/authorize?").append(raw.replace("&", "&amp;")).append("&amp;user=").append(name)
                        .append("\">").append(name).append("</a>");
            }
            answer(exchange, 200, "text/html", page.toString());
            return;
        }
        String code = Secrets.token();
        codes.put(code, new Grant(user, query.get("code_challenge"), query.get("redirect_uri")));
        exchange.getResponseHeaders()
                .set("Location", query.get("redirect_uri") + "?code=" + code + "&state=" + query.get("state"));
        answer(exchange, 302, "text/plain", "");
    }

    private void token(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        seen.put("token", raw);
        Map<String, String> body = form(raw);
        Grant grant = codes.remove(body.getOrDefault("code", ""));
        boolean isRight = grant != null
                && CLIENT_ID.equals(body.get("client_id"))
                && CLIENT_SECRET.equals(body.get("client_secret"))
                && grant.redirect().equals(body.get("redirect_uri"))
                && Secrets.encode(Secrets.sha256(body.getOrDefault("code_verifier", ""))).equals(grant.challenge());
        if (!isRight) {
            answer(exchange, 200, "application/json", "{\"error\":\"bad_verification_code\"}");
            return;
        }
        String token = "fake_" + Secrets.token();
        tokens.put(token, grant.user());
        answer(exchange, 200, "application/json", "{\"access_token\":\"" + token + "\",\"scope\":\"\",\"token_type\":\"bearer\"}");
    }

    private void user(HttpExchange exchange) throws IOException {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        String user = tokens.get(header == null ? "" : header.replace("Bearer ", ""));
        if (user == null) {
            answer(exchange, 401, "application/json", "{}");
            return;
        }
        String[] parts = user.split(":", 2);
        answer(exchange, 200, "application/json", "{\"id\":" + parts[0] + ",\"login\":\"" + parts[1] + "\"}");
    }

    private static Map<String, String> form(String text) {
        Map<String, String> values = new HashMap<>();
        for (String pair : text.split("&")) {
            String[] parts = pair.split("=", 2);
            values.put(parts[0], parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return values;
    }

    private static void answer(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
