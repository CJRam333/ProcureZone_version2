package com.nslindia.procurezone.issuenote;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import org.mockito.Mockito;

import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;

/**
 * Shared builders for the Package B issue-note tests. No database: entities are plain objects and the
 * reporting hierarchy is a mocked {@code EmployeeReportingRepository}.
 *
 * Cast (employee numbers):
 *   RAISER 100 -> RM 200 -> HOD 300 (top)         SUP_RAISER 110 -> HOD 300
 *   OTHER_RM 210 -> OTHER_HOD 310                 STORES 400, ADMIN_USER 500, PM_USER 600
 */
final class IssueNoteFixtures {

    static final int RAISER = 100, SUP_RAISER = 110, RM = 200, OTHER_RM = 210,
            HOD = 300, OTHER_HOD = 310, STORES = 400, ADMIN_USER = 500, PM_USER = 600;

    private IssueNoteFixtures() {
    }

    static Set<String> roles(String... r) {
        return Set.of(r);
    }

    /** A note raised by {@code raiser} with the given status / approvedStatus / storesByStatus. */
    static IssueNote note(int raiser, int status, Integer approved, Integer stores) {
        IssueNote n = IssueNote.builder()
                .id(raiser * 100 + status)
                .issueNoteNumber("IN-" + raiser + "-" + status + "-" + approved + "-" + stores)
                .createdBy(raiser)
                .status(status)
                .approvedStatus(approved)
                .storesByStatus(stores)
                .supervisorBypass(false)
                .build();
        IssueNoteDetails d = IssueNoteDetails.builder()
                .id(1).materialId(7).quantity(BigDecimal.valueOf(3)).status(1).build();
        n.addDetail(d);
        return n;
    }

    static IssueNote draft(int raiser) {
        return note(raiser, 1, 1, 1);
    }

    static IssueNote atRm(int raiser) {
        return note(raiser, 2, 1, 1);
    }

    static IssueNote atStores(int raiser) {
        return note(raiser, 3, 3, 1);
    }

    static IssueNote issued(int raiser) {
        return note(raiser, 8, 3, 11);
    }

    static EmployeeReporting row(int subordinate, int supervisor) {
        EmployeeReporting r = new EmployeeReporting();
        r.setSubordinateEmployeeNumber(subordinate);
        r.setSupervisorEmployeeNumber(supervisor);
        r.setStatus(1);
        return r;
    }

    static void standardHierarchy(EmployeeReportingRepository repo) {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM)));
        Mockito.when(repo.findActiveSupervisorRows(SUP_RAISER)).thenReturn(List.of(row(SUP_RAISER, HOD)));
        Mockito.when(repo.findActiveSupervisorRows(RM)).thenReturn(List.of(row(RM, HOD)));
        Mockito.when(repo.findActiveSupervisorRows(OTHER_RM)).thenReturn(List.of(row(OTHER_RM, OTHER_HOD)));
        Mockito.when(repo.findActiveSupervisorRows(HOD)).thenReturn(List.of());
        Mockito.when(repo.findSubordinateNumbers(RM)).thenReturn(List.of(RAISER));
        Mockito.when(repo.findSubordinateNumbers(HOD)).thenReturn(List.of(RM, SUP_RAISER));
        Mockito.when(repo.findSubordinateNumbers(OTHER_RM)).thenReturn(List.of());
    }
}
