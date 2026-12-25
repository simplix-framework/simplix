package dev.simplecore.simplix.auth.exception;

import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("UnavailableCause")
class UnavailableCauseTest {

    private final KeyUnavailableException unavailable =
            new KeyUnavailableException("encryption", "the key store cannot be read");

    @Test
    @DisplayName("should find the error itself and one that was wrapped")
    void shouldFindTheErrorItselfAndAWrappedOne() {
        Throwable wrapped = new RuntimeException("Could not read the account",
                new IllegalStateException("Error attempting to apply AttributeConverter", unavailable));

        assertThat(UnavailableCause.of(unavailable)).containsSame(unavailable);
        assertThat(UnavailableCause.of(wrapped)).containsSame(unavailable);
    }

    @Test
    @DisplayName("should find any unavailable service, the first one of the chain")
    void shouldFindTheFirstUnavailableService() {
        SimpliXGeneralException first = new SimpliXGeneralException(
                ErrorCode.EXT_SERVICE_UNAVAILABLE, "Directory unavailable", unavailable, null);

        assertThat(UnavailableCause.of(new RuntimeException(first))).containsSame(first);
    }

    @Test
    @DisplayName("should pass over errors with another code or none")
    void shouldPassOverOtherErrors() {
        SimpliXGeneralException withoutCode =
                new SimpliXGeneralException(ErrorCode.GEN_CONFLICT, "No code", unavailable, null) {
                    @Override
                    public ErrorCode getErrorCode() {
                        return null;
                    }
                };

        assertThat(UnavailableCause.of(withoutCode)).containsSame(unavailable);
        assertThat(UnavailableCause.of(new TokenValidationException("Token is expired", null))).isEmpty();
        assertThat(UnavailableCause.of(new IllegalStateException("Connection refused"))).isEmpty();
        assertThat(UnavailableCause.of(null)).isEmpty();
    }

    @Test
    @DisplayName("should end on a chain that leads back to itself")
    void shouldEndOnAChainThatLeadsBackToItself() {
        Exception first = new Exception("first");
        Exception second = new Exception("second", first);
        first.initCause(second);

        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThat(UnavailableCause.of(first)).isEmpty());
    }
}
