package com.nslindia.procurezone.indent;

import java.util.List;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;

/**
 * THE single place that decides (a) which approval stage an indent is at and (b) who may act on it.
 * Every approve / reject / request-info / procurement-update entry point in {@link IndentService}
 * calls {@link #assertCanActOn} - no endpoint carries its own copy of these rules.
 *
 * Rules (Package A, decisions D1-D5):
 *  - The stage is derived from approvedStatus / finalStatus / procurementStatus (the three workflow
 *    columns), NOT from the old single indent_status column. An indent can be acted on ONLY at its
 *    exact stage: an indent waiting for the HOD can never be approved again by the RM.
 *  - RM stage: only the raiser's own reporting manager (the single active tbl_map_emp_reporting row),
 *    who must hold SUPERVISOR.
 *  - HOD stage: only a real DEPTHEAD who is the active manager of the person who did the RM stage
 *    (indent.approvedBy: the RM, or the raiser themself for the Supervisor bypass). ADMIN never counts.
 *  - Procurement stage: only a PROCUREMENT user.
 *  - Nobody ever acts on their own indent. ADMIN / SUPERADMIN / PLANTMANAGER confer NO approval
 *    authority: roles are only ever matched against SUPERVISOR / DEPTHEAD / PROCUREMENT here.
 *  - Bad reporting data (no manager, two managers, self-reporting) fails LOUDLY with a clear message;
 *    it is never worked around.
 */
@Component
public class IndentApprovalGuard {

    /** Where an indent currently sits in User -> RM -> HOD -> Procurement. */
    public enum Stage {
        /** Not submitted yet. */
        DRAFT,
        /** Waiting for the raiser's Reporting Manager. */
        RM,
        /** RM stage done (or bypassed), waiting for the HOD. */
        HOD,
        /** HOD approved; Procurement owns it. */
        PROCUREMENT,
        /** Rejected / cancelled. */
        TERMINAL,
        /** A workflow-column combination that matches no stage (e.g. On Hold). */
        UNKNOWN
    }

    static final String ROLE_SUPERVISOR = "SUPERVISOR";
    static final String ROLE_DEPTHEAD = "DEPTHEAD";
    static final String ROLE_PROCUREMENT = "PROCUREMENT";

    private final EmployeeReportingRepository reportingRepository;

    public IndentApprovalGuard(EmployeeReportingRepository reportingRepository) {
        this.reportingRepository = reportingRepository;
    }

    // ---------------------------------------------------------------- stage derivation

    /**
     * Derives the stage from the three workflow columns. indent_status is consulted only to exclude
     * drafts / rejected / held indents, never to decide who acts.
     */
    public static Stage stageOf(Indent indent) {
        Integer s = idOf(indent.getStatus());
        Integer a = idOf(indent.getApprovedStatus());
        Integer f = idOf(indent.getFinalStatus());
        Integer p = idOf(indent.getProcurementStatus());
        if (s == null || a == null || f == null || p == null) {
            return Stage.UNKNOWN;
        }

        // Terminal: rejected/cancelled (S=4), RM rejected (A=2, or A=4 written on every reject),
        // HOD rejected (F=2). Checked first so a rejected indent can never be acted on again.
        if (s == 4 || a == 2 || a == 4 || f == 2) {
            return Stage.TERMINAL;
        }
        if (s == 1 && a == 1 && f == 1 && p == 1) {
            return Stage.DRAFT;
        }
        if (s == 2 && a == 1) {
            return Stage.RM;
        }
        if (a == 3 && f == 1 && (s == 2 || s == 3)) {
            return Stage.HOD;
        }
        if (a == 3 && f == 4 && p >= 4) {
            return Stage.PROCUREMENT;
        }
        return Stage.UNKNOWN;
    }

    private static Integer idOf(IndentStatus status) {
        return status == null ? null : status.getId();
    }

    // ---------------------------------------------------------------- the central check

