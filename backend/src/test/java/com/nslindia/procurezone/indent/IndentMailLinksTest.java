package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.dto.L1ApprovalRequest;
import com.nslindia.procurezone.indent.dto.L2ApprovalRequest;
import com.nslindia.procurezone.notification.service.EmailService;
import com.nslindia.procurezone.notification.service.WorkflowRecipientResolver;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.PlantSecurityService;
import com.nslindia.procurezone.security.UserPrincipal;

import jakarta.persistence.EntityManager;

/**
 * Mail-links feature, indent side: for every workflow event, who gets which mail BEFORE and AFTER:
 * the next actor gets INDENT_ACTION_REQUIRED ("&lt;raiser&gt; raised indent X ..."), the raiser gets
 * INDENT_RAISER_UPDATE ("what happened, who holds it now"), nobody gets two mails for one event, a raiser with
 * no valid email gets no raiser mail but the next actor is never skipped, and a mail failure never blocks the
 * action. The link itself is added inside EmailService (see EmailLinkRenderTest). Mocks only.
 */
class IndentMailLinksTest {

    private static final String RAISER_MAIL = "raiser@test.local";
    private static final String RM_MAIL = "rm@test.local";
    private static final String HOD_MAIL = "hod@test.local";
    private static final String PROC_MAIL = "procurement@test.local";

    private IndentRepository indentRepository;
    private EmployeeRepository employeeRepository;
    private EmailService emailService;
    private WorkflowRecipientResolver resolver;
    private PlantSecurityService plantSecurity;
    private IndentService service;

