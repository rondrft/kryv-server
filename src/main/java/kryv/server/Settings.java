package kryv.server;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Everything that depends on the installation. Secrets come only from here, that is, from the
 * environment or from a file outside the repository.
 *
 * @param publicUrl origin that the clients use, which they also sign
 * @param rateLimitFactor multiplies every rate limit
 */
@ConfigurationProperties("kryv")
public record Settings(
        URI publicUrl,
        @DefaultValue GitHub github,
        Map<String, Plan> plans,
        @DefaultValue("1") int rateLimitFactor) {

    public Settings {
        plans = Map.copyOf(plans);
        if (!plans.containsKey("free") || !plans.containsKey("pro")) {
            throw new IllegalArgumentException("kryv.plans needs the plans free and pro");
        }
        if (!isOrigin(publicUrl.toString())) {
            throw new IllegalArgumentException("kryv.public-url has to be an https origin without a path");
        }
    }

    /** Whether it is an https origin, or one of this computer, written as the clients sign it. */
    static boolean isOrigin(String text) {
        URI url;
        try {
            url = new URI(text);
        } catch (URISyntaxException e) {
            return false;
        }
        String host = url.getHost();
        if (host == null || url.getRawPath() == null) {
            return false;
        }
        boolean isLocal = "localhost".equals(host) || "127.0.0.1".equals(host);
        boolean isHttp = "http".equals(url.getScheme());
        boolean isBare = url.getRawPath().isEmpty()
                && url.getRawQuery() == null
                && url.getRawFragment() == null
                && url.getRawUserInfo() == null;
        boolean isUsualPort = url.getPort() == (isHttp ? 80 : 443);
        return isBare
                && !isUsualPort
                && host.chars().noneMatch(Character::isUpperCase)
                && ("https".equals(url.getScheme()) || (isLocal && isHttp));
    }

    /** The origin as the clients sign it. */
    public String origin() {
        return publicUrl.toString();
    }

    /** Without an id, signing in with GitHub is off. */
    public record GitHub(
            @DefaultValue("") String clientId,
            @DefaultValue("") String clientSecret,
            @DefaultValue("https://github.com/login/oauth/authorize") URI authorizeUrl,
            @DefaultValue("https://github.com/login/oauth/access_token") URI tokenUrl,
            @DefaultValue("https://api.github.com/user") URI userUrl) {

        @Override
        public String toString() {
            return "GitHub[clientId=" + clientId + "]";
        }
    }

    /** What an account may keep. The number of bytes and records only stops abuse. */
    public record Plan(int projects, int devices, Duration history, long bytes, int records) {}
}
