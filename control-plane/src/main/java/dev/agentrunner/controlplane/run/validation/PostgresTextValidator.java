package dev.agentrunner.controlplane.run.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class PostgresTextValidator implements ConstraintValidator<PostgresText, String> {

    private static final int NUL = '\u0000';

    @Override
    public boolean isValid(final String value, final ConstraintValidatorContext context) {
        return value == null || value.codePoints().allMatch(PostgresTextValidator::isStorable);
    }

    // codePoints() joins a surrogate pair, so a surrogate it still yields has no partner.
    private static boolean isStorable(final int codePoint) {
        return codePoint != NUL && Character.getType(codePoint) != Character.SURROGATE;
    }
}
