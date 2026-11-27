package com.nslindia.procurezone.issuenote;

import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.indent.IndentApprovalGuard;

/**
 * THE single place that decides (a) which approval stage an issue note is at and (b) who may act on
 * it. Every approve / reject / issue / return / submit / cancel entry point in {@link IssueNoteService}
 * calls it (Package B, same pattern as {@link IndentApprovalGuard}).
 *
 * Flow (product owner): User -> own RM -> Stores. There is NO HOD stage.
 *  - A Supervisor's or an HOD's own issue note goes straight to Stores (created at the STORES stage).
 *  - RM stage: only the raiser's single active manager, who must hold SUPERVISOR. Never the raiser.
 *    An HOD can act here only if they are that very manager AND hold SUPERVISOR; HOD role grants nothing.
 *  - Stores stage (issue, reject, return): only a stores user (ISSUECONFIRM) or PROCUREMENT, never the raiser.
 *  - ADMIN / SUPERADMIN / PLANTMANAGER never approve, reject, issue or raise: roles are only ever
 *    matched against SUPERVISOR / DEPTHEAD / ISSUECONFIRM / PROCUREMENT here.
 *  - Bad reporting data (no manager, two managers, self-reporting) fails LOUDLY with a clear message.
 *
 * The stage is derived from the workflow columns (status, approvedStatus, storesByStatus).
 */
@Component
public class IssueNoteApprovalGuard {

    public enum Stage {
        /** Created, not submitted (status 1). */
        DRAFT,
        /** Submitted, waiting for the raiser's Reporting Manager (status 2, approvedStatus 1). */
        RM,
        /** RM approved or bypassed, waiting for Stores to issue (status 3, approvedStatus 3, stores 1). */
        STORES,
        /** Goods issued (status 8). Only a return is possible. */
        ISSUED,
        /** Rejected, cancelled or returned. Nothing more can happen. */
        TERMINAL,
        /** A combination that matches no stage (legacy manager-approved rows, etc.). */
        UNKNOWN
    }

    static final String ROLE_SUPERVISOR = "SUPERVISOR";
    static final String ROLE_DEPTHEAD = "DEPTHEAD";
    static final String ROLE_ISSUECONFIRM = "ISSUECONFIRM";
    static final String ROLE_PROCUREMENT = "PROCUREMENT";

    private final IndentApprovalGuard reportingRules;

    public IssueNoteApprovalGuard(IndentApprovalGuard reportingRules) {
        this.reportingRules = reportingRules;
    }

    // ---------------------------------------------------------------- stage derivation

    public static Stage stageOf(IssueNote note) {
        Integer s = note.getStatus();
        Integer a = note.getApprovedStatus();
        Integer st = note.getStoresByStatus();
        if (s == null) {
            return Stage.UNKNOWN;
        }
        // Terminal first: cancelled (0), rejected by RM (5) / manager (6) / stores (9), returned (10),
        // RM-rejected (A=2) or stores-rejected (stores=2) columns.
        if (s == 0 || s == 5 || s == 6 || s == 9 || s == 10
                || (a != null && a == 2) || (st != null && st == 2)) {
            return Stage.TERMINAL;
        }
        if (s == 8) {
            return Stage.ISSUED;
        }
        if (s == 1) {
            return Stage.DRAFT;
        }
        if (s == 2 && a != null && a == 1) {
            return Stage.RM;
        }
        if (s == 3 && a != null && a == 3 && (st == null || st == 1)) {
            return Stage.STORES;
        }
        return Stage.UNKNOWN;
    }

    // ---------------------------------------------------------------- the central check

