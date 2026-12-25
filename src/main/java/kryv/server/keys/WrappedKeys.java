package kryv.server.keys;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import kryv.server.web.ApiException;
import kryv.server.web.Input;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Stores the wrapped vault key. Whoever calls has locked the account. */
@Component
public class WrappedKeys {
    private static final int LARGEST = 1024;

    private final JdbcClient db;
    private final Clock clock;

    WrappedKeys(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    /** Replaces the version that the caller knows, and returns the new one. */
    @Transactional(propagation = Propagation.MANDATORY)
    public long replace(UUID account, long base, String text) {
        byte[] contents = Input.bytes(text, 1, LARGEST);
        long current = db.sql("SELECT version FROM wrapped_keys WHERE account_id = ?")
                .param(account)
                .query(Long.class)
                .optional()
                .orElse(0L);
        if (current != base) {
            throw new ApiException(HttpStatus.CONFLICT, "conflict", Map.of("version", current));
        }
        db.sql("""
                INSERT INTO wrapped_keys (account_id, version, contents, updated_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (account_id) DO UPDATE SET
                    version = excluded.version, contents = excluded.contents, updated_at = excluded.updated_at""")
                .params(account, current + 1, contents, OffsetDateTime.now(clock))
                .update();
        return current + 1;
    }
}
