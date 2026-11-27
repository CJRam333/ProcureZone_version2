package com.nslindia.procurezone.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.dashboard.dto.PendingWork.Item;
import com.nslindia.procurezone.dashboard.dto.PendingWork.ListResult;
import com.nslindia.procurezone.dashboard.dto.PendingWork.Summary;
import com.nslindia.procurezone.dashboard.dto.PendingWork.Tile;
import com.nslindia.procurezone.dashboard.service.PendingWorkService;
import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.Indent;
import com.nslindia.procurezone.indent.IndentRepository;
import com.nslindia.procurezone.indent.IndentService;
import com.nslindia.procurezone.indent.IndentStatus;
import com.nslindia.procurezone.indent.dto.PendingApprovalResponse;
import com.nslindia.procurezone.issuenote.IssueNote;
import com.nslindia.procurezone.issuenote.IssueNoteRepository;
import com.nslindia.procurezone.issuenote.IssueNoteService;
import com.nslindia.procurezone.issuenote.dto.IssueNoteSummaryResponse;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

/**
 * D13: the dashboard shows pending work only, per role, and every tile's number equals the list behind it.
 * No database: the repositories are mocks, the stage rules are the real guards' {@code stageOf}.
 *
 * Cast (employee numbers): RAISER 100 -> RM 200 -> HOD 300 (top). SUP 110 (a Supervisor who raises) -> HOD 300.
 * PROC 400 (Procurement + Stores), STORES 410 (ISSUECONFIRM), ADMIN 500.
 */
class PendingWorkServiceTest {

    static final int RAISER = 100, SUP = 110, RM = 200, HOD = 300, PROC = 400, STORES = 410, ADMIN = 500, NOBODY = 999;

    IndentService indentService = mock(IndentService.class);
    IssueNoteService issueNoteService = mock(IssueNoteService.class);
    IndentRepository indentRepository = mock(IndentRepository.class);
    IssueNoteRepository issueNoteRepository = mock(IssueNoteRepository.class);
    EmployeeRepository employeeRepository = mock(EmployeeRepository.class);
    EmployeeReportingRepository reportingRepository = mock(EmployeeReportingRepository.class);
    PendingWorkService service;

