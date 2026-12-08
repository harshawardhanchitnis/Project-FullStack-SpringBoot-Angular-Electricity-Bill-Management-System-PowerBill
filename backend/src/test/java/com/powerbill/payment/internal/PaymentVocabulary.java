package com.powerbill.payment.internal;

import java.util.Arrays;
import java.util.List;

/** Exposes the payment enums' names to tests outside this package, such as the database constraint check. */
public final class PaymentVocabulary {
    private PaymentVocabulary() {}

    public static List<String> statuses() {
        return Arrays.stream(PaymentStatus.values()).map(Enum::name).toList();
    }

    public static List<String> methods() {
        return Arrays.stream(PaymentMethod.values()).map(Enum::name).toList();
    }
}
