package kryv.server;

import java.net.URI;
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
        boolean isLocal = "localhost".equals(publicUrl.getHost()) || "127.0.0.1".equals(publicUrl.getHost());
        boolean isHttp = "http".equals(publicUrl.getScheme());
        boolean isOrigin = publicUrl.getRawPath().isEmpty()
                && publicUrl.getRawQuery() == null
                && publicUrl.getRawFragment() == null
                && publicUrl.getRawUserInfo() == null;
        String host = String.valueOf(publicUrl.getHost());
        boolean isUsualPort = publicUrl.getPort() == (isHttp ? 80 : 443);
        // Every signature has it, so it has to be written as the clients do.
        isOrigin = isOrigin && !isUsualPort && host.chars().noneMatch(Character::isUpperCase);
        if (!isOrigin || !("https".equals(publicUrl.getScheme()) || (isLocal && isHttp))) {
            throw new IllegalArgumentException("kryv.public-url has to be an https origin without a path");
        }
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
