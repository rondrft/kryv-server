package kryv.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.UUID;
import kryv.server.account.Devices;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import kryv.server.web.Caller;
import kryv.server.web.Input;
import kryv.server.web.Open;
import kryv.server.web.RateLimiter;
import kryv.server.web.Renewal;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Starts, renews and ends the sessions of the devices. */
@RestController
class TokenController {
    /** The end of a sign-in. The signature proves that the device has the key. */
    record Exchange(String code, String verifier, String key, String signature, UUID replace) {
        @Override
        public String toString() {
            return "Exchange[hidden]";
        }
    }

    record Session(UUID account, UUID device, String access, String refresh, long seconds) {
        @Override
        public String toString() {
            return "Session[hidden]";
        }
    }

    private final Logins logins;
    private final Sessions sessions;
    private final Devices devices;
    private final RateLimiter limiter;
    private final SecurityLog log;

    TokenController(Logins logins, Sessions sessions, Devices devices, RateLimiter limiter, SecurityLog log) {
        this.logins = logins;
        this.sessions = sessions;
        this.devices = devices;
        this.limiter = limiter;
        this.log = log;
    }

    @Open
    @PostMapping("/v1/auth/session")
    Session exchange(@RequestBody Exchange exchange, HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        Input.bytes(exchange.code(), 32);
        Logins.SignedIn signedIn = logins.exchange(
                exchange.code(),
                verifier(exchange.verifier()),
                exchange.key(),
                Input.bytes(exchange.key(), 32),
                Input.bytes(exchange.signature(), 64),
                Optional.ofNullable(exchange.replace()));
        return session(signedIn.account(), signedIn.device(), signedIn.tokens());
    }

    /** The challenge is the hash of the text of the verifier, as in PKCE, and not of its bytes. */
    private static byte[] verifier(String text) {
        Input.bytes(text, 32);
        return text.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    @Renewal
    @PostMapping("/v1/auth/renew")
    Session renew(Caller caller, HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        Sessions.Tokens tokens = sessions.renew(caller.device(), caller.session()).orElseThrow(() -> {
            log.recordRefusal(Event.TOKEN_REUSED, caller.account(), caller.device());
            return ApiException.session();
        });
        return session(caller.account(), caller.device(), tokens);
    }

    /** The device forgets its key, so its place has to be free for another one. */
    @DeleteMapping("/v1/auth/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void end(Caller caller) {
        devices.revoke(caller.account(), caller.device(), caller.device());
        log.record(Event.SIGNED_OUT, caller.account(), caller.device());
    }

    private static Session session(UUID account, UUID device, Sessions.Tokens tokens) {
        return new Session(account, device, tokens.access(), tokens.refresh(), tokens.accessSeconds());
    }
}
