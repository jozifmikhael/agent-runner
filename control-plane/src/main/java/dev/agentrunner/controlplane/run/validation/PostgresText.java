package dev.agentrunner.controlplane.run.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

// NUL is valid in JSON but a Postgres text column cannot hold it, so it would surface as a 500.
@Constraint(validatedBy = PostgresTextValidator.class)
@Target({ ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE,
        ElementType.PARAMETER })
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface PostgresText {

    String message() default "must not contain the NUL character";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
