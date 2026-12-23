package kryv.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class GitHubProviderTest {
    private static final JsonMapper JSON = JsonMapper.shared();

    @Test
    void theIdentityIsTheNumericId() {
        var identity = GitHubProvider.identity(JSON.readTree("{\"id\":42,\"login\":\"fake\"}"));
        assertThat(identity).get().satisfies(it -> assertThat(it.subject()).isEqualTo(42));
    }

    /** Each of these could end up as the account of somebody else. */
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"id\":\"42\",\"login\":\"fake\"}",
        "{\"id\":42.0,\"login\":\"fake\"}",
        "{\"id\":0,\"login\":\"fake\"}",
        "{\"id\":-42,\"login\":\"fake\"}",
        "{\"id\":18446744073709551658,\"login\":\"fake\"}",
        "{\"id\":null,\"login\":\"fake\"}",
        "{\"login\":\"fake\"}",
        "{\"id\":42}",
        "{\"id\":42,\"login\":\"<b>fake</b>\"}",
        "[]",
        "null"
    })
    void anythingElseIsRefused(String text) {
        assertThat(GitHubProvider.identity(JSON.readTree(text))).isEmpty();
    }
}
