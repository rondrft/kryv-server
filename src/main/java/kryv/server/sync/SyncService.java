package kryv.server.sync;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.account.Accounts;
import kryv.server.security.Secrets;
import kryv.server.sync.SyncController.Change;
import kryv.server.sync.SyncController.Head;
import kryv.server.sync.SyncController.Link;
import kryv.server.sync.SyncController.Page;
import kryv.server.sync.SyncController.Push;
import kryv.server.sync.SyncController.Record;
import kryv.server.web.ApiException;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Accepts changes only on top of what the device had already seen. It checks what it can see, and
 * leaves the rest to the clients, which do not trust it.
 */
@Service
class SyncService {
    static final int MOST_RECORDS = 500;
    static final int LARGEST_RECORD = 256 * 1024;
    /** A link has a header and some bytes for each record. More would be storage that nobody needs. */
    private static final int LINK_HEADER = 256;
    private static final int LINK_ENTRY = 128;
    /** Nonce, tag, and the first block of padding. */
    private static final int SMALLEST_RECORD = 40;
    private static final int LARGEST_PAGE = 4 * 1024 * 1024;
    private static final int LINKS_PER_PAGE = 200;

    private record Checked(ByteBuffer id, ByteBuffer project, long base, boolean isDeleted, boolean isHistory, byte[] payload) {}

    private record Current(ByteBuffer project, long rev, boolean isHistory) {}

    /** The end of the chain of one generation, and what its links take. */
    record Chain(long generation, long seq, byte[] head, long linkBytes) {}

    private final JdbcClient db;
    private final Clock clock;
    /** What a link takes besides its contents. */
    private static final int LINK_ROW = 128;

    private final Accounts accounts;

    SyncService(JdbcClient db, Clock clock, Accounts accounts) {
        this.db = db;
        this.clock = clock;
        this.accounts = accounts;
    }

    @Transactional
    Head push(Caller caller, Push push) {
        UUID account = caller.account();
        Settings.Plan plan = accounts.lock(account, caller.device());
        accounts.requireGeneration(account, push.generation());
        Chain next = append(account, chain(account), push, plan, accounts.usage(account));
        db.sql("UPDATE account SET seq = ?, head = ?, link_bytes = ? WHERE id = ?")
                .params(next.seq(), next.head(), next.linkBytes(), account)
                .update();
        return new Head(next.seq(), Secrets.encode(next.head()));
    }

    /**
     * Adds a group to the end of a chain, and returns the new end, which whoever calls stores. The account
     * is locked.
     *
     * @param before what the account kept, which it can go on keeping even if its plan has become smaller
     */
    @Transactional(propagation = Propagation.MANDATORY)
    Chain append(UUID account, Chain chain, Push push, Settings.Plan plan, Accounts.Usage before) {
        byte[] previous = Input.bytes(push.previous(), 32);
        List<Checked> changes = check(push.records());
        byte[] contents = Input.bytes(push.link(), 1, LINK_HEADER + LINK_ENTRY * changes.size());
        byte[] code = Input.bytes(push.code(), 32);

        long generation = chain.generation();
        Map<ByteBuffer, Current> current = current(account, generation, changes);
        List<Map<String, Object>> conflicts = new ArrayList<>();
        for (Checked change : changes) {
            Current stored = current.get(change.id());
            long rev = stored == null ? 0 : stored.rev();
            if (rev != change.base()) {
                conflicts.add(Map.of("id", Secrets.encode(change.id().array()), "rev", rev));
            } else if (stored != null) {
                // A record never moves to another project, and a previous value never changes.
                Input.require(stored.project().equals(change.project()) && stored.isHistory() == change.isHistory());
                Input.require(!stored.isHistory() || change.payload() == null);
            }
        }
        if (!conflicts.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "conflict", Map.of("records", conflicts));
        }
        if (!Secrets.areEqual(chain.head(), previous)) {
            throw new ApiException(HttpStatus.CONFLICT, "chain", Map.of("seq", chain.seq()));
        }

