package kryv.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import kryv.server.account.Accounts;
import kryv.server.passkey.Passkeys;
import kryv.server.passkey.WaysIn;
import kryv.server.web.ApiException;
import kryv.server.web.Input;
import kryv.server.web.Open;
import kryv.server.web.RateLimiter;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/** The part of a sign-in that happens in the browser of the user. */
@RestController
class BrowserController {
    /** The prefix makes browsers refuse it unless it is only for this host and over TLS. */
    static final String COOKIE = "__Host-kryv-login";

    private static final int CHALLENGE = 32;
    private static final int FIRST_PORT = 1024;
    private static final int LAST_PORT = 65535;
    // The answer goes back to a port of this computer, which form-action also covers.
    private static final String POLICY = "default-src 'none'; style-src 'self'; script-src 'self'; connect-src 'self'; "
            + "form-action 'self' http://127.0.0.1:*; frame-ancestors 'none'; base-uri 'none'";

    /** The answer of a passkey, exactly as the browser gives it. */
    record PasskeyAnswer(String credential) {}

    private final Logins logins;
    private final Passkeys passkeys;
    private final WaysIn waysIn;
    private final Accounts accounts;
    private final RateLimiter limiter;

    BrowserController(Logins logins, Passkeys passkeys, WaysIn waysIn, Accounts accounts, RateLimiter limiter) {
        this.logins = logins;
        this.passkeys = passkeys;
        this.waysIn = waysIn;
        this.accounts = accounts;
        this.limiter = limiter;
    }

