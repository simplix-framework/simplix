package dev.simplecore.simplix.core.validator;

import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.Phonenumber;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * Validator of {@link PhoneNumber}: the value is a valid number of its country, written as E.164.
 */
public class PhoneNumberValidator implements ConstraintValidator<PhoneNumber, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null || value.isBlank()) {
            return true;
        }
        PhoneNumberUtil util = PhoneNumberUtil.getInstance();
        try {
            // No default region: the value carries its country calling code or it is no number here.
            Phonenumber.PhoneNumber parsed = util.parse(value, null);
            // The stored form is the one form: a number written with separators or an extension is
            // a different string for the same number, and a lookup by number would miss it.
            return util.isValidNumber(parsed)
                    && util.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164).equals(value);
        } catch (NumberParseException e) {
            return false;
        }
    }
}
