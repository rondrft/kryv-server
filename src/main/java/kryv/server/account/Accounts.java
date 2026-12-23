package kryv.server.account;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import org.springframework.http.HttpStatus;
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

    /**
     * Locks an account until the end of the transaction, so that its limits are counted one at a time.
     * It has to come before any other lock of what the account has: in another order, two requests would
     * wait for each other.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Settings.Plan lock(UUID account) {
        return plan(db.sql("SELECT plan FROM account WHERE id = ? FOR NO KEY UPDATE")
                .param(account)
                .query(String.class)
                .single());
    }

    /**
     * Locks the account of a device that is still in it. A request can wait here while another device
     * revokes the one that sent it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Settings.Plan lock(UUID account, UUID device) {
        String plan = db.sql("SELECT plan FROM account WHERE id = ? FOR NO KEY UPDATE")
                .param(account)
                .query(String.class)
                .optional()
                .orElseThrow(ApiException::session);
        boolean isActive = db.sql("SELECT count(*) FROM device WHERE id = ? AND account_id = ? AND revoked_at IS NULL")
                        .params(device, account)
                        .query(Long.class)
                        .single()
                == 1;
        if (!isActive) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "revoked");
        }
        return plan(plan);
    }

    /**
     * Ends the sign-ins of an account that are halfway. Whoever removes a device or a way to sign in is
     * closing a door, and one of these would leave it open.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void endSignIns(UUID account) {
        db.sql("""
                DELETE FROM login l WHERE l.account_id = ? OR EXISTS (
                    SELECT 1 FROM identity i
                    WHERE i.account_id = ? AND i.provider = l.provider AND i.subject = l.subject)""")
                .params(account, account)
                .update();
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

    /** A name to show for the account. Nobody should take the one of somebody else for their own. */
    public String loginName(UUID account) {
        return db.sql("SELECT login FROM identity WHERE account_id = ? ORDER BY provider LIMIT 1")
                .param(account)
                .query(String.class)
                .optional()
                .orElseGet(() -> "account " + account.toString().substring(0, 8) + " without GitHub");
    }

    public List<String> providers(UUID account) {
        return db.sql("SELECT provider FROM identity WHERE account_id = ? ORDER BY provider")
                .param(account)
                .query(String.class)
                .list();
    }

    /**
     * What an account keeps. Something inside a project counts as the project, so deleting only the
     * project makes no room. Links and empty rows are never deleted, so they count too.
     */
    public Usage usage(UUID account) {
        return db.sql("""
                SELECT (SELECT count(DISTINCT project_id) FROM record
                        WHERE account_id = a.id AND NOT is_deleted AND NOT is_history AND payload IS NOT NULL) AS projects,
                       (SELECT count(*) FROM device WHERE account_id = a.id AND revoked_at IS NULL) AS devices,
                       (SELECT count(*) FROM record WHERE account_id = a.id) AS records,
                       (SELECT coalesce(sum(octet_length(payload)), 0) FROM record WHERE account_id = a.id) + a.link_bytes AS bytes
                FROM account a WHERE a.id = ?""")
                .param(account)
                .query((row, number) -> new Usage(
                        row.getLong("projects"), row.getLong("devices"), row.getLong("records"), row.getLong("bytes")))
                .single();
    }

    /** Deletes an account with everything that has its id, also in the log. */
    @Transactional
    public void delete(UUID account, UUID device) {
        lock(account, device);
        // One that has not been exchanged only has the id of the provider, and would create it again.
        endSignIns(account);
        db.sql("DELETE FROM account WHERE id = ?").param(account).update();
        log.record(Event.ACCOUNT_DELETED, null, null);
    }
}
