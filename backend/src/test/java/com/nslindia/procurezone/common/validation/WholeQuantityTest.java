package com.nslindia.procurezone.common.validation;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

/** Owner rule 2026-11-29: a submitted quantity is a whole number of at least 1. */
class WholeQuantityTest {

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    @Test
    void oneTwoAndTenAreAccepted() {
        for (String s : new String[] { "1", "2", "10", "99999" }) {
            assertTrue(WholeQuantity.isWholeAtLeastOne(d(s)), s);
            assertDoesNotThrow(() -> WholeQuantity.require(d(s), "Quantity", "line 1"), s);
        }
    }

    @Test
    void wholeNumbersWrittenWithTrailingZerosAreAccepted() {
        // JSON clients may send 2.0, and the DB column is decimal(20,2) so values come back as 2.00
        for (String s : new String[] { "2.0", "2.00", "10.000", "1E+1" }) {
            assertTrue(WholeQuantity.isWholeAtLeastOne(d(s)), s);
            assertDoesNotThrow(() -> WholeQuantity.require(d(s), "Quantity", null), s);
        }
    }

    @Test
    void fractionsAreRejectedWithTheWholeNumberMessage() {
        for (String s : new String[] { "0.01", "1.5", "2.5", "4.01", "99998.99" }) {
            assertFalse(WholeQuantity.isWholeAtLeastOne(d(s)), s);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> WholeQuantity.require(d(s), "Quantity", "line 3"), s);
            assertTrue(e.getMessage().startsWith("Quantity must be a whole number"), e.getMessage());
            assertTrue(e.getMessage().contains("line 3"), e.getMessage());
        }
    }

    @Test
    void zeroAndNegativesAreRejectedAsBelowTheMinimum() {
        for (String s : new String[] { "0", "0.00", "-1", "-10", "-2.5" }) {
            assertFalse(WholeQuantity.isWholeAtLeastOne(d(s)), s);
            assertThrows(IllegalArgumentException.class, () -> WholeQuantity.require(d(s), "Quantity", null), s);
        }
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WholeQuantity.require(d("0"), "RM quantity", "line item 9")).getMessage()
                .startsWith("RM quantity must be a whole number of at least 1"));
    }

    @Test
    void aMissingQuantityIsRejectedNotIgnored() {
        assertFalse(WholeQuantity.isWholeAtLeastOne(null));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> WholeQuantity.require(null, "Dept quantity", "line 2"));
        assertEquals("Dept quantity is required for line 2", e.getMessage());
    }

    @Test
    void theRuleIsExactlyStripTrailingZerosScaleAtMostZero() {
        for (String s : new String[] { "2", "2.0", "2.5", "4.01", "100", "1E+3", "0.10" }) {
            boolean expected = d(s).stripTrailingZeros().scale() <= 0;
            assertEquals(expected, WholeQuantity.isWhole(d(s)), s);
        }
    }
}
