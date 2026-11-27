package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.IndentApprovalGuard.Stage;
import com.nslindia.procurezone.indent.dto.PendingApprovalResponse;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

import jakarta.persistence.EntityManager;

/**
 * Package A at the SERVICE level: every entry point refuses before it touches the indent, and the
 * approval queues are exactly the set the guard allows (the "list-versus-guard" consistency test).
 * Repositories are mocks; there is no database.
 */
class IndentApprovalServiceTest {

    private static final int OTHER_RAISER = 120;

    private IndentRepository indentRepository;
    private EmployeeRepository employeeRepository;
    private EmployeeReportingRepository reportingRepository;
    private IndentApprovalGuard guard;
    private IndentService service;

    /** The universe of indents the queue test slices. Key = indent id. */
    private final Map<Integer, Indent> universe = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        indentRepository = mock(IndentRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        reportingRepository = mock(EmployeeReportingRepository.class);
        standardHierarchy(reportingRepository);
        // a second, unrelated team: OTHER_RAISER -> OTHER_RM -> OTHER_HOD
        when(reportingRepository.findActiveSupervisorRows(OTHER_RAISER)).thenReturn(List.of(row(OTHER_RAISER, OTHER_RM)));
        when(reportingRepository.findSubordinateNumbers(OTHER_RM)).thenReturn(List.of(OTHER_RAISER));
        guard = new IndentApprovalGuard(reportingRepository);

        service = new IndentService(indentRepository, mock(IndentDetailRepository.class), employeeRepository,
                mock(AuditService.class), mock(ApprovalWorkflowRepository.class),
                mock(com.nslindia.procurezone.security.PlantSecurityService.class),
                mock(com.nslindia.procurezone.notification.service.EmailService.class),
                mock(com.nslindia.procurezone.masterdata.repository.SectionRepository.class),
                reportingRepository,
                mock(com.nslindia.procurezone.notification.service.WorkflowRecipientResolver.class),
                mock(com.nslindia.procurezone.report.service.PdfReportService.class),
                mock(com.nslindia.procurezone.repository.CompanyEmployeeRepository.class),
                mock(com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository.class),
                mock(IndentDetailQtyAuditRepository.class), guard);
        ReflectionTestUtils.setField(service, "entityManager", mock(EntityManager.class));

        // The repository "SQL", mirrored: same predicates as IndentRepository's queue queries.
        when(indentRepository.findRmQueueForEmployees(any())).thenAnswer(inv -> {
            List<Integer> emps = inv.getArgument(0);
            return universe.values().stream()
                    .filter(i -> id(i.getStatus()) == 2 && id(i.getApprovedStatus()) == 1
                            && emps.contains(i.getEmployee().getEmployeeNumber()))
                    .collect(Collectors.toList());
        });
        when(indentRepository.findHodQueueForApprovers(any())).thenAnswer(inv -> {
            List<Integer> approvers = inv.getArgument(0);
            return universe.values().stream()
                    .filter(i -> id(i.getApprovedStatus()) == 3 && id(i.getFinalStatus()) == 1
                            && (id(i.getStatus()) == 2 || id(i.getStatus()) == 3)
                            && i.getApprovedBy() != null && approvers.contains(i.getApprovedBy().getEmployeeNumber()))
                    .collect(Collectors.toList());
        });
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static int id(IndentStatus s) {
        return s.getId();
    }

    /** Signs in as {@code empNo} with the given roles and makes the employee lookup resolve. */
    private void signIn(int empNo, String... roles) {
        String email = "emp" + empNo + "@test.local";
        Employee e = emp(empNo);
        e.setEmail(email);
        when(employeeRepository.findByEmail(email)).thenReturn(java.util.Optional.of(e));
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, email, "Emp " + empNo, email,
                Set.of(roles), true, false, false, false, null, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.authorities()));
    }

    private static String email(int empNo) {
        return "emp" + empNo + "@test.local";
    }

    private Indent add(int indentId, Indent i) {
        ReflectionTestUtils.setField(i, "id", indentId);
        universe.put(indentId, i);
        when(indentRepository.findById(indentId)).thenReturn(java.util.Optional.of(i));
        return i;
    }

    private static void assertForbidden(Runnable r) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, r::run);
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    }

    // ================================================================== list versus guard

    @Test
    void approvalListsAreExactlyWhatTheGuardAllows() {
        add(1, atRmStage(RAISER));                                   // RM stage, team of RM
        add(2, atRmStage(OTHER_RAISER));                             // RM stage, other team
        add(3, atHodStage(RAISER, RM));                              // HOD stage, via RM
        add(4, atHodStage(SUP_RAISER, SUP_RAISER));                  // Supervisor bypass, HOD stage
        add(5, atHodStage(OTHER_RAISER, OTHER_RM));                  // HOD stage, other team
        add(6, indent(RAISER, 1, 1, 1, 1));                          // unsubmitted draft
        add(7, atProcurementStage(RAISER, RM));                      // already at Procurement
        add(8, indent(RAISER, 4, 4, 1, 1));                          // rejected
        add(9, indent(RAISER, 7, 3, 1, 1));                          // on hold at HOD stage

        record Actor(int emp, String[] roles) {
        }
        List<Actor> actors = List.of(
                new Actor(RM, new String[] { "SUPERVISOR" }),
                new Actor(RM, new String[] { "SUPERVISOR", "ADMIN" }),          // RM+ADMIN = RM only
                new Actor(HOD, new String[] { "DEPTHEAD" }),
                new Actor(HOD, new String[] { "DEPTHEAD", "ADMIN" }),           // HOD+ADMIN = HOD only
                new Actor(HOD, new String[] { "DEPTHEAD", "SUPERVISOR" }),      // both roles: both queues
                new Actor(OTHER_RM, new String[] { "SUPERVISOR" }),
                new Actor(OTHER_HOD, new String[] { "DEPTHEAD" }),
                new Actor(ADMIN_USER, new String[] { "ADMIN" }),
                new Actor(ADMIN_USER, new String[] { "SUPERADMIN" }),
                new Actor(PM_USER, new String[] { "PLANTMANAGER" }),
                new Actor(PROCUREMENT_USER, new String[] { "PROCUREMENT" }));

        for (Actor a : actors) {
            signIn(a.emp(), a.roles());
            Set<Integer> listed = service.getPendingApprovals(email(a.emp()), null).stream()
                    .map(PendingApprovalResponse::indentId).collect(Collectors.toSet());
            Set<String> roles = Set.of(a.roles());
            String who = a.emp() + " " + roles;
            for (Map.Entry<Integer, Indent> e : universe.entrySet()) {
                boolean guardAllows = guard.canActAtCurrentStage(e.getValue(), a.emp(), roles, Stage.RM, Stage.HOD);
                assertEquals(guardAllows, listed.contains(e.getKey()),
                        who + " / indent " + e.getKey() + ": list and guard must agree");
            }
        }

        // spot-check the concrete outcomes the business cares about
        signIn(RM, "SUPERVISOR", "ADMIN");
        assertEquals(Set.of(1), ids(service.getPendingApprovals(email(RM), null)));            // not the company-wide list
        signIn(HOD, "DEPTHEAD", "ADMIN");
        assertEquals(Set.of(3, 4), ids(service.getPendingApprovals(email(HOD), null)));
        signIn(ADMIN_USER, "ADMIN", "SUPERADMIN");
        assertTrue(service.getPendingApprovals(email(ADMIN_USER), null).isEmpty());
        signIn(PM_USER, "PLANTMANAGER");
        assertTrue(service.getPendingApprovals(email(PM_USER), null).isEmpty());
    }

    private static Set<Integer> ids(List<PendingApprovalResponse> l) {
        return l.stream().map(PendingApprovalResponse::indentId).collect(Collectors.toSet());
    }

    @Test
    void anUnsubmittedDraftNeverAppearsInTheRmQueue() {
        add(1, indent(RAISER, 1, 1, 1, 1));     // S=1, A=1: the old query listed these
        signIn(RM, "SUPERVISOR");
        assertTrue(service.getPendingL1Approvals(email(RM)).isEmpty());
    }

    @Test
    void anRmWithBadDataStillSeesTheIndentAndThenFailsLoudlyWhenActing() {
        // RAISER ended up with TWO active managers: the indent is listed for each, acting fails loudly.
        when(reportingRepository.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM), row(RAISER, OTHER_RM)));
        add(1, atRmStage(RAISER));
        signIn(RM, "SUPERVISOR");
        assertEquals(Set.of(1), ids(service.getPendingApprovals(email(RM), null)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.l1Approve(1, new com.nslindia.procurezone.indent.dto.L1ApprovalRequest(null, null), email(RM)));
        assertTrue(e.getMessage().startsWith("Reporting-data error:"), e.getMessage());
    }

    // ================================================================== entry points refuse before side effects

    @Test
    void adminOnlyCannotUseAnyApprovalEntryPoint() {
        add(1, atRmStage(RAISER));
        add(2, atHodStage(RAISER, RM));
        add(3, atProcurementStage(RAISER, RM));
        signIn(ADMIN_USER, "ADMIN", "SUPERADMIN");
        String me = email(ADMIN_USER);
        var l1 = new com.nslindia.procurezone.indent.dto.L1ApprovalRequest(null, null);
        var l2 = new com.nslindia.procurezone.indent.dto.L2ApprovalRequest(null, null);

        assertForbidden(() -> service.l1Approve(1, l1, me));
        assertForbidden(() -> service.l1Reject(1, me, "no"));
        assertForbidden(() -> service.l2Approve(2, l2, me));
        assertForbidden(() -> service.l2Reject(2, me, "no"));
        assertForbidden(() -> service.approveIndent(1, me, null));
        assertForbidden(() -> service.approveIndent(2, me, null));
        assertForbidden(() -> service.approveIndent(3, me, null));
        assertForbidden(() -> service.rejectIndent(1, me, "no"));
        assertForbidden(() -> service.rejectIndent(2, me, "no"));
        assertForbidden(() -> service.rejectIndent(3, me, "no"));
        assertForbidden(() -> service.requestInfo(1, me, "why"));
        assertForbidden(() -> service.updateProcurementStatus(3, me, 5, null, null, null));

        verify(indentRepository, never()).save(any());   // nothing was written
    }

    @Test
    void rmCannotApproveOrRejectAnIndentWaitingForTheHod() {
        add(2, atHodStage(RAISER, RM));
        signIn(RM, "SUPERVISOR");
        var l1 = new com.nslindia.procurezone.indent.dto.L1ApprovalRequest(null, null);
        // explicit RM-stage endpoints: wrong stage
        assertThrows(IllegalStateException.class, () -> service.l1Approve(2, l1, email(RM)));
        assertThrows(IllegalStateException.class, () -> service.l1Reject(2, email(RM), "no"));
        // smart route and reject: the RM lacks authority at the HOD stage
        assertForbidden(() -> service.approveIndent(2, email(RM), null));
        assertForbidden(() -> service.rejectIndent(2, email(RM), "no"));
        verify(indentRepository, never()).save(any());
    }

    @Test
    void hodOutsideTheChainCannotApproveEvenViaDirectEndpoint() {
        add(2, atHodStage(RAISER, RM));
        signIn(OTHER_HOD, "DEPTHEAD");
        var l2 = new com.nslindia.procurezone.indent.dto.L2ApprovalRequest(null, null);
        assertForbidden(() -> service.l2Approve(2, l2, email(OTHER_HOD)));
        assertForbidden(() -> service.l2Reject(2, email(OTHER_HOD), "no"));
        assertForbidden(() -> service.approveIndent(2, email(OTHER_HOD), null));
        verify(indentRepository, never()).save(any());
    }

    @Test
    void raiserCannotApproveOwnIndentThroughAnyEntryPoint() {
        add(1, atRmStage(RAISER));
        add(2, atHodStage(RAISER, RM));
        signIn(RAISER, "SUPERVISOR", "DEPTHEAD", "ADMIN");
        var l1 = new com.nslindia.procurezone.indent.dto.L1ApprovalRequest(null, null);
        var l2 = new com.nslindia.procurezone.indent.dto.L2ApprovalRequest(null, null);
        assertForbidden(() -> service.l1Approve(1, l1, email(RAISER)));
        assertForbidden(() -> service.l2Approve(2, l2, email(RAISER)));
        assertForbidden(() -> service.approveIndent(1, email(RAISER), null));
        assertForbidden(() -> service.approveIndent(2, email(RAISER), null));
        assertForbidden(() -> service.rejectIndent(2, email(RAISER), "no"));
        verify(indentRepository, never()).save(any());
    }

    @Test
    void supervisorCannotPushAProcurementStageIndent() {
        add(3, atProcurementStage(RAISER, RM));
        signIn(RM, "SUPERVISOR");
        var l1 = new com.nslindia.procurezone.indent.dto.L1ApprovalRequest(null, null);
        var l2 = new com.nslindia.procurezone.indent.dto.L2ApprovalRequest(null, null);
        assertThrows(IllegalStateException.class, () -> service.l1Approve(3, l1, email(RM)));
        assertThrows(IllegalStateException.class, () -> service.l2Approve(3, l2, email(RM)));
        assertForbidden(() -> service.approveIndent(3, email(RM), null));
        assertForbidden(() -> service.rejectIndent(3, email(RM), "no"));
        assertForbidden(() -> service.updateProcurementStatus(3, email(RM), 5, null, null, null));
        verify(indentRepository, never()).save(any());
    }

    @Test
    void procurementHasNoApproveStepButMayNotBeBypassedEither() {
        add(3, atProcurementStage(RAISER, RM));
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.approveIndent(3, email(PROCUREMENT_USER), null));
        assertTrue(e.getMessage().contains("Procurement Update"), e.getMessage());
    }

    @Test
    void plantManagerHasNoApprovalPowerThroughAnyEntryPoint() {
        add(1, atRmStage(RAISER));
        add(2, atHodStage(RAISER, RM));
        add(3, atProcurementStage(RAISER, RM));
        signIn(PM_USER, "PLANTMANAGER");
        String me = email(PM_USER);
        assertForbidden(() -> service.approveIndent(1, me, null));
        assertForbidden(() -> service.approveIndent(2, me, null));
        assertForbidden(() -> service.approveIndent(3, me, null));
        assertForbidden(() -> service.rejectIndent(2, me, "no"));
        assertForbidden(() -> service.updateProcurementStatus(3, me, 5, null, null, null));
        verify(indentRepository, never()).save(any());
    }

    @Test
    void rejectedIndentCannotReceiveProcurementUpdates() {
        add(8, indent(RAISER, 4, 3, 4, 4));     // S=4 rejected/cancelled after reaching procurement
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        assertThrows(IllegalStateException.class,
                () -> service.updateProcurementStatus(8, email(PROCUREMENT_USER), 5, null, null, null));
        verify(indentRepository, never()).save(any());
    }

    // ================================================================== submit

    @Test
    void supervisorCannotSubmitSomeoneElsesDraft() {
        Indent draft = add(1, indent(RAISER, 1, 1, 1, 1));
        signIn(RM, "SUPERVISOR");       // the Supervisor bypass must not be triggerable for another person's draft
        assertForbidden(() -> service.submitIndent(1, email(RM)));
        assertEquals(1, draft.getStatus().getId());   // untouched
        verify(indentRepository, never()).save(any());
    }

    @Test
    void indentRaisedForSomeoneElseCannotBeSubmittedByItsCreator() {
        Indent draft = indent(RAISER, 1, 1, 1, 1);
        draft.setCreatedBy(emp(SUP_RAISER));        // created by a Supervisor on behalf of RAISER
        add(1, draft);
        signIn(SUP_RAISER, "SUPERVISOR");
        assertForbidden(() -> service.submitIndent(1, email(SUP_RAISER)));
        verify(indentRepository, never()).save(any());
    }

    // ================================================================== caller-specific UI flags

    @Test
    void indentResponseCarriesTheStageAndTheCallersActionFlags() {
        add(1, atRmStage(RAISER));
        add(2, atHodStage(RAISER, RM));
        add(3, atProcurementStage(RAISER, RM));

        UserPrincipal rm = principal(RM, "SUPERVISOR", "ADMIN");
        assertEquals("RM", service.getIndentById(1, rm).workflowStage());
        assertTrue(service.getIndentById(1, rm).canApprove());
        assertTrue(service.getIndentById(1, rm).canReject());
        assertFalse(service.getIndentById(2, rm).canApprove());      // waiting for the HOD, RM is done

        UserPrincipal admin = principal(ADMIN_USER, "ADMIN", "SUPERADMIN");
        for (int id : new int[] { 1, 2, 3 }) {
            assertFalse(service.getIndentById(id, admin).canApprove());
            assertFalse(service.getIndentById(id, admin).canReject());
        }

        UserPrincipal hod = principal(HOD, "DEPTHEAD");
        assertEquals("HOD", service.getIndentById(2, hod).workflowStage());
        assertTrue(service.getIndentById(2, hod).canApprove());

        UserPrincipal proc = principal(PROCUREMENT_USER, "PROCUREMENT");
        assertEquals("PROCUREMENT", service.getIndentById(3, proc).workflowStage());
        assertFalse(service.getIndentById(3, proc).canApprove());   // no approve step ...
        assertTrue(service.getIndentById(3, proc).canReject());     // ... but may reject at its stage
    }

    private static UserPrincipal principal(int empNo, String... roles) {
        return new UserPrincipal(1L, empNo, "E" + empNo, email(empNo), "Emp " + empNo, email(empNo),
                Set.of(roles), true, false, false, false, null, null, List.of());
    }
}
