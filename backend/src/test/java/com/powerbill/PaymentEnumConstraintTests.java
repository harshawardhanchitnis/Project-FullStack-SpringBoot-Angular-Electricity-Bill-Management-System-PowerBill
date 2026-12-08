package com.powerbill;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;

import com.powerbill.payment.internal.PaymentVocabulary;
import org.junit.jupiter.api.Test;

/**
 * The payment enums and the CHECK constraints on {@code payment_transactions} must list the same values: a constant the
 * database rejects fails at insert time, and a database value without a constant fails when a row is read.
 */
class PaymentEnumConstraintTests extends IntegrationTestSupport {
    private static final Pattern QUOTED = Pattern.compile("'([^']*)'");

    @Test
    void paymentStatusConstantsMatchTheStatusCheckConstraint() {
        assertThat(allowedValues("status")).containsExactlyInAnyOrderElementsOf(PaymentVocabulary.statuses());
    }

    @Test
    void paymentMethodConstantsMatchThePaymentMethodCheckConstraint() {
        assertThat(allowedValues("payment_method")).containsExactlyInAnyOrderElementsOf(PaymentVocabulary.methods());
    }

    /** The quoted values in the single-column CHECK constraint on this column, as PostgreSQL stores it. */
    private List<String> allowedValues(String column) {
        var definitions = db.sql("""
                SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
                JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]
                WHERE c.conrelid = 'payment_transactions'::regclass AND c.contype = 'c'
                  AND cardinality(c.conkey) = 1 AND a.attname = ?
                """).param(column).query(String.class).list();
        assertThat(definitions).withFailMessage("Expected one CHECK constraint on %s, found %s", column, definitions)
                .hasSize(1);
        var values = QUOTED.matcher(definitions.get(0)).results().map(match -> match.group(1)).toList();
        assertThat(values).withFailMessage("No values in %s", definitions.get(0)).isNotEmpty();
        return values;
    }
}
