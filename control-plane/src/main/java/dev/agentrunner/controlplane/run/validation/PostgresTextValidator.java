package dev.agentrunner.controlplane.run.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class PostgresTextValidator implements ConstraintValidator<PostgresText, String> {

    private static final char NUL = '\u0000';

    @Override
    public boolean isValid(final String value, final ConstraintValidatorContext context) {
        return value == null || value.indexOf(NUL) < 0;
    }
}
