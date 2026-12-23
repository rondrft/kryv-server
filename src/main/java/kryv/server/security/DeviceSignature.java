package kryv.server.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.HexFormat;

/** Ed25519 signatures of the devices. */
public final class DeviceSignature {
    // What comes before a raw Ed25519 key in the encoding that the Java API reads (RFC 8410).
    private static final byte[] KEY_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");
    private static final int KEY_SIZE = 32;

    private DeviceSignature() {}

    public static boolean isValid(byte[] publicKey, String message, byte[] signature) {
        if (publicKey.length != KEY_SIZE) {
            return false;
        }
        byte[] encoded = new byte[KEY_PREFIX.length + KEY_SIZE];
        System.arraycopy(KEY_PREFIX, 0, encoded, 0, KEY_PREFIX.length);
        System.arraycopy(publicKey, 0, encoded, KEY_PREFIX.length, KEY_SIZE);
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded)));
            verifier.update(message.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * What a device signs to be registered. The origin keeps a server from using the signature of its
     * own users somewhere else.
     */
    public static String registration(String origin, String code, String publicKey) {
        return String.join("\n", "kryv/v1/device", origin, code, publicKey);
    }

    /** What a device signs for each request. */
    public static String request(
            String origin, String method, String target, byte[] body, String time, String nonce, String token) {
        HexFormat hex = HexFormat.of();
        return String.join(
                "\n",
                "kryv/v1/request",
                origin,
                method,
                target,
                hex.formatHex(Secrets.sha256(body)),
                time,
                nonce,
                hex.formatHex(Secrets.sha256(token)));
    }
}
