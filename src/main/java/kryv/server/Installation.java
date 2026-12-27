package kryv.server;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;

/**
 * Checks what the installation configures before anything starts, and names every variable that is wrong at
 * once. It never repeats a value, because a secret can end up in the wrong variable.
 */
public final class Installation {
    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
    private static final String DATABASE = "jdbc:postgresql://";
    private static final List<String> NEVER_EMPTY = List.of(
            "KRYV_BIND", "KRYV_PORT", "KRYV_DB_CONNECTIONS", "KRYV_CONNECTIONS", "KRYV_FORWARD_HEADERS", "KRYV_MIGRATE");

    private Installation() {}

    /** What is wrong, one line for each problem. Takes a function that reads a variable, or null. */
    static List<String> problems(UnaryOperator<String> variables) {
        List<String> found = new ArrayList<>();
        UnaryOperator<String> read = name -> {
            String value = variables.apply(name);
            if (value == null) {
                return "";
            }
            // It would be taken for the name of another variable, and the error would show all of it.
            String problem = name + " cannot have ${ in it";
            if (value.contains("${") && !found.contains(problem)) {
                found.add(problem);
            }
            return value.strip();
        };
        // Empty is not the same as missing: the address would be every one of this computer, for example.
        for (String name : NEVER_EMPTY) {
            String value = variables.apply(name);
            if (value != null && value.isBlank()) {
                found.add(name + " is empty: give it a value, or remove it to use the usual one");
            }
        }
        String url = read.apply("KRYV_PUBLIC_URL");
        boolean isPublic = !url.isEmpty() && !isLocal(url);
        String bind = read.apply("KRYV_BIND");
        if (url.isEmpty() && !bind.isEmpty() && !LOCAL.contains(bind)) {
            found.add("KRYV_PUBLIC_URL is missing, and KRYV_BIND lets other computers connect");
        }
        if (!url.isEmpty() && !Settings.isOrigin(url)) {
            found.add("KRYV_PUBLIC_URL has to be an https origin in lower case, such as https://sync.example.com, "
                    + "without a path, a final slash or the usual port. Only localhost can use http");
        }

        String database = read.apply("KRYV_DB_URL");
        if (!database.isEmpty() && !database.startsWith(DATABASE)) {
            found.add("KRYV_DB_URL has to start with " + DATABASE);
        }
        if (database.contains("password=") || server(database).contains("@")) {
            found.add("KRYV_DB_URL has a password: put it in KRYV_DB_PASSWORD, because errors can show the address");
        }
        if (isPublic) {
            for (String name : List.of("KRYV_DB_URL", "KRYV_DB_USER", "KRYV_DB_PASSWORD")) {
                if (read.apply(name).isEmpty()) {
                    found.add(name + " is missing");
                }
            }
        }

        boolean hasId = !read.apply("KRYV_GITHUB_CLIENT_ID").isEmpty();
        boolean hasSecret = !read.apply("KRYV_GITHUB_CLIENT_SECRET").isEmpty();
        if (hasId != hasSecret) {
            found.add((hasId ? "KRYV_GITHUB_CLIENT_SECRET" : "KRYV_GITHUB_CLIENT_ID")
                    + " is missing: both are needed, or neither");
        }

        number(found, "KRYV_PORT", read.apply("KRYV_PORT"), 1, 65_535);
        number(found, "KRYV_DB_CONNECTIONS", read.apply("KRYV_DB_CONNECTIONS"), 2, 500);
        number(found, "KRYV_CONNECTIONS", read.apply("KRYV_CONNECTIONS"), 10, 100_000);
        choice(found, "KRYV_FORWARD_HEADERS", read.apply("KRYV_FORWARD_HEADERS"), Set.of("none", "native"));
        choice(found, "KRYV_MIGRATE", read.apply("KRYV_MIGRATE"), Set.of("auto", "check"));
        return found;
    }

    /** The part of the address with the names of the servers, where some programs accept a user too. */
    private static String server(String database) {
        String rest = database.startsWith(DATABASE) ? database.substring(DATABASE.length()) : database;
        return rest.split("[/?]", 2)[0];
    }

    private static boolean isLocal(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null && LOCAL.contains(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void number(List<String> found, String name, String text, int least, int most) {
        if (text.isEmpty()) {
            return;
        }
        boolean isRight = text.matches("[0-9]{1,6}") && Integer.parseInt(text) >= least && Integer.parseInt(text) <= most;
        if (!isRight) {
            found.add(name + " has to be a number from " + least + " to " + most);
        }
    }

    private static void choice(List<String> found, String name, String text, Set<String> choices) {
        if (!text.isEmpty() && !choices.contains(text)) {
            found.add(name + " has to be one of: " + String.join(", ", choices.stream().sorted().toList()));
        }
    }

    /** Runs once the environment, the file `.env` and the mounted files were read. */
    public static final class Check implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {
        @Override
        public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
            List<String> problems = problems(name -> written(event.getEnvironment(), name));
            if (!problems.isEmpty()) {
                throw new Wrong(problems);
            }
        }
    }

    /** The value as it is, because looking for other variables inside can fail with an error that shows it. */
    private static String written(ConfigurableEnvironment environment, String name) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            Object value = source.getProperty(name);
            if (value != null) {
                return value.toString();
            }
        }
        return null;
    }

    /** The server cannot start like this. */
    static final class Wrong extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Wrong(List<String> problems) {
            super("- " + String.join("\n- ", problems));
        }
    }

    /** Shows the problems without a stack trace. */
    static final class Analyzer extends AbstractFailureAnalyzer<Wrong> {
        @Override
        protected FailureAnalysis analyze(Throwable root, Wrong cause) {
            return new FailureAnalysis(
                    "The configuration is not right:\n\n" + cause.getMessage(),
                    "Set these variables in the environment, or as files in the folder of KRYV_SECRETS. "
                            + "docs/deployment.md describes all of them.",
                    cause);
        }
    }
}
