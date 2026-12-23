package kryv.server.passkey;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import kryv.server.account.Accounts;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps an account from losing every way to sign in. Without a provider it needs two passkeys, or one
 * and a recovery code, because a single passkey is a single thing to lose.
 */
@Component
public class WaysIn {
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int CODES = 8;
    private static final int LENGTH = 20;
    private static final int GROUP = 5;

    private final JdbcClient db;
    private final Clock clock;
    private final Accounts accounts;
    private final SecurityLog log;

    WaysIn(JdbcClient db, Clock clock, Accounts accounts, SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.accounts = accounts;
        this.log = log;
    }

    private long count(String sql, UUID account) {
        return db.sql(sql).param(account).query(Long.class).single();
    }

    public long recoveryCodes(UUID account) {
        return count("SELECT count(*) FROM recovery_code WHERE account_id = ?", account);
    }

    void requireEnough(UUID account) {
        long providers = count("SELECT count(*) FROM identity WHERE account_id = ?", account);
        long passkeys = count("SELECT count(*) FROM passkey WHERE account_id = ?", account);
        boolean isEnough = providers > 0 || passkeys >= 2 || (passkeys == 1 && recoveryCodes(account) > 0);
        if (!isEnough) {
            throw new ApiException(HttpStatus.CONFLICT, "last_way_in");
        }
    }

    /** Replaces the recovery codes. Each has 100 random bits, so its hash needs no salt. */
    @Transactional
    public List<String> createCodes(UUID account, UUID device) {
        accounts.lock(account, device);
        accounts.endSignIns(account);
        db.sql("DELETE FROM recovery_code WHERE account_id = ?").param(account).update();
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < CODES; i++) {
            StringBuilder code = new StringBuilder();
            byte[] random = Secrets.random(LENGTH);
            for (int at = 0; at < LENGTH; at++) {
                if (at > 0 && at % GROUP == 0) {
                    code.append('-');
                }
                code.append(ALPHABET.charAt(random[at] & 31));
            }
            db.sql("INSERT INTO recovery_code (code_hash, account_id, created_at) VALUES (?, ?, ?)")
                    .params(hash(code.toString()), account, OffsetDateTime.now(clock))
                    .update();
            codes.add(code.toString());
        }
        log.record(Event.RECOVERY_CODES_CREATED, account, device);
        return codes;
    }

    /** Spends a recovery code. */
    @Transactional
    public Optional<UUID> useCode(String code) {
        db.sql("SELECT 1 FROM account WHERE id = (SELECT account_id FROM recovery_code WHERE code_hash = ?) FOR NO KEY UPDATE")
                .param(hash(code))
                .query()
                .listOfRows();
        Optional<UUID> account = db.sql("DELETE FROM recovery_code WHERE code_hash = ? RETURNING account_id")
                .param(hash(code))
                .query(UUID.class)
                .optional();
        account.ifPresent(it -> log.record(Event.RECOVERY_CODE_USED, it, null));
        return account;
    }

    /** Disconnects a provider, so that losing that account does not lose this one. */
    @Transactional
    public void removeProvider(UUID account, UUID device, String provider) {
        accounts.lock(account, device);
        accounts.endSignIns(account);
        int removed = db.sql("DELETE FROM identity WHERE account_id = ? AND provider = ?")
                .params(account, provider)
                .update();
        if (removed == 0) {
            throw ApiException.notFound();
        }
        requireEnough(account);
        log.record(Event.PROVIDER_REMOVED, account, device);
    }

    private static byte[] hash(String code) {
        String plain = code.toUpperCase(Locale.ROOT)
                .replaceAll("[\\s-]", "")
                .replace('O', '0')
                .replace('I', '1')
                .replace('L', '1');
        return Secrets.sha256(plain);
    }
}
