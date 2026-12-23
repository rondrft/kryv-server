package kryv.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SettingsTest {
    private static Settings with(String url) {
        Settings.Plan plan = new Settings.Plan(1, 1, Duration.ofDays(1), 1, 1);
        return new Settings(URI.create(url), null, Map.of("free", plan, "pro", plan), 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://kryv.example", "https://kryv.example/", "https://kryv.example/api", "https://user@kryv.example",
        "https://kryv.example?x=1", "ftp://localhost", "https://Kryv.example", "https://kryv.example:443", "http://localhost:80"
    })
    void thePublicUrlHasToBeASecureOrigin(String url) {
        assertThatThrownBy(() -> with(url)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyThisComputerWorksWithoutTls() {
        assertThat(with("http://localhost:8080").origin()).isEqualTo("http://localhost:8080");
        assertThat(with("https://kryv.example").origin()).isEqualTo("https://kryv.example");
    }

    @Test
    void theSecretIsNotInItsText() {
        URI url = URI.create("https://github.example");
        assertThat(new Settings.GitHub("fake-id", "fake-secret", url, url, url).toString()).doesNotContain("fake-secret");
    }
}