    @BeforeEach
    void setUp() {
        service = new PendingWorkService(indentService, issueNoteService, indentRepository, issueNoteRepository,
                employeeRepository, reportingRepository);

        // names
        for (int n : new int[] { RAISER, SUP, RM, HOD, PROC, STORES, ADMIN }) {
            Employee e = emp(n);
            ReflectionTestUtils.setField(e, "fullName", "Name" + n);
            when(employeeRepository.findById(n)).thenReturn(Optional.of(e));
        }
        // hierarchy: RAISER -> RM -> HOD ; SUP -> HOD ; HOD has none
        when(reportingRepository.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM)));
        when(reportingRepository.findActiveSupervisorRows(RM)).thenReturn(List.of(row(RM, HOD)));
        when(reportingRepository.findActiveSupervisorRows(SUP)).thenReturn(List.of(row(SUP, HOD)));
        when(reportingRepository.findActiveSupervisorRows(HOD)).thenReturn(List.of());

        // indents: one of everything, so what is NOT counted is proven too
        when(indentRepository.findDashboardCandidates()).thenReturn(List.of(
                indent(1, RAISER, 1, 1, 1, 1, null),     // draft                       -> never pending
                indent(2, RAISER, 2, 1, 1, 1, null),     // RM stage
                indent(3, RAISER, 2, 3, 1, 1, RM),       // HOD stage (RM approved)
                indent(4, RAISER, 3, 3, 4, 4, RM),       // Procurement, pending
                indent(5, RAISER, 3, 3, 4, 7, RM),       // PO released = finished      -> not pending
                indent(6, RAISER, 3, 3, 4, 9, RM),       // cash buy = finished         -> not pending
                indent(7, RAISER, 4, 4, 1, 1, null),     // rejected/cancelled          -> not pending
                indent(8, RAISER, 0, 3, 4, 4, RM),       // soft-deleted                -> not pending
                indent(9, SUP, 2, 3, 1, 1, SUP),         // Supervisor bypass: HOD stage
                indent(10, PROC, 3, 3, 4, 4, RM),        // raised BY the procurement user
                indent(11, RAISER, 3, 3, 4, 8, RM)));    // procurement, On Hold: still with Procurement

        when(issueNoteRepository.findDashboardCandidates()).thenReturn(List.of(
                note(1, RAISER, 1, null, null),          // draft
                note(2, RAISER, 2, 1, null),             // RM stage
                note(3, RAISER, 3, 3, 1),                // Stores stage
                note(4, RAISER, 8, 3, 1),                // issued
                note(5, RAISER, 5, 2, null),             // rejected by RM
                note(6, PROC, 3, 3, 1)));                // Stores stage, raised by the stores/procurement user

        // the reused approval queues (the same methods the approval pages call)
        when(indentService.getPendingL1Approvals(anyString())).thenReturn(List.of(
                pending(2, "T-2", "Name" + RAISER)));
        when(indentService.getPendingL2Approvals(anyString())).thenReturn(List.of(
                pending(3, "T-3", "Name" + RAISER), pending(9, "T-9", "Name" + SUP)));
        when(issueNoteService.getPendingRmApproval(eq(0), anyInt(), anyInt())).thenReturn(new PageImpl<>(List.of(
                summary(2, "N-2", RAISER))));
        when(issueNoteService.getPendingIssue(eq(0), anyInt(), anyInt())).thenReturn(new PageImpl<>(List.of(
                summary(3, "N-3", RAISER))));
    }

    // ---- what each role sees -----------------------------------------------------------------------------

    @Test
    void aPlainUserSeesOnlyTheirOwnInFlightDocuments() {
        Summary s = service.summary(principal(RAISER, "USER"));
        assertEquals(List.of("mine"), keys(s));
        // own in-flight: indents 2 (RM), 3 (HOD), 4 (Procurement), 11 (Procurement, on hold) + notes 2 (RM), 3 (Stores) = 6.
        // NOT counted: draft, PO released, cash buy, rejected, soft-deleted, issued, rejected note.
        assertEquals(6, count(s, "mine"));
    }

    @Test
    void myDocumentsShowWhoHoldsEach() {
        ListResult r = service.list(principal(RAISER, "USER"), "mine");
        Map<String, String> held = r.items().stream().collect(Collectors.toMap(
                i -> i.type() + ":" + i.number(), Item::heldBy));
        assertEquals("Name" + RM, held.get("INDENT:T-100-2111"), "RM stage -> my reporting manager");
        assertEquals("Name" + HOD, held.get("INDENT:T-100-2311"), "HOD stage -> the HOD above the RM who approved");
        assertEquals("Procurement", held.get("INDENT:T-100-3344"));
        assertEquals("Stores", held.get("ISSUE_NOTE:N-3"));
        assertEquals("Name" + RM, held.get("ISSUE_NOTE:N-2"));
        assertTrue(r.items().stream().noneMatch(i -> i.heldBy() == null || i.heldBy().isBlank()), "never blank");
    }

    @Test
    void aMissingOrBrokenReportingLineIsShownNotHidden() {
        when(reportingRepository.findActiveSupervisorRows(RAISER)).thenReturn(List.of());
        ListResult none = service.list(principal(RAISER, "USER"), "mine");
        assertTrue(none.items().stream().anyMatch(i -> "Reporting manager not set".equals(i.heldBy())));

        when(reportingRepository.findActiveSupervisorRows(RAISER))
                .thenReturn(List.of(row(RAISER, RM), row(RAISER, HOD)));
        ListResult two = service.list(principal(RAISER, "USER"), "mine");
        assertTrue(two.items().stream().anyMatch(i -> i.heldBy().startsWith("Several reporting managers")));
    }

    @Test
    void anRmSeesWhatIsWaitingForThemFromTheApprovalQueues() {
        Summary s = service.summary(principal(RM, "USER", "SUPERVISOR"));
        assertEquals(List.of("rm-indents", "rm-issue-notes", "mine"), keys(s));
        assertEquals(1, count(s, "rm-indents"));
        assertEquals(1, count(s, "rm-issue-notes"));
        assertEquals(0, count(s, "mine"), "the RM has nothing of their own in flight");
    }

    @Test
    void aHodSeesTheHodQueueOnly() {
        Summary s = service.summary(principal(HOD, "USER", "DEPTHEAD"));
        assertEquals(List.of("hod-indents", "mine"), keys(s));
        assertEquals(2, count(s, "hod-indents"));
    }

    @Test
    void procurementSeesIndentsAtTheProcurementStageThatAreNotFinishedAndNotTheirOwn() {
        Summary s = service.summary(principal(PROC, "PROCUREMENT"));
        assertEquals(List.of("procurement-indents", "stores-issue-notes", "mine"), keys(s));
        // indents 4, 11 (hold) are with Procurement; 10 is the procurement user's own (cannot act on it); 5/6 finished; 8 deleted
        assertEquals(2, count(s, "procurement-indents"));
        ListResult r = service.list(principal(PROC, "PROCUREMENT"), "procurement-indents");
        assertEquals(Set.of("T-100-3344", "T-100-3348"), r.items().stream().map(Item::number).collect(Collectors.toSet()));
    }

    @Test
    void storesSeesIssueNotesReadyToIssue() {
        Summary s = service.summary(principal(STORES, "ISSUECONFIRM"));
        assertEquals(List.of("stores-issue-notes", "mine"), keys(s));
        assertEquals(1, count(s, "stores-issue-notes"));
    }

    @Test
    void adminGetsSystemWideMonitoringCountsThatAreNotClickable() {
        Summary s = service.summary(principal(ADMIN, "ADMIN"));
        assertEquals(List.of("mine", "admin-rm-indents", "admin-hod-indents", "admin-procurement-indents",
                "admin-rm-issue-notes", "admin-stores-issue-notes"), keys(s));
        assertEquals(1, count(s, "admin-rm-indents"));                       // indent 2
        assertEquals(2, count(s, "admin-hod-indents"));                      // indents 3, 9
        assertEquals(3, count(s, "admin-procurement-indents"));              // indents 4, 10, 11 (system-wide, incl. PROC's own)
        assertEquals(1, count(s, "admin-rm-issue-notes"));                   // note 2
        assertEquals(2, count(s, "admin-stores-issue-notes"));               // notes 3, 6
        for (Tile t : s.tiles()) {
            assertEquals(!t.key().startsWith("admin-"), t.clickable(), t.key());
        }
        // monitoring only: no list, so no link into an action
        assertThrows(ResponseStatusException.class, () -> service.list(principal(ADMIN, "ADMIN"), "admin-rm-indents"));
    }

    @Test
    void anAdminOnlyUserHasNoApprovalTilesOfTheirOwn() {
        List<String> k = keys(service.summary(principal(ADMIN, "ADMIN")));
        assertFalse(k.contains("rm-indents") || k.contains("hod-indents") || k.contains("procurement-indents")
                || k.contains("stores-issue-notes") || k.contains("rm-issue-notes"));
    }

    // ---- the consistency rule ------------------------------------------------------------------------------

    @Test
    void everyTileCountEqualsItsListForEveryRole() {
        UserPrincipal[] callers = {
                principal(RAISER, "USER"), principal(RM, "USER", "SUPERVISOR"), principal(HOD, "USER", "DEPTHEAD"),
                principal(PROC, "PROCUREMENT"), principal(STORES, "ISSUECONFIRM"), principal(SUP, "SUPERVISOR", "USER"),
                principal(RM, "SUPERVISOR", "DEPTHEAD", "PROCUREMENT", "ISSUECONFIRM") };
        for (UserPrincipal caller : callers) {
            Summary s = service.summary(caller);
            for (Tile t : s.tiles()) {
                if (!t.clickable()) {
                    continue;
                }
                ListResult list = service.list(caller, t.key());
                assertEquals(t.count(), list.items().size(), "tile " + t.key() + " for emp " + caller.employeeNumber());
                assertEquals(t.count(), list.tile().count());
            }
        }
    }

    @Test
    void theTilesReuseTheApprovalQueuesSoTheyEqualTheApprovalPages() {
        UserPrincipal rm = principal(RM, "SUPERVISOR");
        assertEquals(indentService.getPendingL1Approvals("x").size(), count(service.summary(rm), "rm-indents"));
        UserPrincipal hod = principal(HOD, "DEPTHEAD");
        assertEquals(indentService.getPendingL2Approvals("x").size(), count(service.summary(hod), "hod-indents"));
    }

    @Test
    void nothingThatIsNotPendingIsEverListed() {
        Set<String> notPending = Set.of("T-100-1111", "T-100-3347", "T-100-3349", "T-100-4411", "T-100-0344");
        for (UserPrincipal c : new UserPrincipal[] { principal(RAISER, "USER"), principal(PROC, "PROCUREMENT"),
                principal(ADMIN, "ADMIN") }) {
            for (Tile t : service.summary(c).tiles()) {
                if (!t.clickable()) {
                    continue;
                }
                for (Item i : service.list(c, t.key()).items()) {
                    assertFalse(notPending.contains(i.number()), t.key() + " must not list " + i.number());
                    assertFalse(i.type().equals("ISSUE_NOTE") && (i.number().equals("N-1") || i.number().equals("N-4")
                            || i.number().equals("N-5")), t.key() + " must not list " + i.number());
                }
            }
        }
    }

    // ---- access ------------------------------------------------------------------------------------------------

    @Test
    void aTileThatIsNotYoursIsNotFound() {
        assertThrows(ResponseStatusException.class, () -> service.list(principal(RAISER, "USER"), "hod-indents"));
        assertThrows(ResponseStatusException.class, () -> service.list(principal(RAISER, "USER"), "no-such-tile"));
        assertThrows(ResponseStatusException.class, () -> service.list(principal(RAISER, "USER"), null));
    }

    @Test
    void anAccountWithoutAnEmployeeRecordGetsNoTiles() {
        UserPrincipal p = new UserPrincipal(1L, null, "E", "x@test.local", "X", "x@test.local",
                Set.of("USER"), true, false, false, false, null, null, List.of());
        assertTrue(service.summary(p).tiles().isEmpty());
    }

    @Test
    void everyTileHasALabelInPlainWords() {
        Summary all = service.summary(principal(RM, "SUPERVISOR", "DEPTHEAD", "PROCUREMENT", "ISSUECONFIRM", "ADMIN"));
        assertEquals(11, all.tiles().size(), "mine + 4 action tiles + 5 admin tiles + hod... one of each key");
        for (Tile t : all.tiles()) {
            assertTrue(t.label() != null && !t.label().isBlank(), t.key());
        }
    }

    // ---- builders ------------------------------------------------------------------------------------------------

    static List<String> keys(Summary s) {
        return s.tiles().stream().map(Tile::key).toList();
    }

    static long count(Summary s, String key) {
        return s.tiles().stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow().count();
    }

    static UserPrincipal principal(int emp, String... roles) {
        return new UserPrincipal(1L, emp, "E" + emp, "emp" + emp + "@test.local", "Emp " + emp, "emp" + emp + "@test.local",
                Set.of(roles), true, false, false, false, null, null, List.of());
    }

    static Employee emp(int n) {
        Employee e = new Employee();
        e.setEmployeeNumber(n);
        return e;
    }

    static IndentStatus status(int id) {
        IndentStatus s = BeanUtils.instantiateClass(IndentStatus.class);
        ReflectionTestUtils.setField(s, "id", id);
        return s;
    }

    static EmployeeReporting row(int sub, int sup) {
        EmployeeReporting r = new EmployeeReporting();
        r.setSubordinateEmployeeNumber(sub);
        r.setSupervisorEmployeeNumber(sup);
        r.setStatus(1);
        return r;
    }

    /** Number is T-&lt;raiser&gt;-&lt;S&gt;&lt;A&gt;&lt;F&gt;&lt;P&gt; so each case is identifiable in a failure message. */
    static Indent indent(int id, int raiser, int s, int a, int f, int p, Integer rmStageApprover) {
        Indent i = BeanUtils.instantiateClass(Indent.class);
        ReflectionTestUtils.setField(i, "id", id);
        i.setIndentNumber("T-" + raiser + "-" + s + a + f + p);
        i.setEmployee(emp(raiser));
        i.setCreatedBy(emp(raiser));
        i.setStatus(status(s));
        i.setApprovedStatus(status(a));
        i.setFinalStatus(status(f));
        i.setProcurementStatus(status(p));
        i.setIndentDate(LocalDateTime.of(2026, 11, 1, 9, 0).plusHours(id));
        if (rmStageApprover != null) {
            i.setApprovedBy(emp(rmStageApprover));
        }
        return i;
    }

    static IssueNote note(int id, int creator, int status, Integer approved, Integer stores) {
        IssueNote n = new IssueNote();
        n.setId(id);
        n.setIssueNoteNumber("N-" + id);
        n.setCreatedBy(creator);
        n.setStatus(status);
        n.setApprovedStatus(approved);
        n.setStoresByStatus(stores);
        n.setIssueDate(LocalDateTime.of(2026, 11, 2, 9, 0).plusHours(id));
        return n;
    }

    static PendingApprovalResponse pending(int id, String number, String raiser) {
        return new PendingApprovalResponse(id, number, LocalDateTime.of(2026, 11, 1, 9, 0), "Co", "Dept", raiser,
                null, "Pending", 1, null);
    }

    static IssueNoteSummaryResponse summary(int id, String number, int creator) {
        return new IssueNoteSummaryResponse(id, number, LocalDateTime.of(2026, 11, 2, 9, 0), 1, null, creator,
                "Name" + creator, 2, "Pending", 1, null, null, 1, null, List.of());
    }
}
