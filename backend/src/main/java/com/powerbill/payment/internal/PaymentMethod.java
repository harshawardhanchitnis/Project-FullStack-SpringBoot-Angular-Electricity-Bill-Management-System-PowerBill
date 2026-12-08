package com.powerbill.payment.internal;

/**
 * How a payment is made. Each constant's name is the value stored in {@code payment_transactions.payment_method} and
 * sent in JSON, so the names must match the column's CHECK constraint.
 */
enum PaymentMethod {
    UPI,
    CREDIT_CARD,
    DEBIT_CARD,
    NET_BANKING,
    /** Charged under an auto-pay mandate. Customers cannot choose it at checkout. */
    AUTO_PAY;

    /** Whether a customer may choose this method at checkout. */
    boolean customerSelectable() {
        return this != AUTO_PAY;
    }

    /** The name printed on a receipt, for example {@code NET BANKING}. */
    String label() {
        return name().replace('_', ' ');
    }
}
