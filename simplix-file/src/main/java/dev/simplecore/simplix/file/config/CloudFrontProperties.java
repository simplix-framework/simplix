package dev.simplecore.simplix.file.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings for CloudFront signed cookies.
 * <p>
 * The cookie signer is registered only when {@code domain}, {@code key-pair-id} and
 * {@code private-key} are all set. Configuration in application.yml:
 * <pre>{@code
 * simplix:
 *   file:
 *     cloudfront:
 *       domain: media.example.com
 *       key-pair-id: K2JCJMDEHXQW5F
 *       private-key: ${CLOUDFRONT_PRIVATE_KEY}
 *       signed-prefixes:
 *         - videos
 * }</pre>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "simplix.file.cloudfront")
public class CloudFrontProperties {

    /**
     * Host name the viewer requests the files from, without scheme or path: the alternate
     * domain name of the distribution, or its {@code *.cloudfront.net} name.
     */
    private String domain;

    /**
     * ID of the CloudFront public key whose private key signs the cookies.
     */
    private String keyPairId;

    /**
     * RSA private key as PEM, in PKCS#8 ({@code BEGIN PRIVATE KEY}) or PKCS#1
     * ({@code BEGIN RSA PRIVATE KEY}). Read once at startup and never logged.
     */
    private String privateKey;

    /**
     * Stored path prefixes that CloudFront serves only with signed cookies, for example
     * {@code videos}. A path outside every prefix is not supported by the signer.
     */
    private List<String> signedPrefixes = new ArrayList<>();
}
