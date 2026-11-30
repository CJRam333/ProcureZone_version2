package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.IndentApprovalGuard.Stage;
import com.nslindia.procurezone.indent.dto.IndentListResponse;
import com.nslindia.procurezone.indent.dto.IndentResponse;
import com.nslindia.procurezone.indent.dto.PendingApprovalResponse;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

import jakarta.persistence.EntityManager;

/**
 * A saved, not yet submitted indent reads "Draft", not "Pending RM Approval". The two share the
 * workflow columns (approved, final, procurement) = (1,1,1); only indent_status (1 vs 2) differs.
 * The draft check runs first, with IndentApprovalGuard's own definition. Mocks only, no database.
 */
class DraftStatusTest {

    private IndentRepository indentRepository;
    private EmployeeRepository employeeRepository;
    private EmployeeReportingRepository reportingRepository;
    private IndentService service;

    @BeforeEach
    void setUp() {
        indentRepository = mock(IndentRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        reportingRepository = mock(EmployeeReportingRepository.class);
        standardHierarchy(reportingRepository);
        IndentApprovalGuard guard = new IndentApprovalGuard(reportingRepository);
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
        EntityManager em = mock(EntityManager.class);
        when(em.getReference(eq(IndentStatus.class), anyInt())).thenAnswer(inv -> status(inv.getArgument(1)));
        ReflectionTestUtils.setField(service, "entityManager", em);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void signIn(int empNo, String... roles) {
        String email = "emp" + empNo + "@test.local";
        Employee e = emp(empNo);
        e.setEmail(email);
        when(employeeRepository.findByEmail(email)).thenReturn(Optional.of(e));
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, email, "Emp " + empNo, email,
                Set.of(roles), true, false, false, false, null, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.authorities()));
    }

    private static String label(Indent i) {
        return IndentService.displayStatusFor(i);
    }

    // ------------------------------------------------------------------ the label

    @Test
    void aSavedDraftShowsDraft() {
        assertEquals("Draft", label(indent(RAISER, 1, 1, 1, 1)));
    }

    @Test
    void aSubmittedIndentStillShowsPendingRmApproval() {
        assertEquals("Pending RM Approval", label(indent(RAISER, 2, 1, 1, 1)));
    }

    @Test
    void anRmApprovedIndentIsUnchanged() {
        assertEquals("RM Approved", label(indent(RAISER, 2, 3, 1, 1)));
        assertEquals("RM Approved", label(indent(RAISER, 3, 3, 1, 1)));           // old smart-route value
        // Supervisor bypass: approver == raiser keeps its own refinement
        Indent bypass = indent(SUP_RAISER, 2, 3, 1, 1);
        bypass.setApprovedBy(emp(SUP_RAISER));
        assertEquals("Pending HOD Approval", label(bypass));
    }

    @Test
    void theDraftDefinitionIsTheGuardsDefinition() {
        // the label is Draft exactly when the guard says Stage.DRAFT, for every status/column combination
        for (int s = 0; s <= 8; s++) {
            for (int a = 1; a <= 4; a++) {
                for (int f = 1; f <= 5; f++) {
                    for (int p = 1; p <= 11; p++) {
                        Indent i = indent(RAISER, s, a, f, p);
                        assertEquals(IndentApprovalGuard.stageOf(i) == Stage.DRAFT, "Draft".equals(label(i)),
                                "(" + s + "," + a + "," + f + "," + p + ")");
                    }
                }
            }
        }
    }

