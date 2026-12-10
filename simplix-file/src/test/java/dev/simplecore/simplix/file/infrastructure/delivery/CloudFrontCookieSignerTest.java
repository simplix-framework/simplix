package dev.simplecore.simplix.file.infrastructure.delivery;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudFrontCookieSigner")
public class CloudFrontCookieSignerTest {

    private static final String DOMAIN = "media.example.com";
    private static final String KEY_PAIR_ID = "K2JCJMDEHXQW5F";
    private static final Instant EXPIRES_AT = Instant.parse("2026-12-10T03:04:05.678Z");
    private static final long EXPIRES_EPOCH = 1796871845L;

    /** Length of the PKCS#8 wrapper in front of the PKCS#1 body of an RSA 2048 key. */
    private static final int PKCS8_RSA_PREFIX_LENGTH = 26;

    private static KeyPair keyPair;
    private static String pkcs8Pem;
    private static String pkcs1Pem;

    @BeforeAll
    static void generateKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        byte[] pkcs8 = keyPair.getPrivate().getEncoded();
        pkcs8Pem = pem("PRIVATE KEY", pkcs8);
        pkcs1Pem = pem("RSA PRIVATE KEY", Arrays.copyOfRange(pkcs8, PKCS8_RSA_PREFIX_LENGTH, pkcs8.length));
    }

    /** A PKCS#8 PEM of a key generated for the tests, for the tests of other packages. */
    public static String generatedPkcs8Pem() throws Exception {
        if (pkcs8Pem == null) {
            generateKeyPair();
        }
        return pkcs8Pem;
    }

    private static String pem(String label, byte[] der) {
        return "-----BEGIN " + label + "-----\n"
            + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der)
            + "\n-----END " + label + "-----\n";
    }

    private static CloudFrontCookieSigner signer(String privateKeyPem) {
        return new CloudFrontCookieSigner(DOMAIN, KEY_PAIR_ID, privateKeyPem, List.of("videos"));
    }

    private static String policy(String path, long epochSeconds) {
        return "{\"Statement\":[{\"Resource\":\"https://" + DOMAIN + "/" + path
            + "\",\"Condition\":{\"DateLessThan\":{\"AWS:EpochTime\":" + epochSeconds + "}}}]}";
    }

    private static boolean verifies(PublicKey publicKey, String policy, String cookieValue) throws Exception {
        String base64 = cookieValue.replace('-', '+').replace('_', '=').replace('~', '/');
        Signature verifier = Signature.getInstance("SHA1withRSA");
        verifier.initVerify(publicKey);
        verifier.update(policy.getBytes(StandardCharsets.UTF_8));
        return verifier.verify(Base64.getDecoder().decode(base64));
    }

    @Nested
    @DisplayName("sign()")
    class Sign {

        @Test
        @DisplayName("Should sign the canned policy of one URL so the public key verifies it")
        void shouldSignCannedPolicy() throws Exception {
            SignedCookies signed = signer(pkcs8Pem).sign("videos/2026/a.mp4", EXPIRES_AT);

            String signature = signed.cookies().get("CloudFront-Signature");
            assertThat(verifies(keyPair.getPublic(), policy("videos/2026/a.mp4", EXPIRES_EPOCH), signature)).isTrue();
        }

        @Test
        @DisplayName("Should write the policy without whitespace in the documented shape")
        void shouldWritePolicyWithoutWhitespace() {
            String policy = signer(pkcs8Pem).cannedPolicy("videos/2026/a.mp4", EXPIRES_EPOCH);

            assertThat(policy).isEqualTo("{\"Statement\":[{\"Resource\":\"https://media.example.com/videos/2026/a.mp4\","
                + "\"Condition\":{\"DateLessThan\":{\"AWS:EpochTime\":1796871845}}}]}");
        }

        @Test
        @DisplayName("Should return the three canned policy cookies in order")
        void shouldReturnThreeCookies() {
            SignedCookies signed = signer(pkcs8Pem).sign("videos/2026/a.mp4", EXPIRES_AT);

            assertThat(signed.cookies().keySet())
                .containsExactly("CloudFront-Expires", "CloudFront-Signature", "CloudFront-Key-Pair-Id");
            assertThat(signed.cookies().get("CloudFront-Expires")).isEqualTo("1796871845");
            assertThat(signed.cookies().get("CloudFront-Key-Pair-Id")).isEqualTo(KEY_PAIR_ID);
            assertThat(signed.cookies().get("CloudFront-Signature")).matches("[A-Za-z0-9\\-_~]+");
        }

        @Test
        @DisplayName("Should return the URL path and the second the cookies expire at")
        void shouldReturnUrlAndExpiry() {
            SignedCookies signed = signer(pkcs8Pem).sign("videos/2026/a.mp4", EXPIRES_AT);

            assertThat(signed.url()).isEqualTo("/videos/2026/a.mp4");
            assertThat(signed.expiresAt()).isEqualTo(Instant.ofEpochSecond(EXPIRES_EPOCH));
        }

        @Test
        @DisplayName("Should sign cookies that do not verify for another object")
        void shouldNotVerifyForAnotherObject() throws Exception {
            SignedCookies signed = signer(pkcs8Pem).sign("videos/2026/a.mp4", EXPIRES_AT);

            String signature = signed.cookies().get("CloudFront-Signature");
            assertThat(verifies(keyPair.getPublic(), policy("videos/2026/b.mp4", EXPIRES_EPOCH), signature)).isFalse();
            assertThat(verifies(keyPair.getPublic(), policy("videos/2026/a.mp4", EXPIRES_EPOCH + 1), signature)).isFalse();
        }

        @Test
        @DisplayName("Should return cookies that cannot be changed")
        void shouldReturnUnmodifiableCookies() {
            SignedCookies signed = signer(pkcs8Pem).sign("videos/2026/a.mp4", EXPIRES_AT);

            assertThatThrownBy(() -> signed.cookies().put("x", "y"))
                .isInstanceOf(UnsupportedOperationException.class);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {
            "/videos/a.mp4", "videos/a b.mp4", "videos/a\".mp4", "videos/a\\b.mp4", "videos/a.mp4?x=1",
            "videos/a.mp4#t", "videos/영상.mp4", "videos/a%20b.mp4", "videos/a\nb.mp4",
            "videos/../static/a", "videos/..", "../videos/a.mp4", "..", "videos/./a.mp4", "./videos/a.mp4", ".",
            "videos/a/.", "videos//a.mp4", "videos/a.mp4/", "videos/"
        })
        @DisplayName("Should refuse a path that is not a plain URL path")
        void shouldRefuseUnsafePath(String storedPath) {
            assertThatThrownBy(() -> signer(pkcs8Pem).sign(storedPath, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("supports()")
    class Supports {

        @Test
        @DisplayName("Should support a path under a signed prefix only")
        void shouldSupportPathUnderSignedPrefix() {
            CloudFrontCookieSigner signer = signer(pkcs8Pem);

            assertThat(signer.supports("videos/a.mp4")).isTrue();
            assertThat(signer.supports("videos/2026/12/a.mp4")).isTrue();
            assertThat(signer.supports("files/a.mp4")).isFalse();
            assertThat(signer.supports("videosx/a.mp4")).isFalse();
            assertThat(signer.supports("videos")).isFalse();
            assertThat(signer.supports(null)).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "videos/../static/a", "videos/..", "videos/../videos/a.mp4", "videos/2026/../../static/a",
            "videos/./a.mp4", "videos/a/.", "videos//a.mp4", "videos/a.mp4/", "videos/"
        })
        @DisplayName("Should not support a path with an empty, . or .. segment, even under a signed prefix")
        void shouldNotSupportUnsafeSegment(String storedPath) {
            assertThat(signer(pkcs8Pem).supports(storedPath)).isFalse();
        }

        @Test
        @DisplayName("Should support a segment that only starts with dots")
        void shouldSupportSegmentStartingWithDots() {
            CloudFrontCookieSigner signer = signer(pkcs8Pem);

            assertThat(signer.supports("videos/..a.mp4")).isTrue();
            assertThat(signer.supports("videos/.hidden/a.mp4")).isTrue();
            assertThat(signer.sign("videos/..a.mp4", EXPIRES_AT).url()).isEqualTo("/videos/..a.mp4");
        }

        @Test
        @DisplayName("Should ignore the slashes around a configured prefix")
        void shouldIgnoreSlashesAroundPrefix() {
            CloudFrontCookieSigner signer =
                new CloudFrontCookieSigner(DOMAIN, KEY_PAIR_ID, pkcs8Pem, List.of("/videos/", "media/private"));

            assertThat(signer.supports("videos/a.mp4")).isTrue();
            assertThat(signer.supports("media/private/a.mp4")).isTrue();
            assertThat(signer.supports("media/public/a.mp4")).isFalse();
        }

        @Test
        @DisplayName("Should support nothing without a signed prefix")
        void shouldSupportNothingWithoutPrefix() {
            assertThat(new CloudFrontCookieSigner(DOMAIN, KEY_PAIR_ID, pkcs8Pem, List.of()).supports("videos/a.mp4"))
                .isFalse();
            assertThat(new CloudFrontCookieSigner(DOMAIN, KEY_PAIR_ID, pkcs8Pem, null).supports("videos/a.mp4"))
                .isFalse();
        }
    }

    @Nested
    @DisplayName("private key")
    class PrivateKeyFormat {

        @Test
        @DisplayName("Should read a PKCS#1 PEM and sign the same way as with the PKCS#8 PEM")
        void shouldReadPkcs1() throws Exception {
            SignedCookies signed = signer(pkcs1Pem).sign("videos/a.mp4", EXPIRES_AT);

            assertThat(verifies(keyPair.getPublic(), policy("videos/a.mp4", EXPIRES_EPOCH),
                signed.cookies().get("CloudFront-Signature"))).isTrue();
        }

        @Test
        @DisplayName("Should read a PEM with Windows line ends and surrounding whitespace")
        void shouldReadPemWithOtherWhitespace() throws Exception {
            String pem = "  \r\n" + pkcs8Pem.replace("\n", "\r\n") + "  ";

            SignedCookies signed = signer(pem).sign("videos/a.mp4", EXPIRES_AT);

            assertThat(verifies(keyPair.getPublic(), policy("videos/a.mp4", EXPIRES_EPOCH),
                signed.cookies().get("CloudFront-Signature"))).isTrue();
        }

        @Test
        @DisplayName("Should refuse a PEM that is not a private key without repeating its content")
        void shouldRefuseBrokenPem() {
            String body = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo0NTY3ODkw";
            String broken = "-----BEGIN PRIVATE KEY-----\n" + body + "\n-----END PRIVATE KEY-----";

            assertThatThrownBy(() -> signer(broken))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simplix.file.cloudfront.private-key")
                .satisfies(ex -> assertThat(stackTraceOf(ex)).doesNotContain(body));
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "not a pem at all",
            "-----BEGIN PRIVATE KEY-----\n!!!broken body!!!\n-----END PRIVATE KEY-----",
            "-----BEGIN ENCRYPTED PRIVATE KEY-----\nQUJD\n-----END ENCRYPTED PRIVATE KEY-----",
            "-----BEGIN PUBLIC KEY-----\nQUJD\n-----END PUBLIC KEY-----",
            "-----BEGIN PRIVATE KEY-----\nQUJD\n-----END RSA PRIVATE KEY-----"
        })
        @DisplayName("Should refuse a value that is not a PKCS#8 or PKCS#1 private key PEM")
        void shouldRefuseOtherValues(String value) {
            assertThatThrownBy(() -> signer(value))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simplix.file.cloudfront.private-key")
                .satisfies(ex -> assertThat(stackTraceOf(ex)).doesNotContain("QUJD").doesNotContain("broken body"));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"https://media.example.com", "media.example.com/", "media example.com"})
        @DisplayName("Should refuse a domain that is not a bare host name")
        void shouldRefuseDomain(String domain) {
            assertThatThrownBy(() -> new CloudFrontCookieSigner(domain, KEY_PAIR_ID, pkcs8Pem, List.of("videos")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simplix.file.cloudfront.domain");
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"  "})
        @DisplayName("Should refuse a missing key pair id")
        void shouldRefuseKeyPairId(String keyPairId) {
            assertThatThrownBy(() -> new CloudFrontCookieSigner(DOMAIN, keyPairId, pkcs8Pem, List.of("videos")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simplix.file.cloudfront.key-pair-id");
        }

        private static String stackTraceOf(Throwable ex) {
            java.io.StringWriter out = new java.io.StringWriter();
            ex.printStackTrace(new java.io.PrintWriter(out));
            return out.toString();
        }
    }
}
