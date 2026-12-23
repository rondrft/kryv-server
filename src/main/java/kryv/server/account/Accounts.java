package kryv.server.account;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Accounts and their plans. */
@Component
public class Accounts {
    private static final int HEAD = 32;

    /** How much of its plan an account uses. */
    public record Usage(long projects, long devices, long records, long bytes) {}

    private final JdbcClient db;
    private final Clock clock;
    private final Settings settings;
    private final SecurityLog log;

    Accounts(JdbcClient db, Clock clock, Settings settings, SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.settings = settings;
        this.log = log;
    }

    /** Finds the account of a user by the numeric id of the provider, never by name. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID findOrCreate(String provider, long subject, String login) {
        // Two first sign-ins at once would create two accounts.
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(provider + "/" + subject)
                .query((row, number) -> true)
                .single();
        Optional<UUID> found = db.sql("UPDATE identity SET login = ? WHERE provider = ? AND subject = ? RETURNING account_id")
                .params(login, provider, subject)
                .query(UUID.class)
                .optional();
        if (found.isPresent()) {
            return found.get();
        }
        UUID account = UUID.randomUUID();
        db.sql("INSERT INTO account (id, plan, created_at, head) VALUES (?, 'free', ?, ?)")
                .params(account, OffsetDateTime.now(clock), new byte[HEAD])
                .update();
        db.sql("INSERT INTO identity (provider, subject, account_id, login) VALUES (?, ?, ?, ?)")
                .params(provider, subject, account, login)
                .update();
        log.record(Event.ACCOUNT_CREATED, account, null);
        return account;
    }

    /** Locks an account until the end of the transaction, so that its limits are counted one at a time. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Settings.Plan lock(UUID account) {
        return plan(db.sql("SELECT plan FROM account WHERE id = ? FOR UPDATE")
                .param(account)
                .query(String.class)
                .single());
    }

    public String planName(UUID account) {
        return db.sql("SELECT plan FROM account WHERE id = ?")
                .param(account)
                .query(String.class)
                .single();
    }

    public Settings.Plan plan(String name) {
        return settings.plans().get(name);
    }

    /** A name to show for the account. */
    public String loginName(UUID account) {
        return db.sql("SELECT login FROM identity WHERE account_id = ? ORDER BY provider LIMIT 1")
                .param(account)
                .query(String.class)
                .optional()
                .orElse("your account");
    }

    public List<String> providers(UUID account) {
        return db.sql("SELECT provider FROM identity WHERE account_id = ? ORDER BY provider")
                .param(account)
                .query(String.class)
                .list();
    }

    public Usage usage(UUID account) {
        return db.sql("""
                SELECT (SELECT count(*) FROM record
                        WHERE account_id = a.id AND id = project_id AND NOT is_deleted AND payload IS NOT NULL) AS projects,
                       (SELECT count(*) FROM device WHERE account_id = a.id AND revoked_at IS NULL) AS devices,
                       (SELECT count(*) FROM record WHERE account_id = a.id AND payload IS NOT NULL) AS records,
                       (SELECT coalesce(sum(octet_length(payload)), 0) FROM record WHERE account_id = a.id) AS bytes
                FROM account a WHERE a.id = ?""")
                .param(account)
                .query((row, number) -> new Usage(
                        row.getLong("projects"), row.getLong("devices"), row.getLong("records"), row.getLong("bytes")))
                .single();
    }

    /** Deletes an account with everything that has its id, also in the log. */
    @Transactional
    public void delete(UUID account) {
        db.sql("DELETE FROM account WHERE id = ?").param(account).update();
        log.record(Event.ACCOUNT_DELETED, null, null);
    }
}
