package com.nslindia.procurezone.issuenote;

import static com.nslindia.procurezone.issuenote.IssueNoteFixtures.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.IndentApprovalGuard;
import com.nslindia.procurezone.issuenote.dto.ApproveIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.CreateIssueNoteRequest;
import com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository;
import com.nslindia.procurezone.repository.CompanyEmployeeRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

/**
 * Owner rule 2026-11-29 on the issue-note endpoints: the create and the RM adjust accept whole numbers of at least 1
 * and refuse everything else BEFORE anything is saved. Repositories are mocks; there is no database.
 */
class IssueNoteWholeQuantityTest {

    private IssueNoteRepository issueNoteRepository;
    private EmployeeReportingRepository reportingRepository;
    private IssueNoteService service;

    @BeforeEach
    void setUp() {
        issueNoteRepository = mock(IssueNoteRepository.class);
        reportingRepository = mock(EmployeeReportingRepository.class);
        CompanyPlantMaterialMapRepository stockMap = mock(CompanyPlantMaterialMapRepository.class);
        standardHierarchy(reportingRepository);
        when(issueNoteRepository.findLatestIssueNoteNumbers(any())).thenReturn(List.of("1100202000900"));
        when(issueNoteRepository.save(any(IssueNote.class))).thenAnswer(inv -> inv.getArgument(0));
        when(stockMap.sumQuantityByMaterial(anyInt())).thenReturn(Optional.of(BigDecimal.valueOf(100000)));

        service = new IssueNoteService(issueNoteRepository, mock(AuditService.class),
                mock(com.nslindia.procurezone.notification.service.EmailService.class),
                mock(com.nslindia.procurezone.notification.service.WorkflowRecipientResolver.class),
                mock(EmployeeRepository.class), reportingRepository, mock(CompanyEmployeeRepository.class), stockMap,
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

    private static CreateIssueNoteRequest requestWith(String... quantities) {
        var lines = new java.util.ArrayList<CreateIssueNoteRequest.IssueNoteLineItem>();
        for (String q : quantities) {
            lines.add(new CreateIssueNoteRequest.IssueNoteLineItem(7, null, new BigDecimal(q), null, "p", null));
        }
        return new CreateIssueNoteRequest(null, null, null, null, null, "test", "c", lines);
    }

    // ------------------------------------------------------------------ create

    @Test
    void createAcceptsOneTwoAndTen() {
        signIn(RAISER, "USER");
        for (String q : new String[] { "1", "2", "10" }) {
            assertDoesNotThrow(() -> service.createIssueNote(requestWith(q), RAISER), q);
        }
    }

    @Test
    void createRefusesZeroFractionsAndNegativesAndSavesNothing() {
        signIn(RAISER, "USER");
        for (String q : new String[] { "0", "0.01", "2.5", "4.01", "-1" }) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> service.createIssueNote(requestWith(q), RAISER), q);
            assertTrue(e.getMessage().startsWith("Quantity must be a whole number"), q + ": " + e.getMessage());
        }
        verify(issueNoteRepository, never()).save(any());
    }

    @Test
    void createNamesTheBadLineAndRefusesTheWholeNote() {
        signIn(RAISER, "USER");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.createIssueNote(requestWith("3", "2.5"), RAISER));
        assertTrue(e.getMessage().contains("line 2"), e.getMessage());
        verify(issueNoteRepository, never()).save(any());
    }

    // ------------------------------------------------------------------ RM adjust

    private IssueNote atRmStore() {
        IssueNote n = atRm(RAISER);
        when(issueNoteRepository.findById(n.getId())).thenReturn(Optional.of(n));
        return n;
    }

    private static ApproveIssueNoteRequest adjust(String q) {
        return new ApproveIssueNoteRequest("ok",
                List.of(new ApproveIssueNoteRequest.LineItemQtyAdjustment(1, new BigDecimal(q))));
    }

    @Test
    void rmAdjustAcceptsOneTwoAndTen() {
        for (String q : new String[] { "1", "2", "10" }) {
            IssueNote n = atRmStore();
            signIn(RM, "SUPERVISOR");
            service.rmApprove(n.getId(), adjust(q), RM);
            assertEquals(3, n.getStatus(), q);
            assertEquals(0, new BigDecimal(q).compareTo(n.getDetails().get(0).getRmQuantity()), q);
        }
    }

    @Test
    void rmAdjustRefusesZeroFractionsAndNegativesAndLeavesTheNoteUntouched() {
        for (String q : new String[] { "0", "0.01", "2.5", "4.01", "-1" }) {
            IssueNote n = atRmStore();
            signIn(RM, "SUPERVISOR");
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> service.rmApprove(n.getId(), adjust(q), RM), q);
            assertTrue(e.getMessage().startsWith("RM quantity must be a whole number"), q + ": " + e.getMessage());
            assertEquals(2, n.getStatus(), q + ": still waiting for the RM");
        }
    }
}
