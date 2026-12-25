package dev.simplecore.simplix.auth.exception;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;

/**
 * Finds out whether an error says that a service is unavailable at the moment, such as the key of an
 * encrypted column. The token or the credentials of the request are not at fault then, and the same
 * request succeeds later, so it is answered with 503 and not with 401. Persistence and security
 * frameworks wrap the original exception, so it is looked for in the cause chain.
 */
public final class UnavailableCause {

    private UnavailableCause() {
    }

    /**
     * Returns the first exception with {@link ErrorCode#EXT_SERVICE_UNAVAILABLE}, starting at the error itself.
     *
     * @param error Error to look through
     * @return the exception to pass on instead of the error, empty when no service is unavailable
     */
    public static Optional<SimpliXGeneralException> of(Throwable error) {
        // A chain of causes may lead back to one of its own
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof SimpliXGeneralException exception
                    && exception.getErrorCode() == ErrorCode.EXT_SERVICE_UNAVAILABLE) {
                return Optional.of(exception);
            }
        }
        return Optional.empty();
    }
}
