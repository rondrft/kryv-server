package kryv.server.auth;

import java.net.URI;
import java.util.Optional;

/** Somebody who says who the user is. */
public interface OAuthProvider {
    /**
     * Who signed in.
     *
     * @param subject the numeric id, which never changes hands
     * @param login the name, only to show it
     * @param nonce what the provider repeated from the request, if it supports it
     */
    record Identity(long subject, String login, Optional<String> nonce) {}

    /** The name in the paths and in the database. */
    String name();

    boolean isEnabled();

    /** Where to send the browser. */
    URI authorize(String state, String nonce, String challenge, URI redirect);

    /** Exchanges the code and forgets the token of the provider at once. Nothing if it is refused. */
    Optional<Identity> identify(String code, String verifier, URI redirect);
}
