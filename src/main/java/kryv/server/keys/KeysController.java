package kryv.server.keys;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import kryv.server.account.Accounts;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import kryv.server.web.RateLimiter;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The wrapped vault key, which the server keeps without understanding it. */
@RestController
class KeysController {
    private static final int LARGEST = 1024;

    record Keys(long version, String contents) {}

    /** Names the version that it replaces, or zero for the first one. */
    record NewKeys(long base, String contents) {}

    private final JdbcClient db;
    private final Clock clock;
    private final Accounts accounts;
    private final SecurityLog log;
    private final RateLimiter limiter;

    KeysController(JdbcClient db, Clock clock, Accounts accounts, SecurityLog log, RateLimiter limiter) {
        this.db = db;
        this.clock = clock;
        this.accounts = accounts;
        this.log = log;
        this.limiter = limiter;
    }

    @GetMapping("/v1/keys")
    Keys get(Caller caller) {
        return db.sql("SELECT version, contents FROM wrapped_keys WHERE account_id = ?")
                .param(caller.account())
                .query((row, number) -> new Keys(row.getLong("version"), Secrets.encode(row.getBytes("contents"))))
                .optional()
                .orElseThrow(ApiException::notFound);
    }

    @Transactional
    @PutMapping("/v1/keys")
    public Map<String, Long> put(Caller caller, @RequestBody NewKeys keys) {
        limiter.check(RateLimiter.Kind.KEYS, caller.device().toString());
        byte[] contents = Input.bytes(keys.contents(), 1, LARGEST);
        accounts.lock(caller.account(), caller.device());
        long current = db.sql("SELECT version FROM wrapped_keys WHERE account_id = ?")
                .param(caller.account())
                .query(Long.class)
                .optional()
                .orElse(0L);
        if (current != keys.base()) {
            throw new ApiException(HttpStatus.CONFLICT, "conflict", Map.of("version", current));
        }
        db.sql("""
                INSERT INTO wrapped_keys (account_id, version, contents, updated_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (account_id) DO UPDATE SET
                    version = excluded.version, contents = excluded.contents, updated_at = excluded.updated_at""")
                .params(caller.account(), current + 1, contents, OffsetDateTime.now(clock))
                .update();
        log.record(Event.KEYS_REPLACED, caller.account(), caller.device());
        return Map.of("version", current + 1);
    }
}
