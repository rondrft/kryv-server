package kryv.server;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;

/**
 * A whole server on this computer, with a throwaway database and a simulated GitHub, to try the client
 * and to run its tests. It ends when its input closes.
 */
public final class LocalServer {
    private LocalServer() {}

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : freePort();
        String url = "http://localhost:" + port;
        try (EmbeddedPostgres database = EmbeddedPostgres.builder().start();
                SimulatedGitHub github = new SimulatedGitHub()) {
            Map<String, Object> settings = new HashMap<>();
            settings.put("KRYV_ENV_FILE", "none");
            settings.put("server.port", port);
            settings.put("kryv.public-url", url);
            settings.put("kryv.rate-limit-factor", "1000");
            settings.put("kryv.github.client-id", SimulatedGitHub.CLIENT_ID);
            settings.put("kryv.github.client-secret", SimulatedGitHub.CLIENT_SECRET);
            settings.put("kryv.github.authorize-url", github.url() + "/authorize");
            settings.put("kryv.github.token-url", github.url() + "/token");
            settings.put("kryv.github.user-url", github.url() + "/user");
            settings.put("spring.datasource.url", database.getJdbcUrl("postgres", "postgres"));
            settings.put("spring.datasource.username", "postgres");
            settings.put("spring.datasource.password", "");
            SpringApplication application = new SpringApplication(KryvServer.class);
            application.setDefaultProperties(Map.of());
            String[] arguments = settings.entrySet().stream()
                    .map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                    .toArray(String[]::new);
            try (var context = application.run(arguments)) {
                System.out.println("READY " + url + " " + database.getJdbcUrl("postgres", "postgres"));
                while (context.isActive() && System.in.read() != -1) {
                    // Only the end of the input matters.
                }
            }
        }
    }
}
