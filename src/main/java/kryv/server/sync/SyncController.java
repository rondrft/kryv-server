package kryv.server.sync;

import java.util.List;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import kryv.server.web.RateLimiter;
import org.springframework.web.bind.annotation.GetMapping;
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

    /** Several changes that are accepted together, with their link in the chain. */
    record Push(String previous, String link, String code, List<Change> records) {}

    record Head(long seq, String head) {}

    record Link(long seq, String link, String code) {}

    record Record(String id, long rev, String payload) {}

    record Page(List<Link> links, List<Record> records, long seq, String head, boolean more) {}

    private final SyncService sync;
    private final RateLimiter limiter;

    SyncController(SyncService sync, RateLimiter limiter) {
        this.sync = sync;
        this.limiter = limiter;
    }

    @PostMapping("/v1/sync/push")
    Head push(Caller caller, @RequestBody Push push) {
        limiter.check(RateLimiter.Kind.PUSH, caller.device().toString());
        return sync.push(caller, push);
    }

    @GetMapping("/v1/sync/pull")
    Page pull(Caller caller, @RequestParam long after) {
        Input.require(after >= 0);
        return sync.pull(caller.account(), after);
    }
}
