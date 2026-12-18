package dev.agentrunner.controlplane.run.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.constraints.Pattern;

// The pattern bounds the length to 32, and has no comma, which RunRepository relies on to read
// tags back through array_to_string.
@Pattern(regexp = TaskTag.PATTERN,
        message = "must be 1 to 32 lowercase letters, digits or hyphens, "
                + "starting with a letter or digit")
@Constraint(validatedBy = {})
@Target({ ElementType.PARAMETER, ElementType.FIELD, ElementType.TYPE_USE })
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface TaskTag {

    String PATTERN = "^[a-z0-9][a-z0-9-]{0,31}$";

    String message() default "invalid tag";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
