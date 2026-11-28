package dev.simplecore.simplix.core.validator;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A phone number that exists as a number: written in the international form a phone field stores
 * ({@code +821012345678}, E.164) and valid for its country. A value such as {@code +8212}, which has
 * the form and names no number, is refused.
 *
 * <p>A {@code null} or blank value passes; combine with {@code @NotBlank} where the number is
 * required. The message key is {@code validation.phoneNumber}.
 */
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.ANNOTATION_TYPE, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = PhoneNumberValidator.class)
@Documented
public @interface PhoneNumber {

    /**
     * @return the message of a refused value
     */
    String message() default "{validation.phoneNumber}";

    /**
     * @return the validation groups
     */
    Class<?>[] groups() default {};

    /**
     * @return the payload for clients
     */
    Class<? extends Payload>[] payload() default {};
}
