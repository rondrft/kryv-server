package kryv.server.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sessions of the devices: a short token to use and another one to renew it, which changes every
 * time. The database has only their hashes.
 */
@Component
public class Sessions {
    static final Duration ACCESS = Duration.ofMinutes(15);
    static final Duration REFRESH = Duration.ofDays(60);
    static final Duration RECENT = Duration.ofMinutes(10);

    /** The tokens of a session, which only its device ever sees. */
    public record Tokens(String access, String refresh, long accessSeconds) {
        @Override
        public String toString() {
            return "Tokens[hidden]";
        }
    }

    /** What a token belongs to. */
    public record Found(
            UUID session,
            UUID family,
            UUID device,
            UUID account,
            byte[] publicKey,
            boolean isDeviceRevoked,
            boolean isRevoked,
            boolean isExpired,
            boolean isRecent,
            boolean isUsed,
            UUID replacedBy) {}

    private static final String BY_ACCESS = """
            SELECT s.*, s.access_expires_at AS expires_at, d.account_id, d.public_key, d.revoked_at AS device_revoked_at
            FROM session s JOIN device d ON d.id = s.device_id WHERE s.access_hash = ?""";
    private static final String BY_REFRESH = """
            SELECT s.*, s.refresh_expires_at AS expires_at, d.account_id, d.public_key, d.revoked_at AS device_revoked_at
            FROM session s JOIN device d ON d.id = s.device_id WHERE s.refresh_hash = ?""";

    private final JdbcClient db;
    private final Clock clock;
    private final SecurityLog log;

    Sessions(JdbcClient db, Clock clock, SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.log = log;
    }

    /** Starts a session and ends the others of the device. */
    @Transactional
    public Tokens start(UUID device, OffsetDateTime signedInAt) {
        endAll(device);
        return insert(UUID.randomUUID(), UUID.randomUUID(), device, signedInAt);
    }

    /**
     * Makes the changes to the sessions of a device wait for each other. Locking the sessions would not
     * be enough, because a renewal adds one that the others would not see.
     */
    private void lock(UUID device) {
        db.sql("SELECT id FROM device WHERE id = ? FOR NO KEY UPDATE")
                .param(device)
                .query(UUID.class)
                .optional();
    }

    private Tokens insert(UUID id, UUID family, UUID device, OffsetDateTime signedInAt) {
        Tokens tokens = new Tokens(Secrets.token(), Secrets.token(), ACCESS.toSeconds());
        OffsetDateTime now = OffsetDateTime.now(clock);
        db.sql("""
                INSERT INTO session (id, family, device_id, access_hash, access_expires_at,
                                     refresh_hash, refresh_expires_at, signed_in_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        id,
                        family,
                        device,
                        Secrets.sha256(tokens.access()),
                        now.plus(ACCESS),
                        Secrets.sha256(tokens.refresh()),
                        now.plus(REFRESH),
                        signedInAt)
                .update();
        return tokens;
    }

    public Optional<Found> findByAccess(String token) {
        return find(BY_ACCESS, token);
    }

    public Optional<Found> findByRefresh(String token) {
        return find(BY_REFRESH, token);
    }

    private Optional<Found> find(String sql, String token) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        return db.sql(sql)
                .param(Secrets.sha256(token))
                .query((row, number) -> new Found(
                        row.getObject("id", UUID.class),
                        row.getObject("family", UUID.class),
                        row.getObject("device_id", UUID.class),
                        row.getObject("account_id", UUID.class),
                        row.getBytes("public_key"),
                        row.getObject("device_revoked_at") != null,
                        row.getObject("revoked_at") != null,
                        !row.getObject("expires_at", OffsetDateTime.class).isAfter(now),
                        row.getObject("signed_in_at", OffsetDateTime.class).plus(RECENT).isAfter(now),
                        row.getObject("used_at") != null,
                        row.getObject("replaced_by", UUID.class)))
                .optional();
    }

    /** Remembers that the device received the tokens of this session. */
    public void markUsed(Found session) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (!session.isUsed()) {
            db.sql("UPDATE session SET used_at = ? WHERE id = ? AND used_at IS NULL")
                    .params(now, session.session())
                    .update();
        }
        db.sql("UPDATE device SET last_seen_at = ? WHERE id = ? AND last_seen_at < ?")
                .params(now, session.device(), now.minusMinutes(1))
                .update();
    }

    /**
     * Replaces the tokens of a session. The answer can get lost, so a token may be repeated until the
     * device has used the ones that replaced it. After that, somebody else has a copy, and nobody can
     * tell who is who: the whole family ends.
     */
    @Transactional
    public Optional<Tokens> renew(UUID device, UUID session) {
        record Current(UUID family, UUID device, OffsetDateTime signedInAt, UUID replacedBy, boolean isRevoked) {}
        lock(device);
        Current current = db.sql("""
                SELECT family, device_id, signed_in_at, replaced_by, revoked_at IS NOT NULL AS is_revoked
                FROM session WHERE id = ?""")
                .param(session)
                .query((row, number) -> new Current(
                        row.getObject("family", UUID.class),
                        row.getObject("device_id", UUID.class),
                        row.getObject("signed_in_at", OffsetDateTime.class),
                        row.getObject("replaced_by", UUID.class),
                        row.getBoolean("is_revoked")))
                .optional()
                .orElse(null);
        if (current == null) {
            return Optional.empty();
        }
        if (current.replacedBy() != null) {
            boolean wasReceived = db.sql("SELECT used_at IS NOT NULL OR replaced_by IS NOT NULL FROM session WHERE id = ?")
                    .param(current.replacedBy())
                    .query(Boolean.class)
                    .single();
            if (wasReceived || current.isRevoked()) {
                endFamily(current.family());
                return Optional.empty();
            }
            end(current.replacedBy());
        } else if (current.isRevoked()) {
            return Optional.empty();
        }
        UUID next = UUID.randomUUID();
        Tokens tokens = insert(next, current.family(), current.device(), current.signedInAt());
        db.sql("UPDATE session SET replaced_by = ?, access_expires_at = ? WHERE id = ?")
                .params(next, OffsetDateTime.now(clock), session)
                .update();
        return Optional.of(tokens);
    }

    private void end(UUID session) {
        db.sql("UPDATE session SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL")
                .params(OffsetDateTime.now(clock), session)
                .update();
    }

    private void endFamily(UUID family) {
        db.sql("UPDATE session SET revoked_at = ? WHERE family = ? AND revoked_at IS NULL")
                .params(OffsetDateTime.now(clock), family)
                .update();
    }

    @Transactional
    public void endAll(UUID device) {
        lock(device);
        db.sql("UPDATE session SET revoked_at = ? WHERE device_id = ? AND revoked_at IS NULL")
                .params(OffsetDateTime.now(clock), device)
                .update();
    }

    /** Remembers a number used once. Fails if the device had already used it. */
    public boolean useNonce(UUID device, byte[] nonce, Duration validity) {
        return db.sql("""
                INSERT INTO request_nonce (device_id, nonce, expires_at) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING""")
                        .params(device, nonce, OffsetDateTime.now(clock).plus(validity))
                        .update()
                == 1;
    }

    /** Records a refusal without failing if the device has just been deleted. */
    public void refuse(Event event, Found session) {
        log.recordRefusal(event, session.account(), session.device());
    }
}
