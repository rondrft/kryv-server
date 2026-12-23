package kryv.server.account;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import kryv.server.auth.Sessions;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The devices of each account. */
@Component
public class Devices {
    /** A device as its owner sees it. Times are Unix milliseconds. */
    public record Device(UUID id, String name, long created, long seen) {}

    /** What happened when a device asked for a place. */
    public sealed interface Registration {
        record Done(UUID device) implements Registration {}

        /** The plan has no room. */
        record Full(int most, List<Device> devices) implements Registration {}

        /** The key was already used, by another account or by a device that was revoked. */
        record Foreign() implements Registration {}
    }

    private record Known(UUID id, UUID account, boolean isRevoked) {}

    private final JdbcClient db;
    private final Clock clock;
    private final Accounts accounts;
    private final Sessions sessions;
    private final SecurityLog log;

    Devices(JdbcClient db, Clock clock, Accounts accounts, Sessions sessions, SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.accounts = accounts;
        this.sessions = sessions;
        this.log = log;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Registration register(UUID account, byte[] publicKey, String name, Optional<UUID> replace) {
        int most = accounts.lock(account).devices();
        Optional<Known> known = db.sql("SELECT id, account_id, revoked_at IS NOT NULL AS is_revoked FROM device WHERE public_key = ?")
                .param(publicKey)
                .query((row, number) -> new Known(
                        row.getObject("id", UUID.class),
                        row.getObject("account_id", UUID.class),
                        row.getBoolean("is_revoked")))
                .optional();
        if (known.isPresent()) {
            boolean isOurs = known.get().account().equals(account) && !known.get().isRevoked();
            return isOurs ? new Registration.Done(known.get().id()) : new Registration.Foreign();
        }
        List<Device> devices = list(account);
        if (devices.size() >= most) {
            // Only if it really makes room, which it does not when the plan became smaller.
            boolean isEnough = devices.size() == most;
            Optional<Device> old = devices.stream()
                    .filter(it -> replace.filter(it.id()::equals).isPresent())
                    .findFirst();
            if (old.isEmpty()) {
                return new Registration.Full(most, devices);
            }
            end(account, old.get().id());
            if (!isEnough) {
                return new Registration.Full(most, list(account));
            }
        }
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(clock);
        db.sql("INSERT INTO device (id, account_id, public_key, name, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?)")
                .params(id, account, publicKey, name, now, now)
                .update();
        log.record(Event.DEVICE_ADDED, account, id);
        return new Registration.Done(id);
    }

    public List<Device> list(UUID account) {
        return db.sql("""
                SELECT id, name, created_at, last_seen_at FROM device
                WHERE account_id = ? AND revoked_at IS NULL ORDER BY created_at, id""")
                .param(account)
                .query((row, number) -> new Device(
                        row.getObject("id", UUID.class),
                        row.getString("name"),
                        row.getObject("created_at", OffsetDateTime.class).toInstant().toEpochMilli(),
                        row.getObject("last_seen_at", OffsetDateTime.class).toInstant().toEpochMilli()))
                .list();
    }

    public void rename(UUID account, UUID device, String name) {
        int changed = db.sql("UPDATE device SET name = ? WHERE id = ? AND account_id = ? AND revoked_at IS NULL")
                .params(name, device, account)
                .update();
        if (changed == 0) {
            throw ApiException.notFound();
        }
    }

    /** Takes effect at once, because every request looks at it, also after waiting for its turn. */
    @Transactional
    public void revoke(UUID account, UUID caller, UUID device) {
        accounts.lock(account, caller);
        end(account, device);
        accounts.endSignIns(account);
    }

    private void end(UUID account, UUID device) {
        int changed = db.sql("UPDATE device SET revoked_at = ? WHERE id = ? AND account_id = ? AND revoked_at IS NULL")
                .params(OffsetDateTime.now(clock), device, account)
                .update();
        if (changed == 0) {
            throw ApiException.notFound();
        }
        sessions.endAll(device);
        log.record(Event.DEVICE_REVOKED, account, device);
    }
}