    @Open
    @GetMapping("/v1/auth/start")
    ResponseEntity<String> start(
            @RequestParam String provider,
            @RequestParam String challenge,
            @RequestParam int port,
            @RequestParam String state,
            @RequestParam String device,
            HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        Input.require(port >= FIRST_PORT && port <= LAST_PORT);
        Logins.Started started = logins.start(new Logins.Start(
                provider, Input.bytes(challenge, CHALLENGE), port, Input.state(state), Input.name(device)));
        String cookie = cookie(started.cookie(), Duration.ofMinutes(10));
        if (started.provider().isPresent()) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(started.provider().get())
                    .header("Set-Cookie", cookie)
                    .build();
        }
        String body = "passkey".equals(provider)
                ? """
                    <h1>Sign in with a passkey</h1>
                    <p id="message">Your browser will ask for your passkey.</p>
                    <button id="passkey" type="button">Use a passkey</button>
                    <script src="/v1/auth/passkey.js"></script>"""
                : """
                    <h1>Sign in with a recovery code</h1>
                    <p>Each code works once.</p>
                    <form method="post" action="/v1/auth/recovery">
                    <label for="code">Recovery code</label>
                    <input id="code" name="code" autocomplete="off" spellcheck="false" required maxlength="40">
                    <button>Continue</button></form>""";
        return page(HttpStatus.OK, "Sign in", body, Optional.of(cookie));
    }

    @Open
    @GetMapping("/v1/auth/{provider}/callback")
    ResponseEntity<String> callback(
            @PathVariable String provider,
            @RequestParam(defaultValue = "") String code,
            @RequestParam(defaultValue = "") String state,
            @CookieValue(name = COOKIE, defaultValue = "") String cookie,
            HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        boolean isDone = code.length() <= 512
                && !code.isEmpty()
                && logins.finishProvider(provider, cookie, state, code);
        return isDone ? toConfirmation() : failed();
    }

    @Open
    @GetMapping("/v1/auth/passkey/options")
    Map<String, Object> passkeyOptions(@CookieValue(name = COOKIE, defaultValue = "") String cookie) {
        return passkeys.requestOptions(logins.passkeyChallenge(cookie).orElseThrow(ApiException::invalid));
    }

    /** One transaction, so that nobody removes the passkey between checking it and using it. */
    @Open
    @Transactional(noRollbackFor = ApiException.class)
    @PostMapping(path = "/v1/auth/passkey", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> passkey(
            @CookieValue(name = COOKIE, defaultValue = "") String cookie,
            @RequestBody PasskeyAnswer answer,
            HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.SIGN_IN, request.getRemoteAddr());
        Input.require(answer.credential() != null);
        byte[] challenge = logins.passkeyChallenge(cookie).orElseThrow(ApiException::invalid);
        UUID account = passkeys.verify(challenge, answer.credential())
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "passkey"));
        if (!logins.finishLocal(cookie, "passkey", account, accounts.loginName(account))) {
            throw ApiException.invalid();
        }
        return Map.of("next", "/v1/auth/confirm");
    }

    /** One transaction, for the same reason. */
    @Open
    @Transactional
    @PostMapping(path = "/v1/auth/recovery", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> recovery(
            @CookieValue(name = COOKIE, defaultValue = "") String cookie,
            @RequestParam String code,
            HttpServletRequest request) {
        limiter.check(RateLimiter.Kind.RECOVERY, request.getRemoteAddr());
        // First the browser, so that a page of somebody else cannot make it spend a code.
        if (code.length() > 64 || !logins.isStarted(cookie, "recovery")) {
            return failed();
        }
        Optional<UUID> account = waysIn.useCode(code);
        boolean isDone = account.isPresent()
                && logins.finishLocal(cookie, "recovery", account.get(), accounts.loginName(account.get()));
        return isDone ? toConfirmation() : failed();
    }

    @Open
    @GetMapping("/v1/auth/confirm")
    ResponseEntity<String> confirm(@CookieValue(name = COOKIE, defaultValue = "") String cookie) {
        Optional<Logins.Question> question = logins.question(cookie);
        if (question.isEmpty()) {
            return failed();
        }
        String body = """
                <h1>Connect this computer?</h1>
                <p>Kryv on <strong>%s</strong> will sign in as <strong>%s</strong>.</p>
                <p>Continue only if you have just asked for it in Kryv, on this computer.</p>
                <form method="post" action="/v1/auth/confirm">
                <input type="hidden" name="token" value="%s">
                <button name="answer" value="yes">Connect</button>
                <button name="answer" value="no" class="quiet">Cancel</button></form>"""
                .formatted(
                        HtmlUtils.htmlEscape(question.get().deviceName()),
                        HtmlUtils.htmlEscape(question.get().loginName()),
                        HtmlUtils.htmlEscape(question.get().formToken()));
        return page(HttpStatus.OK, "Connect this computer", body, Optional.empty());
    }

    @Open
    @PostMapping(path = "/v1/auth/confirm", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<String> answer(
            @CookieValue(name = COOKIE, defaultValue = "") String cookie,
            @RequestParam String token,
            @RequestParam String answer) {
        Optional<URI> back = logins.answer(cookie, token, "yes".equals(answer));
        if (back.isEmpty()) {
            return failed();
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(back.get())
                .header("Set-Cookie", cookie("", Duration.ZERO))
                .build();
    }

    @Open
    @GetMapping("/v1/passkeys/add")
    ResponseEntity<String> addPasskey() {
        // The ticket comes after the # of the address, which browsers do not send, so no log has it.
        String body = """
                <h1>Add a passkey</h1>
                <p id="message">Your browser will ask where to keep it.</p>
                <button id="passkey" type="button" data-add>Add a passkey</button>
                <script src="/v1/auth/passkey.js"></script>""";
        return page(HttpStatus.OK, "Add a passkey", body, Optional.empty());
    }

    @Open
    @GetMapping(path = "/v1/auth/passkey.js", produces = "text/javascript")
    ResponseEntity<byte[]> script() throws IOException {
        return file("static/passkey.js", "text/javascript");
    }

    @Open
    @GetMapping(path = "/v1/auth/style.css", produces = "text/css")
    ResponseEntity<byte[]> style() throws IOException {
        return file("static/style.css", "text/css");
    }

    private static ResponseEntity<byte[]> file(String path, String type) throws IOException {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(type + ";charset=UTF-8"))
                .cacheControl(CacheControl.noStore())
                .body(new ClassPathResource(path).getContentAsByteArray());
    }

    private static ResponseEntity<String> toConfirmation() {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(URI.create("/v1/auth/confirm"))
                .build();
    }

    private static ResponseEntity<String> failed() {
        return page(
                HttpStatus.BAD_REQUEST,
                "Not signed in",
                "<h1>This sign-in did not work</h1><p>Go back to Kryv and start again.</p>",
                Optional.empty());
    }

    private static ResponseEntity<String> page(
            HttpStatus status, String title, String body, Optional<String> cookie) {
        String html = """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s - Kryv</title><link rel="stylesheet" href="/v1/auth/style.css"></head>
                <body><main>%s</main></body></html>
                """.formatted(title, body);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .header("Content-Security-Policy", POLICY);
        cookie.ifPresent(it -> response.header("Set-Cookie", it));
        return response.body(html);
    }

    private static String cookie(String value, Duration age) {
        return ResponseCookie.from(COOKIE, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(age)
                .build()
                .toString();
    }
}