    @BeforeEach
    void setUp() {
        indentRepository = mock(IndentRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        emailService = mock(EmailService.class);
        resolver = mock(WorkflowRecipientResolver.class);
        plantSecurity = mock(PlantSecurityService.class);
        EmployeeReportingRepository reporting = mock(EmployeeReportingRepository.class);
        standardHierarchy(reporting);
        service = new IndentService(indentRepository, mock(IndentDetailRepository.class), employeeRepository,
                mock(AuditService.class), mock(ApprovalWorkflowRepository.class), plantSecurity, emailService,
                mock(com.nslindia.procurezone.masterdata.repository.SectionRepository.class), reporting, resolver,
                mock(com.nslindia.procurezone.report.service.PdfReportService.class),
                mock(com.nslindia.procurezone.repository.CompanyEmployeeRepository.class),
                mock(com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository.class),
                mock(IndentDetailQtyAuditRepository.class), new IndentApprovalGuard(reporting));
        EntityManager em = mock(EntityManager.class);
        when(em.getReference(eq(IndentStatus.class), anyInt())).thenAnswer(inv -> status(inv.getArgument(1)));
        ReflectionTestUtils.setField(service, "entityManager", em);
        when(indentRepository.save(any(Indent.class))).thenAnswer(inv -> inv.getArgument(0));

        // who is who in the chain RAISER -> RM -> HOD, and the Procurement team
        when(resolver.reportingManagerEmail(RAISER)).thenReturn(Optional.of(RM_MAIL));
        when(resolver.reportingManager(RAISER)).thenReturn(Optional.of(named(RM, "Ravi RM")));
        when(resolver.deptHeadEmailAboveRm(RM)).thenReturn(Optional.of(HOD_MAIL));
        when(resolver.reportingManager(RM)).thenReturn(Optional.of(named(HOD, "Hari HOD")));
        when(resolver.deptHeadEmailAboveRm(SUP_RAISER)).thenReturn(Optional.of(HOD_MAIL));
        when(resolver.reportingManager(SUP_RAISER)).thenReturn(Optional.of(named(HOD, "Hari HOD")));
        when(resolver.procurementEmails()).thenReturn(List.of(PROC_MAIL));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static Employee named(int empNo, String name) {
        Employee e = emp(empNo);
        e.setFullName(name);
        e.setEmail("emp" + empNo + "@test.local");
        return e;
    }

    private static String email(int empNo) {
        return "emp" + empNo + "@test.local";
    }

    private void signIn(int empNo, String... roles) {
        Employee e = named(empNo, "Emp " + empNo);
        when(employeeRepository.findByEmail(email(empNo))).thenReturn(Optional.of(e));
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, email(empNo), "Emp " + empNo, email(empNo),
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

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> vars() {
        return ArgumentCaptor.forClass(Map.class);
    }

    /** The next-actor mail (7-argument form: list To, list CC, attachments). */
    private Map<String, Object> verifyActionMail(int id, List<String> to, List<String> cc) {
        ArgumentCaptor<Map<String, Object>> v = vars();
        verify(emailService).sendEmailFromTemplate(eq("INDENT_ACTION_REQUIRED"), v.capture(), eq(to),
                cc == null ? isNull() : eq(cc), any(), eq("INDENT"), eq(String.valueOf(id)));
        return v.getValue();
    }

    /** The raiser tracking mail (6-argument form: single To). */
    private Map<String, Object> verifyRaiserMail(int id) {
        ArgumentCaptor<Map<String, Object>> v = vars();
        verify(emailService).sendEmailFromTemplate(eq("INDENT_RAISER_UPDATE"), v.capture(), eq(RAISER_MAIL), isNull(),
                eq("INDENT"), eq(String.valueOf(id)));
        return v.getValue();
    }

    private void verifyNoRaiserMail() {
        verify(emailService, never()).sendEmailFromTemplate(eq("INDENT_RAISER_UPDATE"), anyMap(), anyString(), any(),
                anyString(), anyString());
    }

    // ================================================================== created / submitted

    @Test
    void aUsersSubmitMailsTheRmAndTellsTheRaiserWhoHoldsIt() {
        store(21, indent(RAISER, 1, 1, 1, 1));
        signIn(RAISER, "USER");
        service.submitIndent(21, email(RAISER));

        Map<String, Object> toRm = verifyActionMail(21, List.of(RM_MAIL), null);
        assertEquals("The Raiser", toRm.get("raisedBy"));
        assertTrue(toRm.get("message").toString().contains("The Raiser raised indent"), "names the raiser");
        assertEquals("raised by The Raiser, needs your approval", toRm.get("subjectSuffix"));

        Map<String, Object> toRaiser = verifyRaiserMail(21);
        assertEquals("waiting for Ravi RM", toRaiser.get("subjectSuffix"));
        assertTrue(toRaiser.get("message").toString().contains("waiting for Ravi RM"));
        assertEquals("Ravi RM (Reporting Manager)", toRaiser.get("holder"));
    }

    @Test
    void aSupervisorsSubmitMailsTheHodNotTheRm() {
        store(22, indent(SUP_RAISER, 1, 1, 1, 1));
        signIn(SUP_RAISER, "SUPERVISOR");
        service.submitIndent(22, email(SUP_RAISER));

        Map<String, Object> toHod = verifyActionMail(22, List.of(HOD_MAIL), null);
        assertTrue(toHod.get("message").toString().contains("(Supervisor) raised indent"));
        assertEquals("Hari HOD (Department Head)", verifyRaiserMail(22).get("holder"));
    }

    @Test
    void aDeptHeadWithNoManagerGoesStraightToProcurementAndIsTold() {
        store(23, indent(HOD, 1, 1, 1, 1));
        when(plantSecurity.isDeptHead(any(UserPrincipal.class))).thenReturn(true);
        signIn(HOD, "DEPTHEAD");
        service.submitIndent(23, email(HOD));

        Map<String, Object> toProc = verifyActionMail(23, List.of(PROC_MAIL), null);
        assertTrue(toProc.get("message").toString().contains("straight to Procurement"));
        Map<String, Object> toRaiser = verifyRaiserMail(23);
        assertEquals("submitted, waiting for Procurement", toRaiser.get("subjectSuffix"));
    }

    // ================================================================== RM approved / HOD approved

    @Test
    void anRmApprovalMailsTheHodAndTellsTheRaiserNobodyIsCopiedTwice() {
        store(24, atRmStage(RAISER));
        signIn(RM, "SUPERVISOR");
        service.l1Approve(24, new L1ApprovalRequest("ok", null), email(RM));

        // the raiser used to be CC'd on the HOD's mail; they now have their own mail, so CC is gone
        Map<String, Object> toHod = verifyActionMail(24, List.of(HOD_MAIL), null);
        assertTrue(toHod.get("message").toString().contains("The Raiser raised indent"));
        Map<String, Object> toRaiser = verifyRaiserMail(24);
        assertEquals("approved by RM, waiting for Hari HOD", toRaiser.get("subjectSuffix"));
        verify(emailService, times(1)).sendEmailFromTemplate(anyString(), anyMap(), anyList(), any(), any(),
                anyString(), anyString());
    }

    @Test
    void anHodApprovalMailsProcurementCopiesTheRmAndTellsTheRaiser() {
        store(25, atHodStage(RAISER, RM));
        signIn(HOD, "DEPTHEAD");
        service.l2Approve(25, new L2ApprovalRequest("ok", null), email(HOD));

        Map<String, Object> toProc = verifyActionMail(25, List.of(PROC_MAIL), List.of(RM_MAIL));
        assertTrue(toProc.get("message").toString().contains("It is now with Procurement"));
        Map<String, Object> toRaiser = verifyRaiserMail(25);
        assertEquals("approved by Department Head, waiting for Procurement", toRaiser.get("subjectSuffix"));
    }

    // ================================================================== rejected (RM, HOD, Procurement)

    @Test
    void anRmOrHodRejectGivesTheRaiserOneMailOnly_theRejectMail() {
        store(26, atRmStage(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rejectIndent(26, email(RM), "no");
        verify(emailService).sendEmailFromTemplate(eq("INDENT_L1_REJECTED"), anyMap(), eq(RAISER_MAIL), isNull(),
                eq("INDENT"), eq("26"));
        verifyNoRaiserMail();

        store(27, atHodStage(RAISER, RM));
        signIn(HOD, "DEPTHEAD");
        service.rejectIndent(27, email(HOD), "no");
        verify(emailService).sendEmailFromTemplate(eq("INDENT_L2_REJECTED"), anyMap(), eq(RAISER_MAIL), any(),
                eq("INDENT"), eq("27"));
        verifyNoRaiserMail();
    }

    @Test
    void aProcurementRejectTellsTheRaiserWithTheTrackingTemplate() {
        store(28, atProcurementStage(RAISER, RM));
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        service.rejectIndent(28, email(PROCUREMENT_USER), "cannot source");
        Map<String, Object> toRaiser = verifyRaiserMail(28);
        assertEquals("rejected by Procurement", toRaiser.get("subjectSuffix"));
        assertTrue(toRaiser.get("message").toString().contains("cannot source"));
    }

    // ================================================================== procurement status changes

    @Test
    void aProcurementStatusChangeStillMailsTheRaiser() {
        store(29, atProcurementStage(RAISER, RM));
        signIn(PROCUREMENT_USER, "PROCUREMENT");
        service.updateProcurementStatus(29, email(PROCUREMENT_USER), 5, null, null, null);
        verify(emailService).sendEmailFromTemplate(eq("INDENT_PROCUREMENT_STATUS_CHANGED"), anyMap(), eq(RAISER_MAIL),
                isNull(), eq("INDENT"), eq("29"));
    }

    // ================================================================== no duplicate mail

    @Test
    void whenTheRaiserIsAlsoTheNextActorTheyGetOneMailNotTwo() {
        // a Procurement-role person raised the indent: the HOD approval mail to the Procurement team already
        // reaches them, so no separate tracking mail
        store(30, atHodStage(RAISER, RM));
        when(resolver.procurementEmails()).thenReturn(List.of(RAISER_MAIL, PROC_MAIL));
        signIn(HOD, "DEPTHEAD");
        service.l2Approve(30, new L2ApprovalRequest("ok", null), email(HOD));

        verifyActionMail(30, List.of(RAISER_MAIL, PROC_MAIL), List.of(RM_MAIL));
        verifyNoRaiserMail();
    }

    @Test
    void theRaiserIsNeverCopiedOnTheNextActorsMail() {
        store(31, atHodStage(RAISER, RM));
        when(resolver.reportingManagerEmail(RAISER)).thenReturn(Optional.of(RAISER_MAIL));   // pathological data
        signIn(HOD, "DEPTHEAD");
        service.l2Approve(31, new L2ApprovalRequest("ok", null), email(HOD));
        verifyActionMail(31, List.of(PROC_MAIL), null);                                       // CC dropped, not duplicated
    }

    // ================================================================== raiser without a valid email

    @Test
    void aRaiserWithAUsernameInsteadOfAnEmailGetsNoRaiserMailButTheNextActorIsNotSkipped() {
        Indent i = store(32, atRmStage(RAISER));
        i.getEmployee().setEmail("rjones");                       // local-login username, not name@domain
        signIn(RM, "SUPERVISOR");
        service.l1Approve(32, new L1ApprovalRequest("ok", null), email(RM));

        verifyActionMail(32, List.of(HOD_MAIL), null);            // the HOD still hears about it
        verifyNoRaiserMail();
        assertEquals(3, i.getApprovedStatus().getId());           // and the action itself went through
    }

    @Test
    void aRaiserWithAUsernameGetsNoRejectOrStatusMailEither() {
        Indent i = store(33, atRmStage(RAISER));
        i.getEmployee().setEmail("rjones");
        signIn(RM, "SUPERVISOR");
        service.rejectIndent(33, email(RM), "no");
        verify(emailService, never()).sendEmailFromTemplate(eq("INDENT_L1_REJECTED"), anyMap(), anyString(), any(),
                anyString(), anyString());
        assertEquals(2, i.getApprovedStatus().getId());           // rejected anyway
    }

    // ================================================================== a mail failure never blocks the action

    @Test
    void aMailFailureNeverBlocksAnApproval() {
        Indent i = store(34, atRmStage(RAISER));
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyString(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyList(), any(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        signIn(RM, "SUPERVISOR");
        service.l1Approve(34, new L1ApprovalRequest("ok", null), email(RM));
        assertEquals(3, i.getApprovedStatus().getId());           // approved despite both mails failing
    }

    @Test
    void aMailFailureNeverBlocksASubmit() {
        Indent i = store(35, indent(RAISER, 1, 1, 1, 1));
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyString(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyList(), any(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        signIn(RAISER, "USER");
        service.submitIndent(35, email(RAISER));
        assertEquals(2, i.getStatus().getId());                   // submitted
    }
}
