package kryv.server.keys;

import java.util.Map;
import kryv.server.account.Accounts;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import kryv.server.web.Caller;

import kryv.server.web.RateLimiter;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The wrapped vault key, which the server keeps without understanding it. */
@RestController
class KeysController {
    /** The generation says which contents this key opens. */
    record Keys(long version, long generation, String contents) {}

    /**
     * Names the version that it replaces, or zero for the first one, and the generation whose key it is. A
     * device that does not know that the key changed would otherwise put back the previous one.
     */
    record NewKeys(long base, long generation, String contents) {}

    private final JdbcClient db;
    private final WrappedKeys wrapped;
    private final Accounts accounts;
    private final SecurityLog log;
    private final RateLimiter limiter;

    KeysController(JdbcClient db, WrappedKeys wrapped, Accounts accounts, SecurityLog log, RateLimiter limiter) {
        this.db = db;
        this.wrapped = wrapped;
        this.accounts = accounts;
        this.log = log;
        this.limiter = limiter;
    }

    @GetMapping("/v1/keys")
    Keys get(Caller caller) {
        return db.sql("""
                SELECT k.version, a.generation, k.contents FROM wrapped_keys k JOIN account a ON a.id = k.account_id
                WHERE k.account_id = ?""")
                .param(caller.account())
                .query((row, number) -> new Keys(
                        row.getLong("version"), row.getLong("generation"), Secrets.encode(row.getBytes("contents"))))
                .optional()
                .orElseThrow(ApiException::notFound);
    }

    @Transactional
    @PutMapping("/v1/keys")
    public Map<String, Long> put(Caller caller, @RequestBody NewKeys keys) {
        limiter.check(RateLimiter.Kind.KEYS, caller.device().toString());
        accounts.lock(caller.account(), caller.device());
        accounts.requireGeneration(caller.account(), keys.generation());
        long version = wrapped.replace(caller.account(), keys.base(), keys.contents());
        log.record(Event.KEYS_REPLACED, caller.account(), caller.device());
        return Map.of("version", version);
    }
}
