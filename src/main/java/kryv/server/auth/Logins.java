package kryv.server.auth;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import kryv.server.Settings;
import kryv.server.account.Accounts;
import kryv.server.account.Devices;
import kryv.server.auth.Sessions.Tokens;
import kryv.server.security.DeviceSignature;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Signing in, from the browser to the session of a device. Each step can happen once and only in the
 * browser that started it, and the code at the end is useless without the verifier of the client.
 */
@Component
public class Logins {
    private static final Duration BROWSER = Duration.ofMinutes(10);
    private static final Duration CODE = Duration.ofMinutes(1);
    /** Time to choose which device to replace. */
    private static final Duration CHOICE = Duration.ofMinutes(5);

    /** What a client asks for. */
    public record Start(String provider, byte[] challenge, int port, String state, String deviceName) {}

    /** What to do next, and the cookie that ties the rest to this browser. */
    public record Started(String cookie, Optional<URI> provider) {
        @Override
        public String toString() {
            return "Started[hidden]";
        }
    }

    /** What the user has to confirm. */
    public record Question(String loginName, String deviceName, String formToken) {
        @Override
        public String toString() {
            return "Question[hidden]";
        }
    }

    /** The result of an exchange. */
    public record SignedIn(UUID account, UUID device, Tokens tokens) {}

    private record Row(
            UUID id,
            String stage,
            String provider,
            String nonce,
            String verifier,
            byte[] challenge,
            int port,
            String clientState,
            String deviceName,
            UUID account,
            long subject,
            String loginName,
            OffsetDateTime identifiedAt,
            OffsetDateTime choiceUntil) {
        @Override
        public String toString() {
            return "Row[" + id + "]";
        }
    }

    private final JdbcClient db;
    private final Clock clock;
    private final Settings settings;
    private final Map<String, OAuthProvider> providers;
    private final Accounts accounts;
    private final Devices devices;
    private final Sessions sessions;
    private final SecurityLog log;

    Logins(
            JdbcClient db,
            Clock clock,
            Settings settings,
            java.util.List<OAuthProvider> providers,
            Accounts accounts,
            Devices devices,
            Sessions sessions,
            SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.settings = settings;
        this.providers = providers.stream().collect(Collectors.toMap(OAuthProvider::name, Function.identity()));
        this.accounts = accounts;
        this.devices = devices;
        this.sessions = sessions;
        this.log = log;
    }

