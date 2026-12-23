package kryv.server.passkey;

import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.AttestedCredentialDataConverter;
import com.webauthn4j.converter.exception.DataConversionException;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import com.webauthn4j.verifier.exception.MaliciousCounterValueException;
import com.webauthn4j.verifier.exception.VerificationException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import kryv.server.Settings;
import kryv.server.account.Accounts;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog;
import kryv.server.security.SecurityLog.Event;
import kryv.server.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;

/** Passkeys, always with verification of the user, because they are enough to sign in. */
@Component
public class Passkeys {
    private static final Duration TICKET = Duration.ofMinutes(5);
    private static final int MOST = 20;
    private static final List<PublicKeyCredentialParameters> ALGORITHMS = List.of(
            algorithm(COSEAlgorithmIdentifier.ES256),
            algorithm(COSEAlgorithmIdentifier.EdDSA),
            algorithm(COSEAlgorithmIdentifier.RS256));

    /** A passkey as its owner sees it. Times are Unix milliseconds. */
    public record Passkey(UUID id, String name, long created) {}

    private record Ticket(UUID account, UUID device, byte[] challenge, String name) {}

    private record Stored(
            UUID id, UUID account, byte[] credential, long signCount, boolean isBackupEligible, boolean isBackedUp) {}

    private final WebAuthnManager webAuthn = WebAuthnManager.createNonStrictWebAuthnManager();
    private final AttestedCredentialDataConverter converter = new AttestedCredentialDataConverter(new ObjectConverter());
    private final JdbcClient db;
    private final Clock clock;
    private final Settings settings;
    private final Accounts accounts;
    private final WaysIn waysIn;
    private final SecurityLog log;

    Passkeys(JdbcClient db, Clock clock, Settings settings, Accounts accounts, WaysIn waysIn, SecurityLog log) {
        this.db = db;
        this.clock = clock;
        this.settings = settings;
        this.accounts = accounts;
        this.waysIn = waysIn;
        this.log = log;
    }

