package com.nslindia.procurezone.employee;

import java.util.regex.Pattern;

import com.nslindia.procurezone.common.exception.BadRequestException;

/**
 * Package C item 7: format check for tbl_emp_master.emp_email on SAVE (create / update).
 *
 * emp_email is ALSO the login identifier: a value containing "@" is an LDAP (directory) login, anything else
 * is a local-password username (AuthService routes on "@"). So the rule is applied to every value that
 * CLAIMS to be an email address (contains "@"); a username-style identifier (no "@") and an empty value are
 * allowed, otherwise no new local-login account could be created. Existing rows are never changed.
 *
 * A value with "@" must be local@domain where the domain is dotted (at least one dot, valid labels, a
 * letters-only top level of 2+ characters). "john@", "@company.com", "john@company", "a@b@c.com" and
 * values with spaces are rejected with a clear message.
 */
final class EmployeeEmailValidator {

    private static final Pattern EMAIL = Pattern.compile(
            "^[^@\\s]+@([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?\\.)+[A-Za-z]{2,}$");

    private EmployeeEmailValidator() {
    }

    /** Throws {@link BadRequestException} when {@code value} is not an acceptable email / username. */
    static void validate(String value) {
        if (value == null || value.isEmpty()) {
            return;                                  // empty is allowed
        }
        if (!value.equals(value.trim())) {
            throw new BadRequestException("Email/username must not start or end with a space: '" + value + "'.");
        }
        if (value.indexOf('@') < 0) {
            return;                                  // username-style local-login identifier
        }
        if (!EMAIL.matcher(value).matches()) {
            throw new BadRequestException("'" + value + "' is not a valid email address: it needs a name, one '@' "
                    + "and a domain with a dot (for example name@company.com). Use a username without '@' for a "
                    + "local-password account.");
        }
    }
}