    /** Starts a sign-in. Passkeys and recovery codes have no provider to go to. */
    public Started start(Start start) {
        String cookie = Secrets.token();
        String state = Secrets.token();
        String nonce = Secrets.token();
        String verifier = Secrets.token();
        OAuthProvider provider = providers.get(start.provider());
        boolean isLocal = "passkey".equals(start.provider()) || "recovery".equals(start.provider());
        if (!isLocal && (provider == null || !provider.isEnabled())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "provider");
        }
        db.sql("""
                INSERT INTO login (id, stage, cookie_hash, provider, state_hash, nonce, provider_verifier,
                                   challenge, port, client_state, device_name, expires_at)
                VALUES (?, 'started', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(
                        UUID.randomUUID(),
                        Secrets.sha256(cookie),
                        start.provider(),
                        Secrets.sha256(state),
                        nonce,
                        verifier,
                        start.challenge(),
                        start.port(),
                        start.state(),
                        start.deviceName(),
                        OffsetDateTime.now(clock).plus(BROWSER))
                .update();
        Optional<URI> target = Optional.ofNullable(provider)
                .map(it -> it.authorize(
                        state, nonce, Secrets.encode(Secrets.sha256(verifier)), callback(start.provider())));
        return new Started(cookie, target);
    }

    private URI callback(String provider) {
        return URI.create(settings.origin() + "/v1/auth/" + provider + "/callback");
    }

    /** The user came back from the provider. */
    public boolean finishProvider(String providerName, String cookie, String state, String code) {
        OAuthProvider provider = providers.get(providerName);
        if (provider == null || !provider.isEnabled()) {
            return false;
        }
        // The state is spent before asking the provider, so that it works once even at the same time.
        Optional<Row> row = db.sql("""
                UPDATE login SET stage = 'returned', state_hash = NULL
                WHERE cookie_hash = ? AND state_hash = ? AND provider = ? AND stage = 'started' AND expires_at > ?
                RETURNING *""")
                .params(Secrets.sha256(cookie), Secrets.sha256(state), providerName, OffsetDateTime.now(clock))
                .query(Logins::row)
                .optional();
        if (row.isEmpty()) {
            return false;
        }
        Optional<OAuthProvider.Identity> identity = provider.identify(code, row.get().verifier(), callback(providerName))
                .filter(it -> it.nonce().isEmpty() || isSame(it.nonce().get(), row.get().nonce()));
        if (identity.isEmpty()) {
            log.recordRefusal(Event.SIGN_IN_REFUSED, null, null);
            return false;
        }
        db.sql("""
                UPDATE login SET stage = 'identified', subject = ?, login_name = ?, provider_verifier = NULL,
                                 identified_at = ?
                WHERE id = ? AND stage = 'returned'""")
                .params(identity.get().subject(), identity.get().login(), OffsetDateTime.now(clock), row.get().id())
                .update();
        return true;
    }

    /** The challenge that a passkey has to sign, if this browser is signing in with one. */
    public Optional<byte[]> passkeyChallenge(String cookie) {
        return find(cookie, "started")
                .filter(row -> "passkey".equals(row.provider()))
                .flatMap(row -> Secrets.decode(row.verifier()));
    }

    /** The user proved to own an account with something other than a provider. */
    public boolean finishLocal(String cookie, String provider, UUID account, String loginName) {
        return db.sql("""
                UPDATE login SET stage = 'identified', account_id = ?, login_name = ?, provider_verifier = NULL,
                                 identified_at = ?
                WHERE cookie_hash = ? AND provider = ? AND stage = 'started' AND expires_at > ?""")
                        .params(
                                account,
                                loginName,
                                OffsetDateTime.now(clock),
                                Secrets.sha256(cookie),
                                provider,
                                OffsetDateTime.now(clock))
                        .update()
                == 1;
    }

    /** Whether this browser is at the start of a sign-in of this kind. */
    public boolean isStarted(String cookie, String provider) {
        return find(cookie, "started").filter(row -> provider.equals(row.provider())).isPresent();
    }

    public Optional<Question> question(String cookie) {
        return find(cookie, "identified").map(row -> new Question(row.loginName(), row.deviceName(), row.nonce()));
    }

    /** The user said yes or no. Returns where to send the browser: always to this same computer. */
    public Optional<URI> answer(String cookie, String formToken, boolean isApproved) {
        Optional<Row> row = find(cookie, "identified").filter(it -> isSame(it.nonce(), formToken));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        String back = "http://127.0.0.1:" + row.get().port() + "/callback?state=" + row.get().clientState();
        if (!isApproved) {
            db.sql("DELETE FROM login WHERE id = ?").param(row.get().id()).update();
            return Optional.of(URI.create(back + "&error=refused"));
        }
        String code = Secrets.token();
        int changed = db.sql("""
                UPDATE login SET stage = 'approved', code_hash = ?, expires_at = ?
                WHERE id = ? AND stage = 'identified'""")
                .params(Secrets.sha256(code), OffsetDateTime.now(clock).plus(CODE), row.get().id())
                .update();
        return changed == 1 ? Optional.of(URI.create(back + "&code=" + code)) : Optional.empty();
    }

    /**
     * Exchanges the code for a session of the device that signs it. If the plan has no room for another
     * device, the code stays valid so that the client can name the one to replace: otherwise nobody
     * could sign in after losing a computer. Asking again does not give more time.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public SignedIn exchange(
            String code, byte[] verifier, String publicKeyText, byte[] publicKey, byte[] signature, Optional<UUID> replace) {
        // Whoever closes a door locks the account first and then ends its sign-ins.
        db.sql("""
                SELECT 1 FROM account WHERE id = (
                    SELECT coalesce(l.account_id, i.account_id)
                    FROM login l LEFT JOIN identity i ON i.provider = l.provider AND i.subject = l.subject
                    WHERE l.code_hash = ?) FOR NO KEY UPDATE""")
                .param(Secrets.sha256(code))
                .query()
                .listOfRows();
        Row row = db.sql("SELECT * FROM login WHERE code_hash = ? AND stage = 'approved' AND expires_at > ? FOR UPDATE")
                .params(Secrets.sha256(code), OffsetDateTime.now(clock))
                .query(Logins::row)
                .optional()
                .orElseThrow(Logins::badCode);
        String message = DeviceSignature.registration(settings.origin(), code, publicKeyText);
        boolean isRight = Secrets.areEqual(Secrets.sha256(verifier), row.challenge())
                && DeviceSignature.isValid(publicKey, message, signature);
        if (!isRight) {
            // Whoever has the code without the verifier does not get a second try.
            delete(row);
            log.record(Event.SIGN_IN_REFUSED, row.account(), null);
            throw badCode();
        }
        UUID account = row.account() != null
                ? row.account()
                : accounts.findOrCreate(row.provider(), row.subject(), row.loginName());
        Devices.Registration registration = devices.register(account, publicKey, row.deviceName(), replace);
        switch (registration) {
            case Devices.Registration.Full full -> {
                OffsetDateTime until = row.choiceUntil() != null
                        ? row.choiceUntil()
                        : OffsetDateTime.now(clock).plus(CHOICE);
                db.sql("UPDATE login SET account_id = ?, expires_at = ?, choice_until = ? WHERE id = ?")
                        .params(account, until, until, row.id())
                        .update();
                log.record(Event.DEVICE_LIMIT, account, null);
                throw new ApiException(
                        HttpStatus.PAYMENT_REQUIRED,
                        "limit",
                        Map.of("limit", "devices", "most", full.most(), "devices", full.devices()));
            }
            case Devices.Registration.Foreign foreign -> {
                delete(row);
                throw new ApiException(HttpStatus.CONFLICT, "device_key");
            }
            case Devices.Registration.Done done -> {
                delete(row);
                Tokens tokens = sessions.start(done.device(), row.identifiedAt());
                log.record(Event.SIGNED_IN, account, done.device());
                return new SignedIn(account, done.device(), tokens);
            }
        }
    }

    private static ApiException badCode() {
        return new ApiException(HttpStatus.BAD_REQUEST, "code");
    }

    private void delete(Row row) {
        db.sql("DELETE FROM login WHERE id = ?").param(row.id()).update();
    }

    private Optional<Row> find(String cookie, String stage) {
        return db.sql("SELECT * FROM login WHERE cookie_hash = ? AND stage = ? AND expires_at > ?")
                .params(Secrets.sha256(cookie), stage, OffsetDateTime.now(clock))
                .query(Logins::row)
                .optional();
    }

    private static boolean isSame(String left, String right) {
        return Secrets.areEqual(Secrets.sha256(left), Secrets.sha256(right));
    }

    private static Row row(java.sql.ResultSet row, int number) throws java.sql.SQLException {
        return new Row(
                row.getObject("id", UUID.class),
                row.getString("stage"),
                row.getString("provider"),
                row.getString("nonce"),
                row.getString("provider_verifier"),
                row.getBytes("challenge"),
                row.getInt("port"),
                row.getString("client_state"),
                row.getString("device_name"),
                row.getObject("account_id", UUID.class),
                row.getLong("subject"),
                row.getString("login_name"),
                row.getObject("identified_at", OffsetDateTime.class),
                row.getObject("choice_until", OffsetDateTime.class));
    }
}
