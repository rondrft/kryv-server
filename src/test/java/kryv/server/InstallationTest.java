package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;

/** What somebody can get wrong when they install the server. */
class InstallationTest {
    private static final Map<String, String> RIGHT = Map.of(
            "KRYV_PUBLIC_URL", "https://sync.example.com",
            "KRYV_DB_URL", "jdbc:postgresql://db.example.com/kryv",
            "KRYV_DB_USER", "kryv",
            "KRYV_DB_PASSWORD", "fake-password-1");

    private static List<String> with(String name, String value) {
        Map<String, String> variables = new HashMap<>(RIGHT);
        variables.put(name, value);
        return Installation.problems(variables::get);
    }

    @Test
    void aCompleteOneIsRightAndSoIsNothingAtAll() {
        assertThat(Installation.problems(RIGHT::get)).isEmpty();
        assertThat(Installation.problems(name -> null)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "KRYV_PUBLIC_URL, http://sync.example.com",
        "KRYV_PUBLIC_URL, https://sync.example.com/",
        "KRYV_PUBLIC_URL, not an address",
        "KRYV_DB_URL, postgres://db.example.com/kryv",
        "KRYV_DB_URL, ''",
        "KRYV_DB_USER, ''",
        "KRYV_DB_PASSWORD, ''",
        "KRYV_GITHUB_CLIENT_ID, fake-id",
        "KRYV_DB_URL, jdbc:postgresql:kryv",
        "KRYV_DB_URL, jdbc:postgresql://kryv:fake-secret@db.example.com/kryv",
        "KRYV_BIND, ''",
        "KRYV_BIND, ' '",
        "KRYV_FORWARD_HEADERS, ''",
        "KRYV_PORT, 0",
        "KRYV_PORT, 99999999999999",
        "KRYV_DB_CONNECTIONS, many",
        "KRYV_CONNECTIONS, 1",
        "KRYV_FORWARD_HEADERS, framework",
        "KRYV_MIGRATE, never"
    })
    void eachMistakeIsNamed(String name, String value) {
        List<String> problems = with(name, value);
        assertThat(problems).isNotEmpty();
        assertThat(problems).noneMatch(problem -> problem.contains("fake-secret"));
        assertThat(String.join("\n", problems)).contains(name.replace("_ID", ""));
    }

    @Test
    void allTheMistakesComeAtOnceAndWithoutTheirValues() {
        Map<String, String> wrong = Map.of(
                "KRYV_PUBLIC_URL", "https://sync.example.com/fake-secret-1",
                "KRYV_DB_URL", "jdbc:postgresql://db/kryv?password=fake-secret-2",
                "KRYV_PORT", "fake-secret-3",
                "KRYV_GITHUB_CLIENT_SECRET", "fake-secret-4");
        List<String> problems = Installation.problems(wrong::get);
        assertThat(problems).hasSizeGreaterThanOrEqualTo(6);
        assertThat(String.join("\n", problems)).doesNotContain("fake-secret");
    }

    @Test
    void anOpenServerNeedsToKnowItsAddress() {
        assertThat(Installation.problems(Map.of("KRYV_BIND", "0.0.0.0")::get)).hasSize(1);
        assertThat(Installation.problems(Map.of("KRYV_BIND", "127.0.0.1")::get)).isEmpty();
    }

    @Test
    void secretsCanBeFilesAndTheCheckReadsThem(@TempDir Path folder) throws IOException {
        Files.writeString(folder.resolve("KRYV_GITHUB_CLIENT_SECRET"), "fake-secret-1\n");
        SpringApplication application = new SpringApplication(KryvServer.class);
        String secrets = "--KRYV_SECRETS=" + folder.toString().replace('\\', '/');
        // Whoever runs the tests can have a file of their own.
        assertThatThrownBy(() -> application.run(secrets, "--KRYV_ENV_FILE=none").close())
                .isInstanceOf(Installation.Wrong.class)
                .hasMessageContaining("KRYV_GITHUB_CLIENT_ID is missing")
                .hasMessageNotContaining("fake-secret-1");
    }

    @Test
    void aSecretThatLooksLikeAVariableIsNotShown(@TempDir Path folder) throws IOException {
        Files.writeString(folder.resolve("KRYV_DB_PASSWORD"), "fake-secret-1${missing}\n");
        SpringApplication application = new SpringApplication(KryvServer.class);
        String secrets = "--KRYV_SECRETS=" + folder.toString().replace('\\', '/');
        String url = "--KRYV_PUBLIC_URL=https://sync.example.com";
        assertThatThrownBy(() -> application.run(secrets, url, "--KRYV_ENV_FILE=none").close())
                .isInstanceOf(Installation.Wrong.class)
                .hasMessageContaining("KRYV_DB_PASSWORD cannot have ${ in it")
                .hasMessageNotContaining("fake-secret-1")
                .hasNoCause();
    }
}