        long seq = chain.seq() + 1;
        OffsetDateTime now = OffsetDateTime.now(clock);
        for (Checked change : changes) {
            db.sql("""
                    INSERT INTO record
                        (account_id, generation, id, project_id, rev, is_deleted, is_history, payload, seq, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (account_id, generation, id) DO UPDATE SET
                        rev = excluded.rev, is_deleted = excluded.is_deleted, payload = excluded.payload,
                        seq = excluded.seq, updated_at = excluded.updated_at""")
                    .params(
                            account,
                            generation,
                            change.id().array(),
                            change.project().array(),
                            change.base() + 1,
                            change.isDeleted(),
                            change.isHistory(),
                            change.payload(),
                            seq,
                            now)
                    .update();
        }
        requireProjects(account, generation, seq);
        long linkBytes = chain.linkBytes() + contents.length + LINK_ROW;
        boolean isRemoval = changes.stream().allMatch(change -> change.payload() == null);
        requireRoom(plan, before, accounts.usage(account, generation, linkBytes), isRemoval);
        db.sql("INSERT INTO link (account_id, generation, seq, contents, code, created_at) VALUES (?, ?, ?, ?, ?, ?)")
                .params(account, generation, seq, contents, code, now)
                .update();
        return new Chain(generation, seq, Secrets.sha256(contents, code), linkBytes);
    }

    private static List<Checked> check(List<Change> records) {
        if (records == null) {
            throw ApiException.invalid();
        }
        Input.require(!records.isEmpty() && records.size() <= MOST_RECORDS);
        List<Checked> changes = new ArrayList<>(records.size());
        Set<ByteBuffer> ids = new HashSet<>();
        for (Change record : records) {
            if (record == null) {
                throw ApiException.invalid();
            }
            Input.require(record.base() >= 0 && record.base() < Long.MAX_VALUE);
            ByteBuffer id = ByteBuffer.wrap(Input.bytes(record.id(), 16));
            ByteBuffer project = ByteBuffer.wrap(Input.bytes(record.project(), 16));
            Input.require(ids.add(id));
            Input.require(!record.history() || (!id.equals(project) && !record.deleted()));
            byte[] payload = record.payload() == null
                    ? null
                    : Input.bytes(record.payload(), SMALLEST_RECORD, LARGEST_RECORD);
            Input.require(payload != null || record.base() > 0);
            changes.add(new Checked(id, project, record.base(), record.deleted(), record.history(), payload));
        }
        return changes;
    }

    Chain chain(UUID account) {
        return db.sql("SELECT generation, seq, head, link_bytes FROM account WHERE id = ?")
                .param(account)
                .query((row, number) -> new Chain(
                        row.getLong("generation"), row.getLong("seq"), row.getBytes("head"), row.getLong("link_bytes")))
                .single();
    }

    private Map<ByteBuffer, Current> current(UUID account, long generation, List<Checked> changes) {
        Map<ByteBuffer, Current> found = new HashMap<>();
        byte[][] ids = changes.stream().map(change -> change.id().array()).toArray(byte[][]::new);
        db.sql("""
                SELECT id, project_id, rev, is_history FROM record
                WHERE account_id = ? AND generation = ? AND id = ANY (?)""")
                .params(account, generation, ids)
                .query(row -> {
                    found.put(
                            ByteBuffer.wrap(row.getBytes("id")),
                            new Current(
                                    ByteBuffer.wrap(row.getBytes("project_id")),
                                    row.getLong("rev"),
                                    row.getBoolean("is_history")));
                });
        return found;
    }

    /** Every record needs its project, which is what the plan counts. */
    private void requireProjects(UUID account, long generation, long seq) {
        long orphans = db.sql("""
                SELECT count(*) FROM record r
                WHERE r.account_id = ? AND r.generation = ? AND r.seq = ? AND r.payload IS NOT NULL AND NOT r.is_deleted
                  AND NOT EXISTS (
                      SELECT 1 FROM record p
                      WHERE p.account_id = r.account_id AND p.generation = r.generation
                        AND p.id = r.project_id AND p.id = p.project_id
                        AND p.payload IS NOT NULL
                        AND (r.is_history OR NOT p.is_deleted))""")
                .params(account, generation, seq)
                .query(Long.class)
                .single();
        Input.require(orphans == 0);
    }

    /**
     * An account over its limits, because its plan became smaller, can still change what it has. Removing
     * is allowed for longer, because a full account has to be able to make room and its links also count.
     */
    private static void requireRoom(
            Settings.Plan plan, Accounts.Usage before, Accounts.Usage after, boolean isRemoval) {
        if (after.projects() > plan.projects() && after.projects() > before.projects()) {
            throw ApiException.limit("projects", plan.projects());
        }
        if (after.records() > plan.records() && after.records() > before.records()) {
            throw ApiException.limit("records", plan.records());
        }
        if (after.bytes() > (isRemoval ? 2 : 1) * plan.bytes() && after.bytes() > before.bytes()) {
            throw ApiException.limit("bytes", plan.bytes());
        }
    }

    /**
     * Returns the links after one, with the records whose last change is among them. The others come
     * with the page that has their last change.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Page pull(UUID account, long generation, long after) {
        accounts.requireGeneration(account, generation);
        Chain chain = chain(account);
        List<Link> links = new ArrayList<>();
        List<Record> records = new ArrayList<>();
        long size = 0;
        long seq = after;
        while (seq < chain.seq() && links.size() < LINKS_PER_PAGE && size < LARGEST_PAGE) {
            seq++;
            links.add(db.sql("SELECT seq, contents, code FROM link WHERE account_id = ? AND generation = ? AND seq = ?")
                    .params(account, generation, seq)
                    .query((row, number) -> new Link(
                            row.getLong("seq"),
                            Secrets.encode(row.getBytes("contents")),
                            Secrets.encode(row.getBytes("code"))))
                    .single());
            List<Record> changed = db.sql("""
                    SELECT id, rev, payload FROM record
                    WHERE account_id = ? AND generation = ? AND seq = ? AND payload IS NOT NULL ORDER BY id""")
                    .params(account, generation, seq)
                    .query((row, number) -> new Record(
                            Secrets.encode(row.getBytes("id")),
                            row.getLong("rev"),
                            Secrets.encode(row.getBytes("payload"))))
                    .list();
            for (Record record : changed) {
                size += record.payload().length();
            }
            size += links.getLast().link().length();
            records.addAll(changed);
        }
        return new Page(links, records, chain.seq(), Secrets.encode(chain.head()), seq < chain.seq());
    }
}
