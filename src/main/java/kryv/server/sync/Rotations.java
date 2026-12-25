package kryv.server.sync;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.account.Accounts;
import kryv.server.keys.WrappedKeys;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.sync.SyncController.Commit;
import kryv.server.sync.SyncController.Committed;
import kryv.server.sync.SyncController.Head;
import kryv.server.sync.SyncController.Push;
import kryv.server.sync.SyncController.Started;
import kryv.server.sync.SyncService.Chain;
import kryv.server.web.ApiException;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Receives everything again under another vault key. What there was stays and works until the end, which
 * changes the contents and the wrapped key together. If it never ends, nothing happened.
 */
@Service
class Rotations {
    private record Rotation(byte[] id, UUID device, long seq, byte[] head, long linkBytes) {}

    private final JdbcClient db;
    private final Clock clock;
    private final Accounts accounts;
    private final SyncService sync;
    private final WrappedKeys keys;
    private final SecurityLog log;

    Rotations(
            JdbcClient db, Clock clock, Accounts accounts, SyncService sync, WrappedKeys keys, SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.accounts = accounts;
        this.sync = sync;
        this.keys = keys;
        this.log = log;
    }

    /** Starts again from nothing. Whatever another attempt had sent is deleted. */
    @Transactional
    Started start(Caller caller, long generation) {
        accounts.lock(caller.account(), caller.device());
        accounts.requireGeneration(caller.account(), generation);
        accounts.discardRotation(caller.account());
        byte[] id = Secrets.random(16);
        db.sql("INSERT INTO rotation (account_id, id, device_id, head, started_at) VALUES (?, ?, ?, ?, ?)")
                .params(caller.account(), id, caller.device(), new byte[32], OffsetDateTime.now(clock))
                .update();
        return new Started(Secrets.encode(id), generation + 1);
    }

    @Transactional
    Head push(Caller caller, String id, Push push) {
        Settings.Plan plan = accounts.lock(caller.account(), caller.device());
        Rotation rotation = find(caller, id);
        accounts.requireGeneration(caller.account(), push.generation() - 1);
        // An account over its limits has to be able to change its key too.
        Accounts.Usage before = accounts.usage(caller.account());
        Chain chain = new Chain(push.generation(), rotation.seq(), rotation.head(), rotation.linkBytes());
        Chain next = sync.append(caller.account(), chain, push, plan, before);
        db.sql("UPDATE rotation SET seq = ?, head = ?, link_bytes = ? WHERE account_id = ?")
                .params(next.seq(), next.head(), next.linkBytes(), caller.account())
                .update();
        return new Head(next.seq(), Secrets.encode(next.head()));
    }

    /**
     * Changes everything at once, if nothing arrived for the previous generation since the device read it
     * and if the new one is exactly what the device sent.
     */
    @Transactional
    Committed commit(Caller caller, Commit commit) {
        UUID account = caller.account();
        byte[] replaced = Input.bytes(commit.replaced(), 32);
        byte[] head = Input.bytes(commit.head(), 32);
        accounts.lock(account, caller.device());
        Rotation rotation = find(caller, commit.rotation());
        Chain current = sync.chain(account);
        if (!Secrets.areEqual(current.head(), replaced) || !Secrets.areEqual(rotation.head(), head)) {
            throw new ApiException(HttpStatus.CONFLICT, "chain", Map.of("seq", current.seq()));
        }
        long version = keys.replace(account, commit.keys().base(), commit.keys().contents());
        long generation = current.generation() + 1;
        db.sql("DELETE FROM record WHERE account_id = ? AND generation < ?").params(account, generation).update();
        db.sql("DELETE FROM link WHERE account_id = ? AND generation < ?").params(account, generation).update();
        db.sql("UPDATE account SET generation = ?, seq = ?, head = ?, link_bytes = ? WHERE id = ?")
                .params(generation, rotation.seq(), rotation.head(), rotation.linkBytes(), account)
                .update();
        db.sql("DELETE FROM rotation WHERE account_id = ?").param(account).update();
        log.record(Event.KEY_ROTATED, account, caller.device());
        return new Committed(generation, version);
    }

    private Rotation find(Caller caller, String text) {
        byte[] id = Input.bytes(text, 16);
        return db.sql("SELECT id, device_id, seq, head, link_bytes FROM rotation WHERE account_id = ?")
                .param(caller.account())
                .query((row, number) -> new Rotation(
                        row.getBytes("id"),
                        row.getObject("device_id", UUID.class),
                        row.getLong("seq"),
                        row.getBytes("head"),
                        row.getLong("link_bytes")))
                .optional()
                .filter(it -> Secrets.areEqual(it.id(), id) && it.device().equals(caller.device()))
                .orElseThrow(ApiException::notFound);
    }
}
