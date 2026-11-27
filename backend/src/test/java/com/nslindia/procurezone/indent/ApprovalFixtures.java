package com.nslindia.procurezone.indent;

import java.util.List;
import java.util.Set;

import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.identity.Employee;

/**
 * Shared builders for the Package A approval tests. No database: entities are plain objects and the
 * reporting hierarchy is a mocked {@code EmployeeReportingRepository}.
 *
 * Cast of characters (employee numbers):
 *   RAISER 100 -> RM 200 -> HOD 300 -> (no manager: top of the chain)
 *   SUP_RAISER 110 (a Supervisor who raises) -> HOD 300
 *   OTHER_RM 210 -> OTHER_HOD 310      (a different team entirely)
 *   PROCUREMENT_USER 400, ADMIN_USER 500, PM_USER 600
 */
final class ApprovalFixtures {

    static final int RAISER = 100, SUP_RAISER = 110, RM = 200, OTHER_RM = 210,
            HOD = 300, OTHER_HOD = 310, PROCUREMENT_USER = 400, ADMIN_USER = 500, PM_USER = 600;

    private ApprovalFixtures() {
    }

    static Employee emp(int number) {
        Employee e = new Employee();
        e.setEmployeeNumber(number);
        return e;
    }

    static IndentStatus status(int id) {
        IndentStatus s = new IndentStatus();
        ReflectionTestUtils.setField(s, "id", id);
        return s;
    }

    /** An indent raised by {@code raiser} with the given S / A / F / P workflow columns. */
    static Indent indent(int raiser, int s, int a, int f, int p) {
        Indent i = new Indent();
        i.setIndentNumber("T-" + raiser + "-" + s + a + f + p);
        i.setEmployee(emp(raiser));
        i.setCreatedBy(emp(raiser));
        i.setStatus(status(s));
        i.setApprovedStatus(status(a));
        i.setFinalStatus(status(f));
        i.setProcurementStatus(status(p));
        return i;
    }

    static Indent atRmStage(int raiser) {
        return indent(raiser, 2, 1, 1, 1);
    }

    /** RM stage done by {@code rmStageApprover} (the RM, or the raiser for the Supervisor bypass). */
    static Indent atHodStage(int raiser, int rmStageApprover) {
        Indent i = indent(raiser, 2, 3, 1, 1);
        i.setApprovedBy(emp(rmStageApprover));
        return i;
    }

    static Indent atProcurementStage(int raiser, int rmStageApprover) {
        Indent i = indent(raiser, 3, 3, 4, 4);
        i.setApprovedBy(emp(rmStageApprover));
        return i;
    }

    static EmployeeReporting row(int subordinate, int supervisor) {
        EmployeeReporting r = new EmployeeReporting();
        r.setSubordinateEmployeeNumber(subordinate);
        r.setSupervisorEmployeeNumber(supervisor);
        r.setStatus(1);
        return r;
    }

    /** Wires the standard hierarchy into a mocked repository. */
    static void standardHierarchy(com.nslindia.procurezone.repository.EmployeeReportingRepository repo) {
        org.mockito.Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM)));
        org.mockito.Mockito.when(repo.findActiveSupervisorRows(SUP_RAISER)).thenReturn(List.of(row(SUP_RAISER, HOD)));
        org.mockito.Mockito.when(repo.findActiveSupervisorRows(RM)).thenReturn(List.of(row(RM, HOD)));
        org.mockito.Mockito.when(repo.findActiveSupervisorRows(OTHER_RM)).thenReturn(List.of(row(OTHER_RM, OTHER_HOD)));
        org.mockito.Mockito.when(repo.findActiveSupervisorRows(HOD)).thenReturn(List.of());
        // direct-report lists (used by the queue builders)
        org.mockito.Mockito.when(repo.findSubordinateNumbers(RM)).thenReturn(List.of(RAISER));
        org.mockito.Mockito.when(repo.findSubordinateNumbers(HOD)).thenReturn(List.of(RM, SUP_RAISER));
        org.mockito.Mockito.when(repo.findSubordinateNumbers(OTHER_RM)).thenReturn(List.of());
        org.mockito.Mockito.when(repo.findSubordinateNumbers(OTHER_HOD)).thenReturn(List.of(OTHER_RM));
    }

    static Set<String> roles(String... r) {
        return Set.of(r);
    }
}
