package dev.simplecore.simplix.file.infrastructure.delivery;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The cookies that let a viewer request one stored object through CloudFront.
 * <p>
 * Only names and values are given. The code that writes the response sets the attributes
 * ({@code Path}, {@code Secure}, {@code HttpOnly}, {@code SameSite}, {@code Domain}).
 *
 * @param url       path of the object on the distribution, {@code /<storedPath>}; the cookies
 *                  are valid for this URL only
 * @param cookies   cookie name to value, in the order to send them
 * @param expiresAt instant after which CloudFront refuses the cookies, in whole seconds
 */
public record SignedCookies(
    String url,
    Map<String, String> cookies,
    Instant expiresAt
) {

    public SignedCookies {
        cookies = cookies == null
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(cookies));
    }
}
