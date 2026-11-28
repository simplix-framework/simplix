package dev.simplecore.simplix.core.validator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PhoneNumberValidator")
class PhoneNumberValidatorTest {

    private final PhoneNumberValidator validator = new PhoneNumberValidator();

    @ParameterizedTest
    @ValueSource(strings = {"+821012345678", "+819012345678", "+14155552671", "+442079460958"})
    @DisplayName("accepts a valid number written as E.164")
    void acceptsAValidNumber(String value) {
        assertThat(validator.isValid(value, null)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"+8212", "+15550105", "+82", "+", "12"})
    @DisplayName("refuses a value that has the form and names no number")
    void refusesWhatNamesNoNumber(String value) {
        assertThat(validator.isValid(value, null)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"010-1234-5678", "01012345678", "+82 10 1234 5678", "+82-10-1234-5678", "0082101234 5678"})
    @DisplayName("refuses a number that is not written in the stored form")
    void refusesAnotherWriting(String value) {
        assertThat(validator.isValid(value, null)).isFalse();
    }

    @Test
    @DisplayName("leaves an absent value to the constraint that requires one")
    void leavesAnAbsentValueAlone() {
        assertThat(validator.isValid(null, null)).isTrue();
        assertThat(validator.isValid("", null)).isTrue();
        assertThat(validator.isValid("  ", null)).isTrue();
    }
}
