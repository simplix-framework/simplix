package dev.simplecore.simplix.file.infrastructure.delivery;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Signs CloudFront cookies that open exactly one stored object.
 * <p>
 * The signer writes a canned policy for {@code https://<domain>/<storedPath>} with an expiry
 * time, signs it with the RSA private key (SHA-1, as CloudFront expects by default) and returns
 * the three cookies CloudFront reads: {@code CloudFront-Expires}, {@code CloudFront-Signature}
 * and {@code CloudFront-Key-Pair-Id}. CloudFront rebuilds the policy from the URL of each
 * request, so the cookies of one object do not open another.
 * <p>
 * Registered as a bean only when {@code simplix.file.cloudfront.domain}, {@code key-pair-id} and
 * {@code private-key} are all set. The private key is read when the signer is created; a key
 * that cannot be read stops the application from starting, with a message that does not repeat
 * the key.
 */
public class CloudFrontCookieSigner {

    private static final String PROPERTY_PREFIX = "simplix.file.cloudfront.";
    private static final String PKCS8_LABEL = "PRIVATE KEY";
    private static final String PKCS1_LABEL = "RSA PRIVATE KEY";

    /** DER of AlgorithmIdentifier { rsaEncryption, NULL }. */
    private static final byte[] RSA_ALGORITHM_IDENTIFIER = {
        0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00
    };

    private final String domain;
    private final String keyPairId;
    private final PrivateKey privateKey;
    private final List<String> signedPrefixes;

    /**
     * @param domain         host name the viewer requests the files from, without scheme or path
     * @param keyPairId      ID of the CloudFront public key
     * @param privateKeyPem  RSA private key as PKCS#8 or PKCS#1 PEM
     * @param signedPrefixes stored path prefixes CloudFront serves with signed cookies; null or
     *                       empty supports no path
     * @throws IllegalStateException when the domain or the key pair ID is missing or malformed,
     *                               or the private key cannot be read
     */
    public CloudFrontCookieSigner(String domain, String keyPairId, String privateKeyPem,
                                  List<String> signedPrefixes) {
        if (domain == null || !domain.matches("[A-Za-z0-9.-]+")) {
            throw new IllegalStateException(PROPERTY_PREFIX + "domain must be a host name without"
                + " scheme or path, such as media.example.com");
        }
        if (keyPairId == null || keyPairId.isBlank()) {
            throw new IllegalStateException(PROPERTY_PREFIX + "key-pair-id is missing");
        }
        this.domain = domain;
        this.keyPairId = keyPairId.trim();
        this.privateKey = readPrivateKey(privateKeyPem);

        List<String> prefixes = new ArrayList<>();
        if (signedPrefixes != null) {
            for (String prefix : signedPrefixes) {
                String trimmed = prefix == null ? "" : prefix.trim().replaceAll("^/+|/+$", "");
                if (trimmed.isEmpty()) {
                    throw new IllegalStateException(PROPERTY_PREFIX + "signed-prefixes contains an empty prefix");
                }
                prefixes.add(trimmed + "/");
            }
        }
        this.signedPrefixes = List.copyOf(prefixes);
    }

    /**
     * Tells whether CloudFront serves the object with signed cookies.
     *
     * @param storedPath stored path of the object; may be null
     * @return true when the path lies under one of the signed prefixes and has no empty,
     *         {@code .} or {@code ..} segment
     */
    public boolean supports(String storedPath) {
        if (storedPath == null || hasUnsafeSegment(storedPath)) {
            return false;
        }
        for (String prefix : signedPrefixes) {
            if (storedPath.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Signs the cookies for one object.
     * <p>
     * The path is written into the URL as it is, so it may hold only characters a URL path
     * carries unchanged: letters, digits and {@code - . _ ~ ! $ & ' ( ) * + , ; = : @ /}. No
     * segment may be empty, {@code .} or {@code ..}: a browser or CloudFront rewrites such a path
     * into the path of another object. Paths the storage services generate meet this.
     *
     * @param storedPath stored path of the object, without a leading slash
     * @param expiresAt  instant the cookies stop working; CloudFront compares whole seconds
     * @return the URL path of the object, the cookies and the expiry in whole seconds
     * @throws IllegalArgumentException when the path is empty, starts with a slash, holds a
     *                                  character a URL path does not carry unchanged, or has an
     *                                  empty, {@code .} or {@code ..} segment
     */
    public SignedCookies sign(String storedPath, Instant expiresAt) {
        if (storedPath == null
            || !storedPath.matches("[A-Za-z0-9\\-._~!$&'()*+,;=:@][A-Za-z0-9\\-._~!$&'()*+,;=:@/]*")
            || hasUnsafeSegment(storedPath)) {
            throw new IllegalArgumentException("Not a stored path that can be signed: it is empty, starts"
                + " with a slash, holds a character a URL path does not carry unchanged, or has an"
                + " empty, . or .. segment");
        }
        long expires = expiresAt.getEpochSecond();
        String signature = sign(cannedPolicy(storedPath, expires));

        Map<String, String> cookies = new LinkedHashMap<>();
        cookies.put("CloudFront-Expires", Long.toString(expires));
        cookies.put("CloudFront-Signature", signature);
        cookies.put("CloudFront-Key-Pair-Id", keyPairId);
        return new SignedCookies("/" + storedPath, cookies, Instant.ofEpochSecond(expires));
    }

    /**
     * Tells whether a segment of the path is empty, {@code .} or {@code ..}.
     */
    private static boolean hasUnsafeSegment(String storedPath) {
        for (String segment : storedPath.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The canned policy CloudFront rebuilds from a request: one resource, one expiry, no
     * whitespace.
     */
    String cannedPolicy(String storedPath, long expiresEpochSecond) {
        return "{\"Statement\":[{\"Resource\":\"https://" + domain + "/" + storedPath
            + "\",\"Condition\":{\"DateLessThan\":{\"AWS:EpochTime\":" + expiresEpochSecond + "}}}]}";
    }

    private String sign(String policy) {
        try {
            Signature signer = Signature.getInstance("SHA1withRSA");
            signer.initSign(privateKey);
            signer.update(policy.getBytes(StandardCharsets.UTF_8));
            // CloudFront's variant of base64: the three characters a URL or cookie cannot carry are replaced.
            return Base64.getEncoder().encodeToString(signer.sign())
                .replace('+', '-')
                .replace('=', '_')
                .replace('/', '~');
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to sign the CloudFront policy", e);
        }
    }

    /**
     * Reads the PEM. No exception raised here carries the cause or any part of the value, so the
     * key cannot reach a log through a startup failure.
     */
    private static PrivateKey readPrivateKey(String pem) {
        String text = pem == null ? "" : pem.strip();
        byte[] pkcs8;
        if (isPem(text, PKCS8_LABEL)) {
            pkcs8 = decodeBody(text, PKCS8_LABEL);
        } else if (isPem(text, PKCS1_LABEL)) {
            pkcs8 = wrapPkcs1(decodeBody(text, PKCS1_LABEL));
        } else {
            throw unreadableKey("it has to be a PEM that starts with -----BEGIN " + PKCS8_LABEL
                + "----- or -----BEGIN " + PKCS1_LABEL + "-----");
        }
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (GeneralSecurityException e) {
            throw unreadableKey("its content is not an RSA private key");
        }
    }

    private static boolean isPem(String text, String label) {
        return text.startsWith("-----BEGIN " + label + "-----") && text.endsWith("-----END " + label + "-----");
    }

    private static byte[] decodeBody(String text, String label) {
        String body = text.substring(("-----BEGIN " + label + "-----").length(),
            text.length() - ("-----END " + label + "-----").length());
        try {
            return Base64.getDecoder().decode(body.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            throw unreadableKey("the text between the BEGIN and END lines is not base64");
        }
    }

    /**
     * Wraps a PKCS#1 RSAPrivateKey into the PKCS#8 PrivateKeyInfo the JDK reads:
     * SEQUENCE { INTEGER 0, AlgorithmIdentifier rsaEncryption, OCTET STRING pkcs1 }.
     */
    private static byte[] wrapPkcs1(byte[] pkcs1) {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        content.writeBytes(new byte[]{0x02, 0x01, 0x00});
        content.writeBytes(RSA_ALGORITHM_IDENTIFIER);
        content.write(0x04);
        content.writeBytes(derLength(pkcs1.length));
        content.writeBytes(pkcs1);

        ByteArrayOutputStream info = new ByteArrayOutputStream();
        info.write(0x30);
        info.writeBytes(derLength(content.size()));
        info.writeBytes(content.toByteArray());
        return info.toByteArray();
    }

    private static byte[] derLength(int length) {
        if (length < 0x80) {
            return new byte[]{(byte) length};
        }
        if (length <= 0xff) {
            return new byte[]{(byte) 0x81, (byte) length};
        }
        if (length <= 0xffff) {
            return new byte[]{(byte) 0x82, (byte) (length >> 8), (byte) length};
        }
        return new byte[]{(byte) 0x83, (byte) (length >> 16), (byte) (length >> 8), (byte) length};
    }

    private static IllegalStateException unreadableKey(String reason) {
        return new IllegalStateException(PROPERTY_PREFIX + "private-key cannot be read: " + reason);
    }
}