    /**
     * Throws unless {@code actor} may act on {@code indent} at {@code requiredStage}.
     * <ul>
     *   <li>wrong stage -> {@link IllegalStateException} (HTTP 400, clear message)</li>
     *   <li>not allowed to act -> {@link ResponseStatusException} 403 with a clear message</li>
     *   <li>bad reporting data -> {@link IllegalStateException} ("Reporting-data error: ...")</li>
     * </ul>
     *
     * @param actorEmpNumber the signed-in employee's number (null denies)
     * @param actorRoles     the signed-in user's normalized roles (null/empty denies)
     */
    public void assertCanActOn(Indent indent, Integer actorEmpNumber, Set<String> actorRoles, Stage requiredStage) {
        Stage actual = stageOf(indent);
        if (actual != requiredStage) {
            throw new IllegalStateException(stageMismatchMessage(indent, actual, requiredStage));
        }
        if (actorEmpNumber == null) {
            throw deny("Your account is not linked to an employee record, so you cannot act on indents.");
        }
        Set<String> roles = actorRoles == null ? Set.of() : actorRoles;

        // Nobody acts on their own indent, at any stage.
        if (isRaiser(indent, actorEmpNumber)) {
            throw deny("You cannot approve or reject an indent you raised yourself.");
        }

        switch (requiredStage) {
            case RM -> assertRm(indent, actorEmpNumber, roles);
            case HOD -> assertHod(indent, actorEmpNumber, roles);
            case PROCUREMENT -> {
                if (!roles.contains(ROLE_PROCUREMENT)) {
                    throw deny("Only a Procurement user can act on an indent at the Procurement stage.");
                }
            }
            default -> throw new IllegalStateException(
                    "Indent " + indent.getIndentNumber() + " is at stage " + requiredStage
                            + ", which has no approval action.");
        }
    }

    /**
     * Stage-agnostic form used by smart-route endpoints: derives the stage, requires it to be one of
     * {@code allowedStages}, runs the full check for that stage and returns it.
     */
    public Stage assertCanActAtCurrentStage(Indent indent, Integer actorEmpNumber, Set<String> actorRoles,
            Stage... allowedStages) {
        Stage actual = stageOf(indent);
        for (Stage allowed : allowedStages) {
            if (allowed == actual) {
                assertCanActOn(indent, actorEmpNumber, actorRoles, actual);
                return actual;
            }
        }
        // Not one of the allowed stages: reuse the stage-mismatch wording against the first allowed one.
        throw new IllegalStateException(stageMismatchMessage(indent, actual, allowedStages[0]));
    }