    /**
     * Throws unless {@code actor} may act on {@code note} at {@code requiredStage}.
     * Wrong stage -> IllegalStateException (400); not allowed -> 403; bad reporting data -> 400
     * "Reporting-data error: ...".
     */
    public void assertCanActOn(IssueNote note, Integer actorEmpNumber, Set<String> actorRoles, Stage requiredStage) {
        Stage actual = stageOf(note);
        if (actual != requiredStage) {
            throw new IllegalStateException(stageMismatchMessage(note, actual, requiredStage));
        }
        if (actorEmpNumber == null) {
            throw deny("Your account is not linked to an employee record, so you cannot act on issue notes.");
        }
        Set<String> roles = actorRoles == null ? Set.of() : actorRoles;

        switch (requiredStage) {
            case RM -> {
                if (actorEmpNumber.equals(note.getCreatedBy())) {
                    throw deny("You cannot approve or reject an issue note you raised yourself.");
                }
                if (!roles.contains(ROLE_SUPERVISOR)) {
                    throw deny("Only the raiser's own Reporting Manager (a user with the Supervisor role) "
                            + "can approve or reject at the RM stage.");
                }
                Integer manager = reportingRules.soleActiveManager(note.getCreatedBy(),
                        "the issue note raiser (employee " + note.getCreatedBy() + ")");
                if (!manager.equals(actorEmpNumber)) {
                    throw deny("Only the raiser's own Reporting Manager can approve or reject this issue note.");
                }
            }
            case STORES, ISSUED -> {
                if (actorEmpNumber.equals(note.getCreatedBy())) {
                    throw deny("You cannot issue, reject or return an issue note you raised yourself.");
                }
                // In this deployment the Stores function is performed by PROCUREMENT users: the role code
                // "IissueConfirm" in tbl_roles_master normalizes to "IISSUECONFIRM", which never matches
                // "ISSUECONFIRM", so ISSUECONFIRM alone would exclude every real Stores user.
                boolean stores = roles.contains(ROLE_ISSUECONFIRM) || roles.contains(ROLE_PROCUREMENT);
                if (!stores) {
                    throw deny(requiredStage == Stage.STORES
                            ? "Only a Stores user can issue or reject an issue note at the Stores stage."
                            : "Only a Stores user can return issued materials.");
                }
            }
            default -> throw new IllegalStateException(
                    "Issue note " + note.getIssueNoteNumber() + " is at stage " + requiredStage
                            + ", which has no approval action.");
        }
    }

    /** Non-throwing form for UI flags and queue-consistency checks. */
    public boolean canActOn(IssueNote note, Integer actorEmpNumber, Set<String> actorRoles, Stage requiredStage) {
        try {
            assertCanActOn(note, actorEmpNumber, actorRoles, requiredStage);
            return true;
        } catch (IllegalStateException | ResponseStatusException e) {
            return false;
        }
    }

    /**
     * The raiser of a NORMAL note must have exactly one valid active manager, otherwise the note would
     * sit at the RM stage forever. Checked at submit so bad data fails loudly at the source.
     */
    public void assertRmResolvable(IssueNote note) {
        reportingRules.soleActiveManager(note.getCreatedBy(),
                "the issue note raiser (employee " + note.getCreatedBy() + ")");
    }

    /** True when this raiser's note skips approval (Supervisor or HOD raising their own note). */
    public static boolean raisesDirectToStores(Set<String> raiserRoles) {
        return raiserRoles != null
                && (raiserRoles.contains(ROLE_SUPERVISOR) || raiserRoles.contains(ROLE_DEPTHEAD));
    }

    // ---------------------------------------------------------------- helpers

    private static ResponseStatusException deny(String message) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, message);
    }

    private static String stageMismatchMessage(IssueNote note, Stage actual, Stage required) {
        String where = switch (actual) {
            case DRAFT -> "it has not been submitted yet";
            case RM -> "it is waiting for the Reporting Manager (RM) approval";
            case STORES -> "it is waiting for Stores to issue it";
            case ISSUED -> "the goods have already been issued";
            case TERMINAL -> "it has been rejected, cancelled or returned";
            case UNKNOWN -> "it is in a state that has no approval step";
        };
        String needed = switch (required) {
            case RM -> "the RM stage";
            case STORES -> "the Stores stage";
            case ISSUED -> "a return";
            default -> "an approval stage";
        };
        return "Issue note " + note.getIssueNoteNumber() + " cannot be acted on at " + needed + ": " + where + ".";
    }
}
