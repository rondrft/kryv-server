package kryv.server.sync;

import java.util.List;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import kryv.server.web.RateLimiter;
import kryv.server.web.RecentSignIn;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Changes between the devices of an account. */
@RestController
class SyncController {
    /**
     * A record, with its contents encrypted.
     *
     * @param base revision that it replaces, or zero for a new one
     * @param history whether it is a previous value, which the plan keeps for a time
     * @param payload nothing when the user stops synchronizing the project
     */
    record Change(String id, String project, long base, boolean deleted, boolean history, String payload) {}

    /**
     * Several changes that are accepted together, with their link in the chain.
     *
     * @param generation counts the vault keys that the account has had
     */
    record Push(long generation, String previous, String link, String code, List<Change> records) {}

    record Start(long generation) {}

    record Started(String rotation, long generation) {}

    record NewKeys(long base, String contents) {}

    /**
     * The end of a change of the vault key.
     *
     * @param replaced head of the chain that it takes the place of
     * @param head head of the new one
     */
    record Commit(String rotation, String replaced, String head, NewKeys keys) {}

    record Committed(long generation, long version) {}

    record Head(long seq, String head) {}

    record Link(long seq, String link, String code) {}

    record Record(String id, long rev, String payload) {}

    record Page(List<Link> links, List<Record> records, long seq, String head, boolean more) {}

    private final SyncService sync;
    private final Rotations rotations;
    private final RateLimiter limiter;

    SyncController(SyncService sync, Rotations rotations, RateLimiter limiter) {
        this.sync = sync;
        this.rotations = rotations;
        this.limiter = limiter;
    }

    @PostMapping("/v1/sync/push")
    Head push(Caller caller, @RequestBody Push push) {
        limiter.check(RateLimiter.Kind.PUSH, caller.device().toString());
        return sync.push(caller, push);
    }

    @GetMapping("/v1/sync/pull")
    Page pull(Caller caller, @RequestParam long generation, @RequestParam long after) {
        Input.require(after >= 0);
        return sync.pull(caller.account(), generation, after);
    }

    /** It ends with everything replaced and the other devices asking for a key, so not from any computer. */
    @RecentSignIn
    @PostMapping("/v1/sync/rotation")
    Started start(Caller caller, @RequestBody Start start) {
        limiter.check(RateLimiter.Kind.KEYS, caller.device().toString());
        return rotations.start(caller, start.generation());
    }

    @PostMapping("/v1/sync/rotation/{id}/push")
    Head push(Caller caller, @PathVariable String id, @RequestBody Push push) {
        limiter.check(RateLimiter.Kind.PUSH, caller.device().toString());
        return rotations.push(caller, id, push);
    }

    @PostMapping("/v1/sync/rotation/commit")
    Committed commit(Caller caller, @RequestBody Commit commit) {
        limiter.check(RateLimiter.Kind.KEYS, caller.device().toString());
        Input.require(commit.keys() != null);
        return rotations.commit(caller, commit);
    }
}