    /** Non-throwing form for UI flags and queue-consistency checks. */
    public boolean canActAtCurrentStage(Indent indent, Integer actorEmpNumber, Set<String> actorRoles,
            Stage... allowedStages) {
        try {
            assertCanActAtCurrentStage(indent, actorEmpNumber, actorRoles, allowedStages);
            return true;
        } catch (IllegalStateException | ResponseStatusException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- RM stage

    private void assertRm(Indent indent, Integer actor, Set<String> roles) {
        if (!roles.contains(ROLE_SUPERVISOR)) {
            throw deny("Only the raiser's Reporting Manager (a user with the Supervisor role) can act at the RM stage.");
        }
        Employee raiser = requireRaiser(indent);
        Integer manager = soleActiveManager(raiser.getEmployeeNumber(), "the indent raiser " + nameOf(raiser));
        if (!manager.equals(actor)) {
            throw deny("Only " + nameOf(raiser) + "'s own Reporting Manager can act at the RM stage.");
        }
    }

    // ---------------------------------------------------------------- HOD stage

    private void assertHod(Indent indent, Integer actor, Set<String> roles) {
        if (!roles.contains(ROLE_DEPTHEAD)) {
            throw deny("Only a Department Head (HOD) can act at the HOD stage.");
        }
        // The person who did the RM stage: the RM, or the raiser themself for the Supervisor bypass
        // (submitIndent records approvedBy = raiser). The HOD is that person's single active manager.
        // No fallback when it is missing: an HOD-stage indent with no recorded RM-stage approver is a
        // data error and fails loudly (the HOD queue is built on the same field).
        Employee rmStage = indent.getApprovedBy();
        if (rmStage == null || rmStage.getEmployeeNumber() == null) {
            throw new IllegalStateException(
                    "Data error: indent " + indent.getIndentNumber() + " is waiting for the HOD but has no "
                            + "recorded RM-stage approver, so its HOD cannot be determined. "
                            + "Ask the administrator to correct the indent.");
        }
        Integer hod = soleActiveManager(rmStage.getEmployeeNumber(), "the RM-stage approver " + nameOf(rmStage));
        if (!hod.equals(actor)) {
            throw deny("This indent is not in your reporting chain. Only the HOD above "
                    + nameOf(rmStage) + " can act at the HOD stage.");
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The one active manager of {@code employeeNumber}. Fails loudly (never works around) when the
     * reporting rule "one manager, never yourself" is violated. Public so the issue-note guard
     * (Package B) applies the SAME reporting-line rule and the SAME data-error messages.
     */
    public Integer soleActiveManager(Integer employeeNumber, String who) {
        List<EmployeeReporting> rows = reportingRepository.findActiveSupervisorRows(employeeNumber);
        if (rows.isEmpty()) {
            throw new IllegalStateException(
                    "Reporting-data error: " + who + " has no active reporting manager, so this approval "
                            + "cannot be routed. Ask the administrator to assign a reporting manager.");
        }
        if (rows.size() > 1) {
            throw new IllegalStateException(
                    "Reporting-data error: " + who + " has " + rows.size() + " active reporting managers "
                            + "(exactly one is allowed). Ask the administrator to fix the reporting hierarchy.");
        }
        Integer manager = rows.get(0).getSupervisorEmployeeNumber();
        if (manager == null || manager.equals(employeeNumber)) {
            throw new IllegalStateException(
                    "Reporting-data error: " + who + " is configured to report to themselves. "
                            + "Ask the administrator to fix the reporting hierarchy.");
        }
        return manager;
    }

    private static Employee requireRaiser(Indent indent) {
        Employee raiser = indent.getEmployee() != null ? indent.getEmployee() : indent.getCreatedBy();
        if (raiser == null || raiser.getEmployeeNumber() == null) {
            throw new IllegalStateException(
                    "Indent " + indent.getIndentNumber() + " has no raiser on record; it cannot be routed.");
        }
        return raiser;
    }

    static boolean isRaiser(Indent indent, Integer empNumber) {
        return (indent.getEmployee() != null && empNumber.equals(indent.getEmployee().getEmployeeNumber()))
                || (indent.getCreatedBy() != null && empNumber.equals(indent.getCreatedBy().getEmployeeNumber()));
    }

    private static String nameOf(Employee e) {
        String name = e.getEmpName();
        return (name == null || name.isBlank()) ? "employee " + e.getEmployeeNumber() : name;
    }

    private static ResponseStatusException deny(String message) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, message);
    }

    private static String stageMismatchMessage(Indent indent, Stage actual, Stage required) {
        String where = switch (actual) {
            case DRAFT -> "it has not been submitted yet";
            case RM -> "it is waiting for the Reporting Manager (RM) approval";
            case HOD -> "it is waiting for the Department Head (HOD) approval";
            case PROCUREMENT -> "it has already been approved and is with Procurement";
            case TERMINAL -> "it has been rejected or cancelled";
            case UNKNOWN -> "it is in a state that has no approval step (for example On Hold)";
        };
        String needed = switch (required) {
            case RM -> "the RM stage";
            case HOD -> "the HOD stage";
            case PROCUREMENT -> "the Procurement stage";
            default -> "an approval stage";
        };
        return "Indent " + indent.getIndentNumber() + " cannot be acted on at " + needed + ": " + where + ".";
    }
}
