package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
import com.nslindia.procurezone.notification.service.EmailService;
import com.nslindia.procurezone.notification.service.WorkflowRecipientResolver;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

import jakarta.persistence.EntityManager;

/**
 * Package C item 6: an RM reject sends INDENT_L1_REJECTED and an HOD reject sends INDENT_L2_REJECTED, to the
 * indent's raiser (the template is addressed "Dear ${creatorName}"), each tied to its indent; a mail failure
 * never blocks the reject. Mocks only: nothing reaches SMTP.
 */
class IndentRejectMailTest {

    private static final String RAISER_MAIL = "raiser@test.local";
    private static final String RM_MAIL = "rm@test.local";

    private IndentRepository indentRepository;
    private EmployeeRepository employeeRepository;
    private EmailService emailService;
    private WorkflowRecipientResolver resolver;
    private IndentService service;

    @BeforeEach
    void setUp() {
        indentRepository = mock(IndentRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        emailService = mock(EmailService.class);
        resolver = mock(WorkflowRecipientResolver.class);
        EmployeeReportingRepository reporting = mock(EmployeeReportingRepository.class);
        standardHierarchy(reporting);
        service = new IndentService(indentRepository, mock(IndentDetailRepository.class), employeeRepository,
                mock(AuditService.class), mock(ApprovalWorkflowRepository.class),
                mock(com.nslindia.procurezone.security.PlantSecurityService.class), emailService,
                mock(com.nslindia.procurezone.masterdata.repository.SectionRepository.class), reporting, resolver,
                mock(com.nslindia.procurezone.report.service.PdfReportService.class),
                mock(com.nslindia.procurezone.repository.CompanyEmployeeRepository.class),
                mock(com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository.class),
                mock(IndentDetailQtyAuditRepository.class), new IndentApprovalGuard(reporting));
        EntityManager em = mock(EntityManager.class);
        when(em.getReference(eq(IndentStatus.class), anyInt())).thenAnswer(inv -> status(inv.getArgument(1)));
        ReflectionTestUtils.setField(service, "entityManager", em);
        when(indentRepository.save(any(Indent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(resolver.reportingManagerEmail(RAISER)).thenReturn(Optional.of(RM_MAIL));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void signIn(int empNo, String... roles) {
        String email = "emp" + empNo + "@test.local";
        Employee e = emp(empNo);
        e.setEmail(email);
        e.setFullName("Emp " + empNo);
        when(employeeRepository.findByEmail(email)).thenReturn(Optional.of(e));
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, email, "Emp " + empNo, email,
                Set.of(roles), true, false, false, false, null, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.authorities()));
    }

    private Indent store(int id, Indent i) {
        i.getEmployee().setEmail(RAISER_MAIL);
        i.getEmployee().setFullName("The Raiser");
        ReflectionTestUtils.setField(i, "id", id);
        when(indentRepository.findById(id)).thenReturn(Optional.of(i));
        return i;
    }

    @Test
    void anRmRejectMailsTheRaiserWithTheL1Template() {
        store(11, atRmStage(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rejectIndent(11, "emp" + RM + "@test.local", "not needed");
        verify(emailService).sendEmailFromTemplate(eq("INDENT_L1_REJECTED"), anyMap(), eq(RAISER_MAIL),
                isNull(), eq("INDENT"), eq("11"));
        verify(emailService, never()).sendEmailFromTemplate(eq("INDENT_L2_REJECTED"), anyMap(), anyString(),
                any(), anyString(), anyString());
    }

    @Test
    void anHodRejectMailsTheRaiserWithTheL2TemplateAndCopiesTheRm() {
        store(12, atHodStage(RAISER, RM));
        signIn(HOD, "DEPTHEAD");
        service.rejectIndent(12, "emp" + HOD + "@test.local", "not needed");
        verify(emailService).sendEmailFromTemplate(eq("INDENT_L2_REJECTED"), anyMap(), eq(RAISER_MAIL),
                eq(List.of(RM_MAIL)), eq("INDENT"), eq("12"));
    }

    @Test
    void theHodIsNeverCopiedOnTheirOwnRejection() {
        // Supervisor-raised indent: the raiser's manager IS the HOD who rejects
        Indent i = store(13, atHodStage(SUP_RAISER, SUP_RAISER));
        when(resolver.reportingManagerEmail(SUP_RAISER)).thenReturn(Optional.of("emp" + HOD + "@test.local"));
        signIn(HOD, "DEPTHEAD");
        service.rejectIndent(13, "emp" + HOD + "@test.local", "no");
        verify(emailService).sendEmailFromTemplate(eq("INDENT_L2_REJECTED"), anyMap(), eq(RAISER_MAIL),
                isNull(), eq("INDENT"), eq("13"));
        assertEquals(4, i.getStatus().getId());
    }

    @Test
    void aMailFailureNeverBlocksTheReject() {
        Indent i = store(14, atRmStage(RAISER));
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyString(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        signIn(RM, "SUPERVISOR");
        service.rejectIndent(14, "emp" + RM + "@test.local", "no");
        assertEquals(2, i.getApprovedStatus().getId());      // rejected anyway
        assertEquals(4, i.getStatus().getId());
    }

    @Test
    void aProcurementRejectNowTellsTheRaiserAndNobodyElse() {
        // Mail-links feature: this used to send nothing (no template). The raiser now gets INDENT_RAISER_UPDATE.
        store(15, atProcurementStage(RAISER, RM));
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        service.rejectIndent(15, "emp" + PROCUREMENT_USER + "@test.local", "cannot source");
        verify(emailService).sendEmailFromTemplate(eq("INDENT_RAISER_UPDATE"), anyMap(), eq(RAISER_MAIL), isNull(),
                eq("INDENT"), eq("15"));
        verify(emailService, never()).sendEmailFromTemplate(eq("INDENT_L1_REJECTED"), anyMap(), anyString(), any(),
                anyString(), anyString());
        verify(emailService, never()).sendEmailFromTemplate(eq("INDENT_L2_REJECTED"), anyMap(), anyString(), any(),
                anyString(), anyString());
        verify(emailService, never()).sendEmailFromTemplate(anyString(), anyMap(), anyList(), any(), any(),
                anyString(), anyString());
    }
}