    private static PublicKeyCredentialParameters algorithm(COSEAlgorithmIdentifier algorithm) {
        return new PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, algorithm);
    }

    private String site() {
        return settings.publicUrl().getHost();
    }

    private ServerProperty server(byte[] challenge) {
        return ServerProperty.builder()
                .origin(new Origin(settings.origin()))
                .rpId(site())
                .challenge(new DefaultChallenge(challenge))
                .build();
    }

    public List<Passkey> list(UUID account) {
        return db.sql("SELECT id, name, created_at FROM passkey WHERE account_id = ? ORDER BY created_at, id")
                .param(account)
                .query((row, number) -> new Passkey(
                        row.getObject("id", UUID.class),
                        row.getString("name"),
                        row.getObject("created_at", OffsetDateTime.class).toInstant().toEpochMilli()))
                .list();
    }

    private void requireRoom(UUID account) {
        if (list(account).size() >= MOST) {
            throw ApiException.limit("passkeys", MOST);
        }
    }

    /** Lets a browser, where the user has no session, add one passkey. */
    public String ticket(UUID account, UUID device, String name) {
        requireRoom(account);
        String ticket = Secrets.token();
        db.sql("""
                INSERT INTO passkey_ticket (ticket_hash, account_id, device_id, challenge, name, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)""")
                .params(
                        Secrets.sha256(ticket),
                        account,
                        device,
                        Secrets.random(32),
                        name,
                        OffsetDateTime.now(clock).plus(TICKET))
                .update();
        return ticket;
    }

    /** What the browser needs to create the passkey. */
    public Map<String, Object> creationOptions(String ticket) {
        Ticket found = findTicket(ticket, false);
        List<Map<String, Object>> existing = db.sql("SELECT credential_id FROM passkey WHERE account_id = ?")
                .param(found.account())
                .query((row, number) ->
                        Map.<String, Object>of("type", "public-key", "id", Secrets.encode(row.getBytes("credential_id"))))
                .list();
        String login = accounts.loginName(found.account());
        return Map.of(
                "rp", Map.of("id", site(), "name", "Kryv"),
                "user", Map.of("id", Secrets.encode(bytes(found.account())), "name", login, "displayName", login),
                "challenge", Secrets.encode(found.challenge()),
                "pubKeyCredParams",
                        ALGORITHMS.stream()
                                .map(it -> Map.of("type", "public-key", "alg", it.getAlg().getValue()))
                                .toList(),
                "excludeCredentials", existing,
                "authenticatorSelection",
                        Map.of("residentKey", "required", "requireResidentKey", true, "userVerification", "required"),
                "attestation", "none");
    }

    @Transactional
    public void add(String ticket, String response) {
        Ticket found = findTicket(ticket, true);
        db.sql("DELETE FROM passkey_ticket WHERE ticket_hash = ?")
                .param(Secrets.sha256(ticket))
                .update();
        accounts.lock(found.account(), found.device());
        requireRoom(found.account());
        RegistrationData data;
        try {
            data = webAuthn.verifyRegistrationResponseJSON(
                    response, new RegistrationParameters(server(found.challenge()), ALGORITHMS, true, true));
        } catch (DataConversionException
                | JacksonException
                | VerificationException
                | NullPointerException
                | ClassCastException e) {
            throw refused();
        }
        var authenticator = Objects.requireNonNull(data.getAttestationObject()).getAuthenticatorData();
        var credential = Objects.requireNonNull(authenticator.getAttestedCredentialData());
        UUID id = UUID.randomUUID();
        int added = db.sql("""
                INSERT INTO passkey (id, account_id, credential_id, credential, sign_count, is_backup_eligible,
                                     is_backed_up, name, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""")
                .params(
                        id,
                        found.account(),
                        credential.getCredentialId(),
                        converter.convert(credential),
                        authenticator.getSignCount(),
                        authenticator.isFlagBE(),
                        authenticator.isFlagBS(),
                        found.name(),
                        OffsetDateTime.now(clock))
                .update();
        if (added == 0) {
            throw refused();
        }
        log.record(Event.PASSKEY_ADDED, found.account(), found.device());
    }

    private Ticket findTicket(String ticket, boolean isLast) {
        // A device that was revoked after asking must not leave a passkey behind.
        String sql = """
                SELECT t.* FROM passkey_ticket t JOIN device d ON d.id = t.device_id
                WHERE t.ticket_hash = ? AND t.expires_at > ? AND d.revoked_at IS NULL""";
        return db.sql(isLast ? sql + " FOR UPDATE OF t" : sql)
                .params(Secrets.sha256(ticket), OffsetDateTime.now(clock))
                .query((row, number) -> new Ticket(
                        row.getObject("account_id", UUID.class),
                        row.getObject("device_id", UUID.class),
                        row.getBytes("challenge"),
                        row.getString("name")))
                .optional()
                .orElseThrow(Passkeys::refused);
    }

    /** What the browser needs to sign in. It names no passkey, so it says nothing about who has one. */
    public Map<String, Object> requestOptions(byte[] challenge) {
        return Map.of("challenge", Secrets.encode(challenge), "rpId", site(), "userVerification", "required");
    }

    /** Checks the answer of a passkey and returns its account. */
    @Transactional
    public Optional<UUID> verify(byte[] challenge, String response) {
        AuthenticationData data;
        try {
            data = webAuthn.parseAuthenticationResponseJSON(response);
        } catch (DataConversionException | JacksonException | NullPointerException | ClassCastException e) {
            // The library does not check that the parts are there, nor what they are.
            return Optional.empty();
        }
        if (data.getCredentialId() == null || data.getAuthenticatorData() == null) {
            return Optional.empty();
        }
        db.sql("SELECT 1 FROM account WHERE id = (SELECT account_id FROM passkey WHERE credential_id = ?) FOR NO KEY UPDATE")
                .param(data.getCredentialId())
                .query()
                .listOfRows();
        Optional<Stored> found = db.sql("SELECT * FROM passkey WHERE credential_id = ? FOR UPDATE")
                .param(data.getCredentialId())
                .query((row, number) -> new Stored(
                        row.getObject("id", UUID.class),
                        row.getObject("account_id", UUID.class),
                        row.getBytes("credential"),
                        row.getLong("sign_count"),
                        row.getBoolean("is_backup_eligible"),
                        row.getBoolean("is_backed_up")))
                .optional();
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Stored passkey = found.get();
        byte[] user = data.getUserHandle();
        if (user != null && !Secrets.areEqual(user, bytes(passkey.account()))) {
            return Optional.empty();
        }
        var credential = new CredentialRecordImpl(
                new NoneAttestationStatement(),
                true,
                passkey.isBackupEligible(),
                passkey.isBackedUp(),
                passkey.signCount(),
                converter.convert(passkey.credential()),
                null,
                null,
                null,
                null);
        try {
            webAuthn.verify(data, new AuthenticationParameters(server(challenge), credential, null, true, true));
        } catch (MaliciousCounterValueException e) {
            // Not on its own connection: this one is taken, and many at once would wait for each other.
            log.record(Event.PASSKEY_CLONED, passkey.account(), null);
            return Optional.empty();
        } catch (VerificationException | NullPointerException e) {
            return Optional.empty();
        }
        var authenticator = Objects.requireNonNull(data.getAuthenticatorData());
        db.sql("UPDATE passkey SET sign_count = ?, is_backed_up = ?, last_used_at = ? WHERE id = ?")
                .params(authenticator.getSignCount(), authenticator.isFlagBS(), OffsetDateTime.now(clock), passkey.id())
                .update();
        return Optional.of(passkey.account());
    }

    @Transactional
    public void remove(UUID account, UUID device, UUID passkey) {
        accounts.lock(account, device);
        accounts.endSignIns(account);
        int removed = db.sql("DELETE FROM passkey WHERE id = ? AND account_id = ?")
                .params(passkey, account)
                .update();
        if (removed == 0) {
            throw ApiException.notFound();
        }
        waysIn.requireEnough(account);
        log.record(Event.PASSKEY_REMOVED, account, device);
    }

    private static ApiException refused() {
        return new ApiException(HttpStatus.BAD_REQUEST, "passkey");
    }

    private static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }
}
