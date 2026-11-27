package com.nslindia.procurezone.issuenote;

import static com.nslindia.procurezone.issuenote.IssueNoteFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.IndentApprovalGuard;
import com.nslindia.procurezone.issuenote.dto.ApproveIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.CreateIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.IssueGoodsRequest;
import com.nslindia.procurezone.issuenote.dto.IssueNoteResponse;
import com.nslindia.procurezone.issuenote.dto.RejectIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.ReturnIssueNoteRequest;
import com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository;
import com.nslindia.procurezone.repository.CompanyEmployeeRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

/**
 * Package B at the SERVICE level: routing at create, UOM no longer collected or stored, every entry point
 * refuses before it touches the note, the return no longer changes stock, and the queues are scoped.
 * Repositories are mocks; there is no database.
 */
class IssueNoteServiceTest {

    private IssueNoteRepository issueNoteRepository;
    private EmployeeRepository employeeRepository;
    private EmployeeReportingRepository reportingRepository;
    private CompanyPlantMaterialMapRepository stockMap;
    private IssueNoteService service;

    @BeforeEach
    void setUp() {
        issueNoteRepository = mock(IssueNoteRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        reportingRepository = mock(EmployeeReportingRepository.class);
        stockMap = mock(CompanyPlantMaterialMapRepository.class);
        standardHierarchy(reportingRepository);

        when(issueNoteRepository.findLatestIssueNoteNumbers(any())).thenReturn(List.of("1100202000900"));
        when(issueNoteRepository.save(any(IssueNote.class))).thenAnswer(inv -> inv.getArgument(0));
        when(stockMap.sumQuantityByMaterial(anyInt())).thenReturn(Optional.of(BigDecimal.valueOf(100)));

        service = new IssueNoteService(issueNoteRepository, mock(AuditService.class),
                mock(com.nslindia.procurezone.notification.service.EmailService.class),
                mock(com.nslindia.procurezone.notification.service.WorkflowRecipientResolver.class),
                employeeRepository, reportingRepository, mock(CompanyEmployeeRepository.class), stockMap,
                mock(com.nslindia.procurezone.masterdata.repository.CompanyRepository.class),
                mock(com.nslindia.procurezone.masterdata.repository.DepartmentRepository.class),
                mock(com.nslindia.procurezone.masterdata.repository.SectionRepository.class),
                mock(com.nslindia.procurezone.masterdata.PlantRepository.class),
                mock(com.nslindia.procurezone.masterdata.repository.MaterialRepository.class),
                new IssueNoteApprovalGuard(new IndentApprovalGuard(reportingRepository)),
                mock(IssueNoteDetailQtyAuditRepository.class));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void signIn(int empNo, String... roles) {
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, "emp" + empNo, "Emp " + empNo,
                "emp" + empNo + "@test.local", Set.of(roles), true, false, false, false, null, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.authorities()));
    }

    private static UserPrincipal principal(int empNo, String... roles) {
        return new UserPrincipal(1L, empNo, "E" + empNo, "emp" + empNo, "Emp " + empNo,
                "emp" + empNo + "@test.local", Set.of(roles), true, false, false, false, null, null, List.of());
    }

    private IssueNote store(IssueNote n) {
        when(issueNoteRepository.findById(n.getId())).thenReturn(Optional.of(n));
        return n;
    }

