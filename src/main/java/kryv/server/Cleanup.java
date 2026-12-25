package kryv.server;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kryv.server.account.Accounts;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Deletes what is not needed any more. Several instances can do it at once. */
@Component
public class Cleanup {
    private static final Duration EVENTS = Duration.ofDays(90);
    private static final Duration SESSIONS = Duration.ofDays(7);
    /** A change of the vault key that takes longer has to start again. */
    private static final Duration ROTATIONS = Duration.ofDays(1);

    private final JdbcClient db;
    private final Clock clock;
    private final Settings settings;
    private final Accounts accounts;

    Cleanup(JdbcClient db, Clock clock, Settings settings, Accounts accounts) {
        this.accounts = accounts;
        this.db = db;
        this.clock = clock;
        this.settings = settings;
    }

    @Scheduled(fixedDelay = 10 * 60_000, initialDelay = 60_000)
    @Transactional
    public void run() {
        OffsetDateTime now = OffsetDateTime.now(clock);
        db.sql("DELETE FROM request_nonce WHERE expires_at < ?").param(now).update();
        db.sql("DELETE FROM login WHERE expires_at < ?").param(now).update();
        db.sql("DELETE FROM passkey_ticket WHERE expires_at < ?").param(now).update();
        db.sql("DELETE FROM session WHERE refresh_expires_at < ? OR revoked_at < ?")
                .params(now, now.minus(SESSIONS))
                .update();
        List<UUID> abandoned = db.sql("""
                SELECT a.id FROM account a JOIN rotation r ON r.account_id = a.id
                WHERE r.started_at < ? FOR NO KEY UPDATE OF a SKIP LOCKED""")
                .param(now.minus(ROTATIONS))
                .query(UUID.class)
                .list();
        abandoned.forEach(accounts::discardRotation);
        db.sql("DELETE FROM security_event WHERE at < ?").param(now.minus(EVENTS)).update();
        db.sql("UPDATE device SET name = '' WHERE revoked_at < ? AND name <> ''")
                .param(now.minus(EVENTS))
                .update();
        // What a push is changing waits for the next time, because each would wait for the other.
        // The rows stay, because the chain of changes of the clients still names them.
        for (Map.Entry<String, Settings.Plan> plan : settings.plans().entrySet()) {
            db.sql("""
                    UPDATE record SET payload = NULL WHERE (account_id, generation, id) IN (
                        SELECT r.account_id, r.generation, r.id FROM record r JOIN account a ON a.id = r.account_id
                        WHERE a.plan = ? AND r.is_history AND r.payload IS NOT NULL AND r.updated_at < ?
                        FOR UPDATE OF r SKIP LOCKED)""")
                    .params(plan.getKey(), now.minus(plan.getValue().history()))
                    .update();
        }
    }
}
