package kryv.server.passkey;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import kryv.server.web.Open;
import kryv.server.web.RateLimiter;
import kryv.server.web.RecentSignIn;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Adds and removes passkeys. The application asks, and the browser creates them. */
@RestController
class PasskeyController {
    record PasskeyList(List<Passkeys.Passkey> passkeys) {}

    record Name(String name) {}

    record Ticket(String ticket) {
        @Override
        public String toString() {
            return "Ticket[hidden]";
        }
    }

    record NewPasskey(String ticket, String credential) {
        @Override
        public String toString() {
            return "NewPasskey[hidden]";
        }
    }

    private final Passkeys passkeys;
    private final Settings settings;
    private final RateLimiter limiter;

    PasskeyController(Passkeys passkeys, Settings settings, RateLimiter limiter) {
        this.passkeys = passkeys;
        this.settings = settings;
        this.limiter = limiter;
    }

    @GetMapping("/v1/passkeys")
    PasskeyList list(Caller caller) {
        return new PasskeyList(passkeys.list(caller.account()));
    }

    @RecentSignIn
    @PostMapping("/v1/passkeys")
    Map<String, String> begin(Caller caller, @RequestBody Name name) {
        String ticket = passkeys.ticket(caller.account(), caller.device(), Input.name(name.name()));
        return Map.of("url", settings.origin() + "/v1/passkeys/add#" + ticket);
    }

    @Open
    @PostMapping(path = "/v1/passkeys/options", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> options(@RequestBody Ticket ticket, HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        Input.bytes(ticket.ticket(), 32);
        return passkeys.creationOptions(ticket.ticket());
    }

    @Open
    @PostMapping(path = "/v1/passkeys/finish", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void finish(@RequestBody NewPasskey passkey, HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        Input.bytes(passkey.ticket(), 32);
        Input.require(passkey.credential() != null);
        passkeys.add(passkey.ticket(), passkey.credential());
    }

    @RecentSignIn
    @DeleteMapping("/v1/passkeys/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(Caller caller, @PathVariable UUID id) {
        passkeys.remove(caller.account(), caller.device(), id);
    }
}
