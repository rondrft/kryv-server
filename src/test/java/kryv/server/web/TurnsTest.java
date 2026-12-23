package kryv.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TurnsTest {
    private final Turns turns = new Turns(Duration.ofMillis(20));

    @Test
    void anAccountHasTwoTurnsAndDoesNotTakeTheOnesOfOthers() {
        UUID account = UUID.randomUUID();
        Turns.Turn first = turns.take(account);
        turns.take(account);
        assertThatThrownBy(() -> turns.take(account))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.status().value()).isEqualTo(429));
        turns.take(UUID.randomUUID()).close();
        first.close();
        turns.take(account).close();
    }

    @Test
    void thereIsAnEndForAllTogether() {
        List<Turns.Turn> taken = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            taken.add(turns.take(UUID.randomUUID()));
        }
        UUID late = UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> turns.take(late)).isInstanceOf(ApiException.class);
        }
        taken.forEach(Turns.Turn::close);
        turns.take(late).close();
    }
}
