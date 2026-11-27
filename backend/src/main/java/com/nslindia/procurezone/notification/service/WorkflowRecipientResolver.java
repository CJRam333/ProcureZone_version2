package com.nslindia.procurezone.notification.service;

import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.repository.EmployeeRoleMappingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Resolves the workflow-email recipients ("route to next actor, CC previous actor").
 *
 * <p>This is a thin REUSE layer over existing lookups — it does NOT introduce a second source of
 * truth. RM/DeptHead come from tbl_map_emp_reporting via
 * {@code EmployeeReportingRepository.findActiveSupervisors} (the same defensive lookup the employee
 * screens use); Procurement comes from {@code EmployeeRoleMappingRepository.findEmployeeNumbersByRole}
 * (the same role table). Shared by IndentService and IssueNoteService so both route identically.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkflowRecipientResolver {

    /**
     * role_id of the Procurement role in tbl_roles_master. Was 5, which is "Department Head" — so
     * every Procurement-bound mail (final approval + PDF, issue-note RM-approved) went to Dept Heads.
     * 6 = "Procurement" in tbl_roles_master and is what legacy used (IndentEmail / IssueEmail roleId=6).
     */
    public static final int ROLE_PROCUREMENT = 6;

    private final EmployeeReportingRepository employeeReportingRepository;
    private final EmployeeRepository employeeRepository;
    private final EmployeeRoleMappingRepository employeeRoleMappingRepository;

    /**
     * Email of an employee's reporting manager (RM / L1 approver).
     *
     * <p>Uses the list-based {@code findActiveSupervisors} (latest report_start, then latest id — the
     * same pick the employee screens make). The previous single-result lookup threw
     * IncorrectResultSizeDataAccessException for any employee with more than one active supervisor
     * row, so that employee's workflow mail was silently skipped.
     */
    public Optional<String> reportingManagerEmail(Integer empNumber) {
        return reportingManager(empNumber)
                .map(Employee::getEmail)
                .filter(e -> e != null && !e.isBlank());
    }

    /**
     * The reporting manager as an employee (same pick as {@link #reportingManagerEmail}); used where a mail
     * names who holds a document ("waiting for ..."). Empty when there is none.
     */
    public Optional<Employee> reportingManager(Integer empNumber) {
        if (empNumber == null) {
            return Optional.empty();
        }
        List<Integer> supervisors = employeeReportingRepository.findActiveSupervisors(empNumber);
        if (supervisors.size() > 1) {
            log.warn("Employee {} has {} active reporting managers {} — mailing the most recent ({})",
                    empNumber, supervisors.size(), supervisors, supervisors.get(0));
        }
        return supervisors.stream().findFirst()
                .flatMap(employeeRepository::findById);
    }

    /**
     * Email of the Department Head above a given RM — the RM's OWN reporting manager (one level up
     * the same chain). This matches the hierarchy-scoped L2 queue: after an RM (the creator's
     * supervisor) approves, the next actor is that RM's supervisor.
     */
    public Optional<String> deptHeadEmailAboveRm(Integer rmEmpNumber) {
        return reportingManagerEmail(rmEmpNumber);
    }

    /**
     * All active Procurement-role (role_id = 6) employee emails — global, matching the procurement
     * queue's global (non-department) scope. Empty list if none are configured (caller decides).
     */
    public List<String> procurementEmails() {
        List<String> emails = employeeRoleMappingRepository.findEmployeeNumbersByRole(ROLE_PROCUREMENT).stream()
                .map(employeeRepository::findById)
                .flatMap(Optional::stream)
                .map(Employee::getEmail)
                .filter(e -> e != null && !e.isBlank())
                .distinct()
                .collect(Collectors.toList());
        if (emails.isEmpty()) {
            log.warn("No Procurement-role (role_id={}) recipients with a valid email were found", ROLE_PROCUREMENT);
        }
        return emails;
    }
}
