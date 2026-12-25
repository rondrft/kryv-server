package kryv.server.security;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Remembers security events by kind and id, never with a name, an address or a token. */
@Component
public class SecurityLog {
    /** What happened. */
    public enum Event {
        SIGNED_IN,
        SIGN_IN_REFUSED,
        ACCOUNT_CREATED,
        ACCOUNT_DELETED,
        DEVICE_ADDED,
        DEVICE_REVOKED,
        DEVICE_LIMIT,
        SIGNED_OUT,
        TOKEN_REUSED,
        BAD_SIGNATURE,
        REPLAY,
        KEYS_REPLACED,
        KEY_ROTATED,
        PASSKEY_ADDED,
        PASSKEY_REMOVED,
        PASSKEY_CLONED,
        RECOVERY_CODES_CREATED,
        RECOVERY_CODE_USED,
        PROVIDER_REMOVED
    }

    private final JdbcClient db;
    private final Clock clock;

    SecurityLog(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    /** Joins the current transaction, so it is only remembered if the change is. */
    @Transactional
    public void record(Event event, UUID account, UUID device) {
        insert(event, account, device);
    }

    /** Is remembered even if the current transaction is undone, for what was refused. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordRefusal(Event event, UUID account, UUID device) {
        insert(event, account, device);
    }

    private void insert(Event event, UUID account, UUID device) {
        db.sql("INSERT INTO security_event (at, kind, account_id, device_id) VALUES (?, ?, ?, ?)")
                .params(OffsetDateTime.now(clock), event.name(), account, device)
                .update();
    }
}