    private static void assertForbidden(Runnable r) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, r::run);
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    }

    private static CreateIssueNoteRequest request() {
        // NOTE: there is no UOM anywhere on the request, which is the point of Package B.
        return new CreateIssueNoteRequest(null, null, null, null, null, "test", "c",
                List.of(new CreateIssueNoteRequest.IssueNoteLineItem(7, null, BigDecimal.valueOf(5), null, "p", null)));
    }

    private IssueNote created() {
        ArgumentCaptor<IssueNote> cap = ArgumentCaptor.forClass(IssueNote.class);
        verify(issueNoteRepository, times(2)).save(cap.capture());
        return cap.getAllValues().get(1);
    }

    // ================================================================== routing at create

    @Test
    void aSupervisorsOwnNoteGoesStraightToStores() {
        signIn(SUP_RAISER, "SUPERVISOR");
        service.createIssueNote(request(), SUP_RAISER);
        IssueNote n = created();
        assertEquals(3, n.getStatus());
        assertEquals(3, n.getApprovedStatus());
        assertEquals(1, n.getStoresByStatus());
        assertTrue(n.getSupervisorBypass());
        assertEquals(IssueNoteApprovalGuard.Stage.STORES, IssueNoteApprovalGuard.stageOf(n));
    }

    @Test
    void anHodsOwnNoteGoesStraightToStores() {
        signIn(HOD, "DEPTHEAD");
        service.createIssueNote(request(), HOD);
        IssueNote n = created();
        assertEquals(3, n.getStatus());
        assertEquals(3, n.getApprovedStatus());
        assertEquals(IssueNoteApprovalGuard.Stage.STORES, IssueNoteApprovalGuard.stageOf(n));
    }

    @Test
    void aNormalUsersNoteIsADraftForTheirOwnRm() {
        signIn(RAISER, "USER");
        service.createIssueNote(request(), RAISER);
        IssueNote n = created();
        assertEquals(1, n.getStatus());
        assertEquals(1, n.getApprovedStatus());
        assertFalse(n.getSupervisorBypass());
        assertEquals(IssueNoteApprovalGuard.Stage.DRAFT, IssueNoteApprovalGuard.stageOf(n));
    }

    @Test
    void adminRoleNeverCreatesABypass() {
        signIn(RAISER, "USER", "ADMIN");     // an admin who is also a normal user is just a normal user
        service.createIssueNote(request(), RAISER);
        IssueNote n = created();
        assertEquals(1, n.getStatus());
        assertFalse(n.getSupervisorBypass());
    }

    @Test
    void theUnitOfMeasureIsNeitherRequiredNorStored() {
        signIn(RAISER, "USER");
        service.createIssueNote(request(), RAISER);          // request() carries no UOM and is accepted
        IssueNote n = created();
        assertEquals(1, n.getDetails().size());
        assertNull(n.getDetails().get(0).getUnitOfMeasureId());
    }

    // ================================================================== submit (creator-only, RM must resolve)

    @Test
    void onlyTheCreatorSubmits() {
        store(draft(RAISER));
        int id = draft(RAISER).getId();
        assertForbidden(() -> service.submitForApproval(id, RM));
        assertForbidden(() -> service.submitForApproval(id, ADMIN_USER));
        verify(issueNoteRepository, never()).save(any());
    }

    @Test
    void creatorSubmitsToTheirRm() {
        IssueNote d = store(draft(RAISER));
        service.submitForApproval(d.getId(), RAISER);
        assertEquals(2, d.getStatus());
        assertEquals(IssueNoteApprovalGuard.Stage.RM, IssueNoteApprovalGuard.stageOf(d));
    }

    @Test
    void submitFailsLoudlyWhenTheRaiserHasNoValidRm() {
        IssueNote d = store(draft(RAISER));
        when(reportingRepository.findActiveSupervisorRows(RAISER)).thenReturn(List.of());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.submitForApproval(d.getId(), RAISER));
        assertTrue(e.getMessage().startsWith("Reporting-data error:"), e.getMessage());
        assertEquals(1, d.getStatus());   // untouched
        verify(issueNoteRepository, never()).save(any());
    }

    // ================================================================== RM stage

    @Test
    void onlyTheRaisersOwnRmApprovesOrRejects() {
        IssueNote n = store(atRm(RAISER));
        int id = n.getId();
        var approve = new ApproveIssueNoteRequest("ok", null);
        var reject = new RejectIssueNoteRequest("no");

        for (int[] who : new int[][] { { ADMIN_USER }, { RAISER }, { OTHER_RM }, { HOD }, { STORES } }) {
            signIn(who[0], who[0] == ADMIN_USER ? "ADMIN" : who[0] == HOD ? "DEPTHEAD" : who[0] == STORES ? "ISSUECONFIRM"
                    : who[0] == RAISER ? "USER" : "SUPERVISOR");
            int actor = who[0];
            assertForbidden(() -> service.rmApprove(id, approve, actor));
            assertForbidden(() -> service.rmReject(id, reject, actor));
        }
        assertEquals(2, n.getStatus());
        verify(issueNoteRepository, never()).save(any());

        signIn(RM, "SUPERVISOR");
        service.rmApprove(id, approve, RM);
        assertEquals(3, n.getStatus());
        assertEquals(3, n.getApprovedStatus());
        assertEquals(RM, n.getRmApprovedBy());
    }

    @Test
    void rmRejectWorksForTheRightRmAndThenNothingElseCan() {
        IssueNote n = store(atRm(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rmReject(n.getId(), new RejectIssueNoteRequest("no"), RM);
        assertEquals(5, n.getStatus());
        assertThrows(IllegalStateException.class,
                () -> service.rmApprove(n.getId(), new ApproveIssueNoteRequest("ok", null), RM));
    }

    @Test
    void anRmCannotApproveTwiceOrAfterTheNoteReachedStores() {
        IssueNote n = store(atStores(RAISER));
        signIn(RM, "SUPERVISOR");
        assertThrows(IllegalStateException.class,
                () -> service.rmApprove(n.getId(), new ApproveIssueNoteRequest("ok", null), RM));
    }

    @Test
    void rmWithBadReportingDataFailsLoudly() {
        IssueNote n = store(atRm(RAISER));
        when(reportingRepository.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM), row(RAISER, OTHER_RM)));
        signIn(RM, "SUPERVISOR");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.rmApprove(n.getId(), new ApproveIssueNoteRequest("ok", null), RM));
        assertTrue(e.getMessage().startsWith("Reporting-data error:"), e.getMessage());
    }

    // ================================================================== Stores stage

    @Test
    void storesIssuesAndRejectsButNeverAdminNeverTheRaiser() {
        IssueNote n = store(atStores(RAISER));
        int id = n.getId();
        for (String role : new String[] { "ADMIN", "SUPERADMIN", "PLANTMANAGER", "SUPERVISOR", "DEPTHEAD" }) {
            signIn(ADMIN_USER, role);
            assertForbidden(() -> service.issueGoods(id, new IssueGoodsRequest("x"), ADMIN_USER));
            assertForbidden(() -> service.rejectByStores(id, new RejectIssueNoteRequest("no"), ADMIN_USER));
        }
        signIn(RAISER, "USER", "ISSUECONFIRM");     // the raiser holds a stores role too: still refused
        assertForbidden(() -> service.issueGoods(id, new IssueGoodsRequest("x"), RAISER));
        assertEquals(3, n.getStatus());
        verify(issueNoteRepository, never()).save(any());

        signIn(STORES, "ISSUECONFIRM");
        service.issueGoods(id, new IssueGoodsRequest("done"), STORES);
        assertEquals(8, n.getStatus());
        assertEquals(11, n.getStoresByStatus());
    }

    @Test
    void storesCannotIssueANoteStillWaitingForTheRm() {
        IssueNote n = store(atRm(RAISER));
        signIn(STORES, "ISSUECONFIRM");
        assertThrows(IllegalStateException.class,
                () -> service.issueGoods(n.getId(), new IssueGoodsRequest("x"), STORES));
    }

    // ================================================================== return: no stock change

    @Test
    void returnRecordsTheReturnWithoutTouchingStockAndWithoutAUom() {
        IssueNote n = store(issued(RAISER));
        assertNull(n.getDetails().get(0).getUnitOfMeasureId());   // 99% of real lines look like this
        signIn(STORES, "ISSUECONFIRM");
        IssueNoteResponse r = service.returnIssuedMaterials(n.getId(),
                new ReturnIssueNoteRequest("damaged on delivery", null), STORES);
        assertEquals(10, n.getStatus());
        assertEquals(10, r.status());
        assertTrue(n.getComments().contains("Return Reason: damaged on delivery"));
        // IssueNoteService has no InventoryService dependency any more (compile-time guarantee);
        // stock changes only through the SAP CSV import.
        assertFalse(java.util.Arrays.stream(IssueNoteService.class.getDeclaredFields())
                .anyMatch(f -> f.getType().getSimpleName().equals("InventoryService")));
    }

    @Test
    void returnIsStoresOnlyAndOnlyAfterIssue() {
        IssueNote n = store(issued(RAISER));
        signIn(ADMIN_USER, "ADMIN", "SUPERADMIN");
        assertForbidden(() -> service.returnIssuedMaterials(n.getId(),
                new ReturnIssueNoteRequest("damaged on delivery", null), ADMIN_USER));
        IssueNote atStores = store(atStores(RAISER));
        signIn(STORES, "ISSUECONFIRM");
        assertThrows(IllegalStateException.class, () -> service.returnIssuedMaterials(atStores.getId(),
                new ReturnIssueNoteRequest("damaged on delivery", null), STORES));
        assertEquals(8, n.getStatus());
    }

    // ================================================================== cancel: creator only

    @Test
    void onlyTheCreatorCancels() {
        IssueNote n = store(draft(RAISER));
        assertForbidden(() -> service.cancelIssueNote(n.getId(), ADMIN_USER));
        assertForbidden(() -> service.cancelIssueNote(n.getId(), RM));
        assertEquals(1, n.getStatus());
        service.cancelIssueNote(n.getId(), RAISER);
        assertEquals(0, n.getStatus());
    }

    // ================================================================== queues are scoped

    @Test
    void rmQueueIsTheCallersOwnDirectReportsOnly() {
        when(issueNoteRepository.findPendingRmApprovalForCreators(any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));
        signIn(HOD, "DEPTHEAD", "SUPERVISOR");        // HOD who is also a Supervisor: own direct reports
        service.getPendingRmApproval(0, 10, HOD);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Integer>> cap = ArgumentCaptor.forClass(List.class);
        verify(issueNoteRepository).findPendingRmApprovalForCreators(cap.capture(), any(Pageable.class));
        assertEquals(List.of(RM, SUP_RAISER), cap.getValue());
    }

    @Test
    void adminAndHodWithoutSupervisorGetNoRmQueue() {
        for (String[] roles : new String[][] { { "ADMIN" }, { "SUPERADMIN" }, { "DEPTHEAD" }, { "PLANTMANAGER" },
                { "SUPERVISOR", "ADMIN" } }) {
            signIn(roles.length == 2 ? OTHER_RM : ADMIN_USER, roles);
            Page<?> p = service.getPendingRmApproval(0, 10, roles.length == 2 ? OTHER_RM : ADMIN_USER);
            assertTrue(p.isEmpty(), String.join("+", roles));   // OTHER_RM+ADMIN has no direct reports -> empty too
        }
        verify(issueNoteRepository, never()).findPendingRmApprovalForCreators(any(), any(Pageable.class));
    }

    @Test
    void storesQueueIsForStoresUsersOnly() {
        when(issueNoteRepository.findPendingIssue(anyInt(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));
        signIn(ADMIN_USER, "ADMIN", "SUPERADMIN");
        assertTrue(service.getPendingIssue(0, 10, ADMIN_USER).isEmpty());
        verify(issueNoteRepository, never()).findPendingIssue(anyInt(), any(Pageable.class));
        signIn(STORES, "ISSUECONFIRM");
        service.getPendingIssue(0, 10, STORES);
        verify(issueNoteRepository).findPendingIssue(anyInt(), any(Pageable.class));   // excludes the caller's own notes in SQL
    }

    // ================================================================== UI flags

    @Test
    void responseCarriesTheStageAndTheCallersActionFlags() {
        IssueNote rm = store(atRm(RAISER));
        IssueNote stores = store(atStores(RAISER));

        IssueNoteResponse asRm = service.getById(rm.getId(), principal(RM, "SUPERVISOR", "ADMIN"));
        assertEquals("RM", asRm.workflowStage());
        assertTrue(asRm.canApprove());
        assertFalse(asRm.canIssue());

        for (UserPrincipal nobody : List.of(principal(ADMIN_USER, "ADMIN", "SUPERADMIN"), principal(RAISER, "USER"),
                principal(HOD, "DEPTHEAD"), principal(OTHER_RM, "SUPERVISOR"))) {
            IssueNoteResponse r = service.getById(rm.getId(), nobody);
            assertFalse(r.canApprove());
            assertFalse(r.canIssue());
        }

        IssueNoteResponse asStores = service.getById(stores.getId(), principal(STORES, "ISSUECONFIRM"));
        assertEquals("STORES", asStores.workflowStage());
        assertTrue(asStores.canIssue());
        assertFalse(asStores.canApprove());
        assertFalse(service.getById(stores.getId(), principal(ADMIN_USER, "ADMIN")).canIssue());
        assertFalse(service.getById(stores.getId(), principal(RAISER, "USER", "ISSUECONFIRM")).canIssue());
    }
}
