package com.powerbill.payment.internal;

/**
 * Where a payment is in its life cycle. Each constant's name is the value stored in {@code payment_transactions.status}
 * and sent in JSON, so the names must match the column's CHECK constraint.
 */
enum PaymentStatus {
    /** The checkout exists and the gateway has not reported a result yet. */
    INITIATED,
    /** The gateway accepted the payment but has not confirmed it yet. */
    PENDING,
    SUCCEEDED,
    FAILED,
    /** The checkout timed out before the gateway reported a result. */
    EXPIRED;

    /** Whether the gateway can still settle or fail this payment. */
    boolean open() {
        return this == INITIATED || this == PENDING;
    }
}
