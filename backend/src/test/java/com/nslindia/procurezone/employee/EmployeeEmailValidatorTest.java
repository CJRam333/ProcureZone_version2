package com.nslindia.procurezone.employee;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.nslindia.procurezone.common.exception.BadRequestException;

/** Package C item 7: email format on save. Pure unit test. */
class EmployeeEmailValidatorTest {

    private static void rejected(String v) {
        BadRequestException e = assertThrows(BadRequestException.class, () -> EmployeeEmailValidator.validate(v), v);
        assertTrue(e.getMessage().length() > 20, "message must explain the problem");
    }

    @Test
    void validEmailsAreAccepted() {
        for (String v : new String[] { "name@nuziveeduseeds.com", "first.last@sub.company.co.in",
                "a_b+tag@x-y.example.org", "N@A.IO" }) {
            assertDoesNotThrow(() -> EmployeeEmailValidator.validate(v), v);
        }
    }

    @Test
    void emailsWithoutAValidDomainAreRejected() {
        for (String v : new String[] { "name@", "@company.com", "name@company", "name@company.", "name@.com",
                "name@com.", "a@b@c.com", "name@comp any.com", "name@company.c", "name@-x.com", "name@x..com" }) {
            rejected(v);
        }
    }

    @Test
    void emptyIsAllowed() {
        assertDoesNotThrow(() -> EmployeeEmailValidator.validate(null));
        assertDoesNotThrow(() -> EmployeeEmailValidator.validate(""));
    }

    @Test
    void aUsernameWithoutAtSignIsAllowedBecauseItIsTheLocalLoginIdentifier() {
        assertDoesNotThrow(() -> EmployeeEmailValidator.validate("local.user"));
        assertDoesNotThrow(() -> EmployeeEmailValidator.validate("pzraiser"));
    }

    @Test
    void leadingOrTrailingSpacesAreRejected() {
        rejected(" name@company.com");
        rejected("name@company.com ");
        rejected(" localuser");
    }
}
