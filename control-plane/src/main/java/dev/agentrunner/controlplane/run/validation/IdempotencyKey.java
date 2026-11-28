package dev.agentrunner.controlplane.run.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.constraints.Pattern;

@Pattern(regexp = "^[A-Za-z0-9_-]{1,128}$",
        message = "must be 1-128 characters of letters, digits, underscore, or hyphen")
@Constraint(validatedBy = {})
@Target({ ElementType.PARAMETER, ElementType.FIELD })
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface IdempotencyKey {

    String message() default "invalid idempotency key";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
