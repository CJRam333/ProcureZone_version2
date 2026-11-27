package com.nslindia.procurezone.notification.service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Small, pure rules shared by the indent and issue-note mails (so both apply them the same way).
 */
public final class WorkflowMailRules {

    /**
     * name@dotted-domain. Same rule as the employee-save check (EmployeeEmailValidator). 12 accounts have a
     * plain username instead of an email (local-password login); mailing those only produces failed sends.
     */
    private static final Pattern EMAIL = Pattern.compile(
            "^[^@\\s]+@([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?\\.)+[A-Za-z]{2,}$");

    private WorkflowMailRules() {
    }

    public static boolean isValidEmail(String value) {
        return value != null && EMAIL.matcher(value.trim()).matches();
    }

    public static boolean sameAddress(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }

    /** True when {@code address} is one of {@code recipients} (case-insensitive). */
    public static boolean contains(List<String> recipients, String address) {
        return recipients != null && recipients.stream().anyMatch(r -> sameAddress(r, address));
    }

    /** {@code recipients} without {@code address}; null stays null, an emptied list becomes null (no CC). */
    public static List<String> without(List<String> recipients, String address) {
        if (recipients == null) {
            return null;
        }
        List<String> kept = recipients.stream().filter(r -> !sameAddress(r, address)).toList();
        return kept.isEmpty() ? null : kept;
    }
}