    @Test
    void everyProductionCombinationKeepsItsOldLabel() {
        // (status, approved, final, procurement) combinations present in seeds_indent_dq. None is a draft.
        int[][] seen = {
            {0, 3, 1, 1}, {0, 3, 4, 4}, {1, 2, 1, 1}, {1, 2, 2, 2}, {1, 3, 1, 1}, {1, 3, 2, 2},
            {1, 3, 4, 4}, {1, 3, 4, 5}, {1, 3, 4, 6}, {1, 3, 4, 7}, {1, 3, 4, 8}, {1, 3, 4, 9},
            {2, 1, 1, 1}, {2, 3, 1, 1}, {3, 3, 1, 1}, {3, 3, 4, 4}, {3, 3, 4, 6}, {3, 3, 4, 8},
            {3, 3, 4, 9}, {4, 4, 1, 1}, {5, 3, 4, 4}, {5, 3, 4, 6}, {5, 3, 4, 7}, {5, 3, 4, 8},
            {5, 3, 4, 9}, {6, 3, 4, 7}, {6, 3, 5, 6}
        };
        for (int[] c : seen) {
            Indent i = indent(RAISER, c[0], c[1], c[2], c[3]);
            String expected = (c[0] == 4 && c[1] == 4) ? "Rejected"
                    : IndentService.deriveDisplayStatus(c[1], c[2], c[3]);
            assertEquals(expected, label(i), c[0] + "," + c[1] + "," + c[2] + "," + c[3]);
            assertNotEquals("Draft", label(i));
        }
    }

    @Test
    void aLegacyRowWithStatus1AndRealProgressIsNotADraft() {
        assertEquals("PO Released", label(indent(RAISER, 1, 3, 4, 7)));   // 562 rows: status 1 is the active flag
        assertEquals("RM Rejected", label(indent(RAISER, 1, 2, 1, 1)));   // 23 rows
    }

    // ------------------------------------------------------------------ every screen reads the same label

    @Test
    void theListTheExportAndTheDetailAllSayDraft() {
        signIn(500, "ADMIN");
        Indent draft = indent(RAISER, 1, 1, 1, 1);
        ReflectionTestUtils.setField(draft, "id", 1);
        Indent submitted = indent(RAISER, 2, 1, 1, 1);
        ReflectionTestUtils.setField(submitted, "id", 2);
        when(indentRepository.filterIndents(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(draft, submitted)));
        when(indentRepository.findById(1)).thenReturn(Optional.of(draft));
        when(indentRepository.findById(2)).thenReturn(Optional.of(submitted));

        List<IndentListResponse> list = service.filterIndents(null, null, null, null, null, null, null, null, null,
                null, PageRequest.of(0, 10)).getContent();
        assertEquals("Draft", list.get(0).displayStatus());
        assertEquals("Pending RM Approval", list.get(1).displayStatus());

        // the export (CSV / Excel) and the dashboard feed read the same list rows
        List<IndentListResponse> export = service.exportIndents(null, null, null, null, null, null, null, null, null, null);
        assertEquals("Draft", export.get(0).displayStatus());
        assertEquals("Pending RM Approval", export.get(1).displayStatus());

        IndentResponse d = service.getIndentById(1);
        assertEquals("Draft", d.displayStatus());
        assertEquals("DRAFT", d.workflowStage());
        IndentResponse s = service.getIndentById(2);
        assertEquals("Pending RM Approval", s.displayStatus());
        assertEquals("RM", s.workflowStage());
    }

    // ------------------------------------------------------------------ never in an approval queue

    @Test
    void aDraftIsInNoApprovalStage() {
        Stage st = IndentApprovalGuard.stageOf(indent(RAISER, 1, 1, 1, 1));
        assertEquals(Stage.DRAFT, st);
        assertTrue(st != Stage.RM && st != Stage.HOD && st != Stage.PROCUREMENT);
    }

    @Test
    void aDraftNeverReachesTheRmOrHodQueueEvenIfTheRepositoryReturnsIt() {
        // the queue builders re-check the stage, so a draft that leaked out of a query is dropped
        signIn(RM, "SUPERVISOR");
        Indent draft = indent(RAISER, 1, 1, 1, 1);
        ReflectionTestUtils.setField(draft, "id", 1);
        Indent submitted = indent(RAISER, 2, 1, 1, 1);
        ReflectionTestUtils.setField(submitted, "id", 2);
        when(indentRepository.findRmQueueForEmployees(any())).thenReturn(List.of(draft, submitted));

        List<PendingApprovalResponse> queue = service.getPendingL1Approvals("emp" + RM + "@test.local");
        assertEquals(1, queue.size());
        assertEquals(2, queue.get(0).indentId());
    }

    @Test
    void theRmQueueQueryRequiresASubmittedIndent() throws Exception {
        String q = IndentRepository.class.getMethod("findRmQueueForEmployees", List.class)
                .getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        assertTrue(q.contains("i.status.id = 2"), q);
    }
}
