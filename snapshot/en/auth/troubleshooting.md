# Troubleshooting

Failures of a login or a token, by what you see.

## The application does not start

| Message | Cause | Fix |
|---|---|---|
| `Security key is not configured. Please set simplix.auth.jwt.secret-key` | no encryption key; the property the message names does not exist | set `simplix.auth.jwe.encryption-key-location`, or switch key rolling on |
| `Failed to load security key from ...` | the key file is not at that location | check the path and that the file is on the classpath |
| `NoClassDefFoundError: org/springframework/security/oauth2/client/...` | an `OAuth2AuthenticationService` bean without the OAuth2 client library | add `spring-boot-starter-oauth2-client` |
| `No qualifying bean of type 'ClientRegistrationRepository'` | social login is active and no provider is registered | configure at least one `spring.security.oauth2.client.registration` |

## A call is refused

| Symptom | Cause | Fix |
|---|---|---|
| every path answers 401 with an empty body | no `SimpliXUserDetailsService` bean, so the module is not active | register the bean |
| issue answers 401 with `AUTH_INVALID_CREDENTIALS` | wrong credentials, or a hash the `PasswordEncoder` bean did not make | store hashes made by the registered encoder |
| an API call with a valid token is redirected to `/login` | the path is outside `/api/` | serve the controller under `/api` |
| 401 with `AUTH_TOKEN_INVALID` and "Token authentication failed" | the token is malformed, or was encrypted with a key this instance does not have | check that every instance uses the same key; in key rolling mode call `DatabaseJweKeyProvider.refresh()` on every instance more often than `retention.buffer-seconds`. Tokens of a static key are refused after the change to key rolling |
| 401 with `AUTH_TOKEN_INVALID` and "You have been logged out" | the token was revoked, or a refresh token was used a second time | sign in again; keep only the newest refresh token |
| 503 with `EXT_SERVICE_UNAVAILABLE` | a key of simplix-encryption is unavailable; the log names it after `Token authentication is unavailable` or `Token request is unavailable` | bring the key store back. The client keeps its tokens and repeats the request |
| `rotateKey()` throws `Failed to rotate JWE key` because `expires_at` must not be null | the table refuses the new row, since the active key has no expiry | allow `null` in `expires_at` |
| `rotateKey()` fails because a value is too long | the column `initialization_marker` is shorter than `AFTER-` and a version | make the column longer, such as 80 characters |
| no token can be issued after an encryption key was deleted or lost: `JWE encrypter not initialized. Check key configuration.`, and `None of the ... stored JWE keys can be loaded` in the log | the login keys were encrypted with that key | restore the key; when it is lost for good, call `JweKeyRotationService.rotateKey()` once, and all users sign in again. Register a `KeyUsage` for the table, see [Rotating keys](en/auth/rotating-keys.md) |
| 403 with `AUTHZ_INSUFFICIENT_PERMISSIONS` for every user | no `PermissionEvaluator` bean | register one |
| a token stops working when the user changes network | `enable-ip-validation` is on | switch it off for mobile clients |

## A browser client fails

| Symptom | Cause | Fix |
|---|---|---|
| a missing `Access-Control-Allow-Origin` | the origin is not allowed | add it to `simplix.auth.cors.allowed-origins` |
| a logout does not stop the token | the blacklist is off | set `simplix.auth.token.enable-blacklist: true` |
| a revoked token still works on another instance | the blacklist is kept locally | use `blacklist-store: REDIS` or `NATS` |
| a social login returns to `/login?error=social` | the provider in the link has no registration, or the provider refused the login | check the registration id and the redirect URI entered at the provider |

## Related documents

- [Getting started](en/auth/getting-started.md)
- [Monitoring authentication](en/auth/monitoring-authentication.md)
