package com.nslindia.procurezone.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.identity.EmployeeRole;
import com.nslindia.procurezone.identity.EmployeeRoleRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.RoleNormalizer;

/**
 * THE one place that enforces the reporting-line rules when tbl_map_emp_reporting is written
 * (Package C). Every writer (admin reporting screen create / update / delete, employee create and
 * update) calls it, so the rules cannot be bypassed by picking a different screen.
 *
 * Rules (fixed by the product owner):
 *  1. nobody reports to themselves;
 *  2. exactly one active manager per user (writers retire the old row; reactivating a row while another
 *     is active is refused);
 *  3. a supervisor (RM) must have an HOD: the manager of a user who is not a Department Head must itself
 *     report to an employee holding the Department Head role;
 *  4. no loops;
 *  5. depth is exactly user -> RM -> HOD: a Department Head is the top (reports to nobody) and nothing
 *     sits between an RM and their HOD.
 *
 * Only the row being saved and its immediate neighbours are examined, so an unrelated bad row elsewhere
 * never blocks a save. Violations throw {@link IllegalArgumentException} (HTTP 400) with a clear
 * "Reporting-line rule: ..." message; nothing is silently corrected.
 */
@Component
public class ReportingLineValidator {

    static final String PREFIX = "Reporting-line rule: ";
    private static final String ROLE_DEPTHEAD = "DEPTHEAD";
    private static final int MAX_WALK = 50;

    private final EmployeeReportingRepository reportingRepository;
    private final EmployeeRoleRepository employeeRoleRepository;
    private final EmployeeRepository employeeRepository;

    public ReportingLineValidator(EmployeeReportingRepository reportingRepository,
            EmployeeRoleRepository employeeRoleRepository, EmployeeRepository employeeRepository) {
        this.reportingRepository = reportingRepository;
        this.employeeRoleRepository = employeeRoleRepository;
        this.employeeRepository = employeeRepository;
    }

    /** Validates making {@code supervisor} the (new) active manager of {@code subordinate}. */
    public void validateAssignment(Integer subordinate, Integer supervisor) {
        if (subordinate == null || supervisor == null) {
            throw fail("both the employee and the manager are required.");
        }
        // 1. no self-reporting
        if (subordinate.equals(supervisor)) {
            throw fail(label(subordinate) + " cannot report to themselves.");
        }
        // existence
        if (!employeeRepository.existsById(supervisor)) {
            throw fail("the chosen manager (employee " + supervisor + ") does not exist.");
        }
        if (!employeeRepository.existsById(subordinate)) {
            throw fail("the employee (employee " + subordinate + ") does not exist.");
        }
        boolean subIsHod = holdsDeptHead(subordinate);
        boolean supIsHod = holdsDeptHead(supervisor);

        // 5a. a Department Head is the top of the chain
        if (subIsHod) {
            throw fail(label(subordinate) + " holds the Department Head role, which is the top of the reporting "
                    + "chain. A Department Head cannot report to anyone.");
        }
        // 4. no loops: the subordinate must not be anywhere above the chosen manager
        if (isAbove(subordinate, supervisor)) {
            throw fail("this would create a reporting loop: " + label(subordinate) + " is already above "
                    + label(supervisor) + " in the chain.");
        }
        // 5b. someone who manages others is an RM: their own manager must be the HOD
        if (!supIsHod && !reportingRepository.findSubordinateNumbers(subordinate).isEmpty()) {
            throw fail(label(subordinate) + " manages other employees (is an RM), so their manager must be a "
                    + "Department Head. The chain is exactly user -> RM -> HOD; " + label(supervisor)
                    + " does not hold the Department Head role.");
        }
        // 3. the chosen manager is acting as the RM: they must have exactly one HOD above them
        if (!supIsHod) {
            List<EmployeeReporting> above = reportingRepository.findActiveSupervisorRows(supervisor);
            if (above.isEmpty()) {
                throw fail(label(supervisor) + " has no manager, so " + label(subordinate)
                        + " would have no HOD. Give " + label(supervisor) + " a Department Head manager first, "
                        + "or choose a Department Head as the manager.");
            }
            if (above.size() > 1) {
                throw fail(label(supervisor) + " has " + above.size() + " active managers (exactly one is "
                        + "allowed). Fix the manager's reporting line first.");
            }
            Integer hod = above.get(0).getSupervisorEmployeeNumber();
            if (hod == null || hod.equals(supervisor) || !holdsDeptHead(hod)) {
                throw fail(label(supervisor) + "'s manager (" + label(hod) + ") does not hold the Department "
                        + "Head role, so " + label(subordinate) + " would have no HOD. The chain must be "
                        + "exactly user -> RM -> HOD.");
            }
            // 5c. nothing above the HOD
            if (hod != null && reportingRepository.hasSupervisor(hod)) {
                throw fail("the HOD " + label(hod) + " itself reports to someone. The chain must end at the "
                        + "HOD (user -> RM -> HOD); fix the Department Head's reporting line first.");
            }
        }
    }

    /**
     * Validates {@code subordinate} LOSING its active manager (delete / deactivate / "remove manager").
     * An RM (someone who manages others) who is not a Department Head must keep their HOD.
     */
    public void validateRemoval(Integer subordinate) {
        if (subordinate == null) {
            return;
        }
        int reports = reportingRepository.findSubordinateNumbers(subordinate).size();
        if (reports > 0 && !holdsDeptHead(subordinate)) {
            throw fail(label(subordinate) + " manages " + reports + " employee(s) and is not a Department Head, "
                    + "so they must keep an HOD. Move their team to another manager first.");
        }
    }

    // ------------------------------------------------------------------ helpers

    /** True when {@code candidate} appears in the active management chain above {@code start}. */
    private boolean isAbove(Integer candidate, Integer start) {
        Set<Integer> seen = new HashSet<>();
        Deque<Integer> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty() && seen.size() < MAX_WALK) {
            Integer current = queue.poll();
            if (!seen.add(current)) {
                continue;
            }
            for (EmployeeReporting row : reportingRepository.findActiveSupervisorRows(current)) {
                Integer up = row.getSupervisorEmployeeNumber();
                if (up == null) {
                    continue;
                }
                if (up.equals(candidate)) {
                    return true;
                }
                queue.add(up);
            }
        }
        return false;
    }

    private boolean holdsDeptHead(Integer employeeNumber) {
        List<EmployeeRole> roles = employeeRoleRepository.findByEmployee_EmployeeNumberAndStatus(employeeNumber, 1);
        return roles.stream().anyMatch(er -> er.getRole() != null
                && ROLE_DEPTHEAD.equals(RoleNormalizer.normalize(er.getRole().getCode())));
    }

    private String label(Integer employeeNumber) {
        if (employeeNumber == null) {
            return "(nobody)";
        }
        String name = employeeRepository.findById(employeeNumber).map(Employee::getEmpName).orElse(null);
        return (name == null || name.isBlank()) ? "employee " + employeeNumber : name + " (employee " + employeeNumber + ")";
    }

    private static IllegalArgumentException fail(String message) {
        return new IllegalArgumentException(PREFIX + message);
    }
}
