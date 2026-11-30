package com.nslindia.procurezone.common.validation;

import java.math.BigDecimal;

/**
 * Owner rule (2026-11-29): every indent line, issue-note line and RM / Department-Head adjusted quantity is a
 * whole number of at least 1.
 *
 * <p>Whole means {@code stripTrailingZeros().scale() <= 0}, so {@code 2}, {@code 2.0} and {@code 2.00} are whole
 * (a JSON client may send 2.0) while {@code 2.5} and {@code 4.01} are not. The check is applied only to quantities
 * a user submits; stored data is never rewritten, and GRN / PO quantities are deliberately not covered yet.
 *
 * <p>Failures are {@link IllegalArgumentException}s, which {@code RestExceptionHandler} already turns into a
 * 400 {@code INVALID_ARGUMENT} response carrying the message.
 */
public final class WholeQuantity {

    private WholeQuantity() {
    }

    /** True when the value is a whole number and at least 1. */
    public static boolean isWholeAtLeastOne(BigDecimal value) {
        return value != null && isWhole(value) && value.compareTo(BigDecimal.ONE) >= 0;
    }

    /** True when the value has no fractional part (zero and negatives are whole; use {@link #isWholeAtLeastOne}). */
    public static boolean isWhole(BigDecimal value) {
        // BigDecimal.ZERO.stripTrailingZeros() is scale 0 on Java 8+; the explicit signum check keeps that obvious.
        return value != null && (value.signum() == 0 || value.stripTrailingZeros().scale() <= 0);
    }

    /**
     * Rejects a quantity that is not a whole number of at least 1.
     *
     * @param value the submitted quantity (a null is a missing value and is rejected too)
     * @param label what the quantity is, for the message: "Quantity", "RM quantity", "Dept quantity"
     * @param where where it is, for the message: for example "line item 7" or "line 2"; may be null
     */
    public static void require(BigDecimal value, String label, String where) {
        String suffix = where == null || where.isBlank() ? "" : " for " + where;
        if (value == null) {
            throw new IllegalArgumentException(label + " is required" + suffix);
        }
        if (!isWhole(value)) {
            throw new IllegalArgumentException(
                    label + " must be a whole number (received " + value.stripTrailingZeros().toPlainString() + ")" + suffix);
        }
        if (value.compareTo(BigDecimal.ONE) < 0) {
            throw new IllegalArgumentException(
                    label + " must be a whole number of at least 1 (received " + value.stripTrailingZeros().toPlainString() + ")" + suffix);
        }
    }
}
