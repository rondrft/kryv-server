package kryv.server;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import kryv.server.security.Secrets;

/**
 * A passkey in software, with its browser. It is written here, and not taken from the library that the
 * server uses, so that both do not share a mistake and the tests can lie about anything.
 */
final class SoftwareAuthenticator {
    final byte[] id = Secrets.random(32);
    final KeyPair keys;
    String origin;
    String site = "localhost";
    boolean isVerified = true;
    byte[] user;
    int count;

    SoftwareAuthenticator(String origin) {
        this.origin = origin;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            keys = generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] clientData(String type, String challenge) {
        return ("{\"type\":\"" + type + "\",\"challenge\":\"" + challenge + "\",\"origin\":\"" + origin
                        + "\",\"crossOrigin\":false}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private byte[] authenticatorData(boolean isNew) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(Secrets.sha256(site));
        out.write(0x01 | (isVerified ? 0x04 : 0) | (isNew ? 0x40 : 0));
        out.writeBytes(ByteBuffer.allocate(4).putInt(count).array());
        if (isNew) {
            out.writeBytes(new byte[16]);
            out.writeBytes(ByteBuffer.allocate(2).putShort((short) id.length).array());
            out.writeBytes(id);
            ECPublicKey key = (ECPublicKey) keys.getPublic();
            // COSE: {1: 2, 3: -7, -1: 1, -2: x, -3: y}
            out.writeBytes(new byte[] {(byte) 0xA5, 1, 2, 3, 0x26, 0x20, 1, 0x21, 0x58, 32});
            out.writeBytes(coordinate(key.getW().getAffineX()));
            out.writeBytes(new byte[] {0x22, 0x58, 32});
            out.writeBytes(coordinate(key.getW().getAffineY()));
        }
        return out.toByteArray();
    }

    private static byte[] coordinate(BigInteger number) {
        byte[] bytes = number.toByteArray();
        byte[] fixed = new byte[32];
        int size = Math.min(bytes.length, 32);
        System.arraycopy(bytes, bytes.length - size, fixed, 32 - size, size);
        return fixed;
    }

    private static byte[] text(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[bytes.length + 1];
        out[0] = (byte) (0x60 | bytes.length);
        System.arraycopy(bytes, 0, out, 1, bytes.length);
        return out;
    }

    String create(String challenge) {
        byte[] data = authenticatorData(true);
        ByteArrayOutputStream attestation = new ByteArrayOutputStream();
        attestation.write(0xA3);
        attestation.writeBytes(text("fmt"));
        attestation.writeBytes(text("none"));
        attestation.writeBytes(text("attStmt"));
        attestation.write(0xA0);
        attestation.writeBytes(text("authData"));
        attestation.writeBytes(new byte[] {0x58, (byte) data.length});
        attestation.writeBytes(data);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("clientDataJSON", Secrets.encode(clientData("webauthn.create", challenge)));
        response.put("attestationObject", Secrets.encode(attestation.toByteArray()));
        response.put("transports", new String[] {"internal"});
        return credential(response);
    }

    String get(String challenge) {
        count++;
        byte[] client = clientData("webauthn.get", challenge);
        byte[] data = authenticatorData(false);
        byte[] signed = Arrays.copyOf(data, data.length + 32);
        System.arraycopy(Secrets.sha256(client), 0, signed, data.length, 32);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("clientDataJSON", Secrets.encode(client));
        response.put("authenticatorData", Secrets.encode(data));
        response.put("userHandle", Secrets.encode(user));
        try {
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(keys.getPrivate());
            signer.update(signed);
            response.put("signature", Secrets.encode(signer.sign()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        return credential(response);
    }

    private String credential(Map<String, Object> response) {
        Map<String, Object> credential = new LinkedHashMap<>();
        credential.put("id", Secrets.encode(id));
        credential.put("rawId", Secrets.encode(id));
        credential.put("type", "public-key");
        credential.put("authenticatorAttachment", "platform");
        credential.put("clientExtensionResults", Map.of());
        credential.put("response", response);
        return TestDevice.JSON.writeValueAsString(credential);
    }
}
