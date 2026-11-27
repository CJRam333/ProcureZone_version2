package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.IndentApprovalGuard.Stage;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

import jakarta.persistence.EntityManager;

/**
 * Package C item 5: an RM reject and an HOD reject (and a Procurement reject) each write their OWN correct,
 * terminal, correctly-displayed state. tbl_indent_status: 2 = Rejected, 4 = Final Approved (so writing 4 on a
 * reject, as the old code did, made a rejected indent read "RM Approved"). Mocks only, no database.
 */
class IndentRejectStatusTest {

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
        // a real status object per id, so the service's writes can be read back
        when(em.getReference(eq(IndentStatus.class), anyInt())).thenAnswer(inv -> status(inv.getArgument(1)));
        ReflectionTestUtils.setField(service, "entityManager", em);
        when(indentRepository.save(any(Indent.class))).thenAnswer(inv -> inv.getArgument(0));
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

    private static String email(int empNo) {
        return "emp" + empNo + "@test.local";
    }

    private Indent store(int id, Indent i) {
        ReflectionTestUtils.setField(i, "id", id);
        when(indentRepository.findById(id)).thenReturn(Optional.of(i));
        return i;
    }

    private static String label(Indent i) {
        return IndentService.displayStatusFor(i);
    }

    // ------------------------------------------------------------------ stored values and labels

    @Test
    void anRmRejectWritesApprovedStatus2AndReadsRmRejected() {
        Indent i = store(1, atRmStage(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rejectIndent(1, email(RM), "not needed");
        assertEquals(2, i.getApprovedStatus().getId());              // Rejected (was 4 = Final Approved)
        assertEquals(1, i.getFinalStatus().getId());
        assertEquals(1, i.getProcurementStatus().getId());
        assertEquals(4, i.getStatus().getId());
        assertEquals("RM Rejected", label(i));
        assertEquals(RM, i.getApprovedBy().getEmployeeNumber());
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(i));
    }

    @Test
    void anHodRejectWritesFinalStatus2AndReadsDeptHeadRejected() {
        Indent i = store(2, atHodStage(RAISER, RM));
        signIn(HOD, "DEPTHEAD");
        service.rejectIndent(2, email(HOD), "not needed");
        assertEquals(3, i.getApprovedStatus().getId());              // the RM's approval is kept
        assertEquals(2, i.getFinalStatus().getId());                 // Rejected (was 4 = Final Approved = APPROVED)
        assertEquals(2, i.getProcurementStatus().getId());           // legacy HOD-rejected rows are (3,2,2)
        assertEquals(4, i.getStatus().getId());
        assertEquals("Dept. Head Rejected", label(i));
        assertEquals(RM, i.getApprovedBy().getEmployeeNumber());     // RM stays the RM-stage approver (was overwritten)
        assertEquals(HOD, i.getFinalApprovedBy().getEmployeeNumber());
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(i));
    }

    @Test
    void theExplicitHodRejectEndpointWritesTheSameValues() {
        Indent i = store(3, atHodStage(RAISER, RM));
        signIn(HOD, "DEPTHEAD");
        service.l2Reject(3, email(HOD), "no");
        assertEquals(2, i.getFinalStatus().getId());
        assertEquals("Dept. Head Rejected", label(i));
    }

    @Test
    void aProcurementRejectReadsProcurementRejectedAndKeepsTheApprovals() {
        Indent i = store(4, atProcurementStage(RAISER, RM));
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        service.rejectIndent(4, email(PROCUREMENT_USER), "cannot source");
        assertEquals(3, i.getApprovedStatus().getId());
        assertEquals(4, i.getFinalStatus().getId());
        assertEquals(2, i.getProcurementStatus().getId());
        assertEquals(4, i.getStatus().getId());
        assertEquals("Procurement Rejected", label(i));
        assertEquals(PROCUREMENT_USER, i.getProcurementBy().getEmployeeNumber());
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(i));
    }

    // ------------------------------------------------------------------ terminal: nothing more can happen

    @Test
    void aRejectedIndentCannotBeActedOnAgain() {
        Indent rm = store(1, atRmStage(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rejectIndent(1, email(RM), "no");
        assertThrows(IllegalStateException.class, () -> service.approveIndent(1, email(RM), null));
        assertThrows(IllegalStateException.class, () -> service.rejectIndent(1, email(RM), "again"));

        Indent hod = store(2, atHodStage(RAISER, RM));
        signIn(HOD, "DEPTHEAD");
        service.rejectIndent(2, email(HOD), "no");
        assertThrows(IllegalStateException.class, () -> service.approveIndent(2, email(HOD), null));

        Indent proc = store(4, atProcurementStage(RAISER, RM));
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        service.rejectIndent(4, email(PROCUREMENT_USER), "no");
        assertThrows(IllegalStateException.class,
                () -> service.updateProcurementStatus(4, email(PROCUREMENT_USER), 5, null, null, null));
        assertNotNull(rm);
        assertNotNull(hod);
        assertNotNull(proc);
    }

    // ------------------------------------------------------------------ display of every rejected shape

    @Test
    void displayLabelsForEveryRejectedShape() {
        // legacy production data
        assertEquals("RM Rejected", IndentService.deriveDisplayStatus(2, 1, 1));            // 23 rows
        assertEquals("Dept. Head Rejected", IndentService.deriveDisplayStatus(3, 2, 2));    // 10 rows
        assertEquals("RM Rejected", IndentService.deriveDisplayStatus(2, 2, 2));            // 3 rows
        // new: procurement-stage reject
        assertEquals("Procurement Rejected", IndentService.deriveDisplayStatus(3, 4, 2));
        // unchanged procurement labels
        assertEquals("Dept. Head Approved", IndentService.deriveDisplayStatus(3, 4, 4));
        assertEquals("Dept. Head Approved", IndentService.deriveDisplayStatus(3, 4, 1));
        // rows written by the OLD code (status 4 with approvedStatus 4) are shown as "Rejected", not "RM Approved"
        Indent legacyBad = indent(RAISER, 4, 4, 1, 1);
        assertEquals("Rejected", label(legacyBad));
        // a normal in-flight RM-approved indent is unaffected
        assertEquals("RM Approved", label(indent(RAISER, 2, 3, 1, 1)));
    }
}
