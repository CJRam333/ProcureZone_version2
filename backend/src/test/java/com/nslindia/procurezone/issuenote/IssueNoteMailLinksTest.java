package com.nslindia.procurezone.issuenote;

import static com.nslindia.procurezone.issuenote.IssueNoteFixtures.*;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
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

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.IndentApprovalGuard;
import com.nslindia.procurezone.issuenote.dto.ApproveIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.CreateIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.IssueGoodsRequest;
import com.nslindia.procurezone.issuenote.dto.RejectIssueNoteRequest;
import com.nslindia.procurezone.issuenote.dto.ReturnIssueNoteRequest;
import com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository;
import com.nslindia.procurezone.notification.service.EmailService;
import com.nslindia.procurezone.notification.service.WorkflowRecipientResolver;
import com.nslindia.procurezone.repository.CompanyEmployeeRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

/**
 * Mail-links feature, issue-note side: recipients per event BEFORE and AFTER. The next actor (RM, Stores) gets
 * ISSUE_NOTE_ACTION_REQUIRED (or ISSUE_NOTE_AUTO_TO_STORES for a Supervisor's / HOD's own note), the raiser gets
 * ISSUE_NOTE_RAISER_UPDATE on created / RM approved / returned and their own existing mail on RM-rejected /
 * issued / Stores-rejected. No duplicates, no raiser mail without a valid address, and a failure never blocks.
 * The link is added inside EmailService (EmailLinkRenderTest). Mocks only.
 */
class IssueNoteMailLinksTest {

    private static final String RAISER_MAIL = "raiser@test.local";
    private static final String RM_MAIL = "rm@test.local";
    private static final String STORES_MAIL = "stores@test.local";

    private IssueNoteRepository issueNoteRepository;
    private EmployeeRepository employeeRepository;
    private EmailService emailService;
    private WorkflowRecipientResolver resolver;
    private IssueNoteService service;

    @BeforeEach
    void setUp() {
        issueNoteRepository = mock(IssueNoteRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        emailService = mock(EmailService.class);
        resolver = mock(WorkflowRecipientResolver.class);
        EmployeeReportingRepository reporting = mock(EmployeeReportingRepository.class);
        standardHierarchy(reporting);
        CompanyPlantMaterialMapRepository stock = mock(CompanyPlantMaterialMapRepository.class);
        when(stock.sumQuantityByMaterial(anyInt())).thenReturn(Optional.of(BigDecimal.valueOf(100)));
        when(issueNoteRepository.findLatestIssueNoteNumbers(any())).thenReturn(List.of("1100202000900"));
        when(issueNoteRepository.save(any(IssueNote.class))).thenAnswer(inv -> {
            IssueNote n = inv.getArgument(0);
            if (n.getId() == null) {
                n.setId(777);
            }
            return n;
        });
        when(resolver.procurementEmails()).thenReturn(List.of(STORES_MAIL));
        when(resolver.reportingManagerEmail(anyInt())).thenReturn(Optional.of(RM_MAIL));
        Employee rm = employee(RM, "Ravi RM", RM_MAIL);
        when(resolver.reportingManager(anyInt())).thenReturn(Optional.of(rm));
        employee(RAISER, "Rani Raiser", RAISER_MAIL);
        employee(SUP_RAISER, "Sunita Supervisor", "sunita@test.local");
        employee(HOD, "Hari HOD", "hari@test.local");
        employee(STORES, "Sam Stores", STORES_MAIL);
        service = new IssueNoteService(issueNoteRepository, mock(AuditService.class), emailService, resolver,
                employeeRepository, reporting, mock(CompanyEmployeeRepository.class), stock,
                mock(com.nslindia.procurezone.masterdata.repository.CompanyRepository.class),
                mock(com.nslindia.procurezone.masterdata.repository.DepartmentRepository.class),
                mock(com.nslindia.procurezone.masterdata.repository.SectionRepository.class),
                mock(com.nslindia.procurezone.masterdata.PlantRepository.class),
                mock(com.nslindia.procurezone.masterdata.repository.MaterialRepository.class),
                new IssueNoteApprovalGuard(new IndentApprovalGuard(reporting)),
                mock(IssueNoteDetailQtyAuditRepository.class));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private Employee employee(int empNo, String name, String mail) {
        Employee e = new Employee();
        e.setEmployeeNumber(empNo);
        e.setFullName(name);
        e.setEmail(mail);
        when(employeeRepository.findById(empNo)).thenReturn(Optional.of(e));
        return e;
    }

    private void signIn(int empNo, String... roles) {
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, "emp" + empNo, "Emp " + empNo,
                "emp" + empNo + "@test.local", Set.of(roles), true, false, false, false, null, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.authorities()));
    }

    private IssueNote store(IssueNote n) {
        when(issueNoteRepository.findById(n.getId())).thenReturn(Optional.of(n));
        return n;
    }

    private static CreateIssueNoteRequest request() {
        return new CreateIssueNoteRequest(null, null, null, null, null, "p", "c",
                List.of(new CreateIssueNoteRequest.IssueNoteLineItem(7, null, BigDecimal.valueOf(5), null, "p", null)));
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> vars() {
        return ArgumentCaptor.forClass(Map.class);
    }

    private Map<String, Object> verifyRaiserMail(int id, String to) {
        ArgumentCaptor<Map<String, Object>> v = vars();
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_RAISER_UPDATE"), v.capture(), eq(to), isNull(),
                eq("ISSUE_NOTE"), eq(String.valueOf(id)));
        return v.getValue();
    }

    private void verifyNoRaiserMail() {
        verify(emailService, never()).sendEmailFromTemplate(eq("ISSUE_NOTE_RAISER_UPDATE"), anyMap(), anyString(), any(),
                anyString(), anyString());
    }

    // ================================================================== created

    @Test
    void aUsersNoteMailsTheRmAndTellsTheRaiserWhoHoldsIt() {
        signIn(RAISER, "USER");
        service.createIssueNote(request(), RAISER);

        ArgumentCaptor<Map<String, Object>> toRm = vars();
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_ACTION_REQUIRED"), toRm.capture(),
                eq(List.of(RM_MAIL)), isNull(), isNull(), eq("ISSUE_NOTE"), eq("777"));
        assertEquals("Rani Raiser", toRm.getValue().get("raisedBy"));
        assertTrue(toRm.getValue().get("message").toString().contains("Rani Raiser raised issue note"));

        Map<String, Object> toRaiser = verifyRaiserMail(777, RAISER_MAIL);
        assertEquals("waiting for Ravi RM", toRaiser.get("subjectSuffix"));
        assertEquals("Ravi RM (Reporting Manager)", toRaiser.get("holder"));
    }

    @Test
    void aSupervisorsOwnNoteMailsStoresAndTheyAreNoLongerCopiedBecauseTheyHaveTheirOwnMail() {
        signIn(SUP_RAISER, "SUPERVISOR");
        service.createIssueNote(request(), SUP_RAISER);

        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_AUTO_TO_STORES"), anyMap(), eq(List.of(STORES_MAIL)),
                isNull(), isNull(), eq("ISSUE_NOTE"), eq("777"));
        Map<String, Object> toRaiser = verifyRaiserMail(777, "sunita@test.local");
        assertEquals("waiting for Stores", toRaiser.get("subjectSuffix"));
    }

    // ================================================================== RM approved

    @Test
    void anRmApprovalMailsStoresWithRealNamesAndTellsTheRaiser() {
        IssueNote n = store(atRm(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rmApprove(n.getId(), new ApproveIssueNoteRequest("ok", null), RM);

        ArgumentCaptor<Map<String, Object>> toStores = vars();
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_ACTION_REQUIRED"), toStores.capture(),
                eq(List.of(STORES_MAIL)), isNull(), isNull(), eq("ISSUE_NOTE"), eq(String.valueOf(n.getId())));
        assertTrue(toStores.getValue().get("message").toString().contains("Ravi RM (Reporting Manager) approved"),
                "a name, not 'User #200'");
        Map<String, Object> toRaiser = verifyRaiserMail(n.getId(), RAISER_MAIL);
        assertEquals("approved by RM, waiting for Stores", toRaiser.get("subjectSuffix"));
    }

    // ================================================================== rejected / issued (raiser's own mail)

    @Test
    void rejectsAndIssueGiveTheRaiserTheirOwnMailOnly() {
        IssueNote a = store(atRm(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rmReject(a.getId(), new RejectIssueNoteRequest("no"), RM);
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_RM_REJECTED"), anyMap(), eq(RAISER_MAIL), isNull(),
                eq("ISSUE_NOTE"), eq(String.valueOf(a.getId())));

        IssueNote b = store(atStores(RAISER));
        signIn(STORES, "PROCUREMENT");
        service.issueGoods(b.getId(), new IssueGoodsRequest("done"), STORES);
        ArgumentCaptor<Map<String, Object>> issued = vars();
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_ISSUED"), issued.capture(), eq(RAISER_MAIL), isNull(),
                eq("ISSUE_NOTE"), eq(String.valueOf(b.getId())));
        assertEquals("Sam Stores", issued.getValue().get("issuedByName"));

        IssueNote c = atStores(RAISER);
        c.setId(5003);                                                 // a different note from the one just issued
        store(c);
        service.rejectByStores(c.getId(), new RejectIssueNoteRequest("no stock"), STORES);
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_STORES_REJECTED"), anyMap(), eq(RAISER_MAIL), isNull(),
                eq("ISSUE_NOTE"), eq(String.valueOf(c.getId())));
        verifyNoRaiserMail();
    }

    // ================================================================== returned (new)

    @Test
    void aReturnTellsTheRaiser() {
        IssueNote n = store(issued(RAISER));
        signIn(STORES, "PROCUREMENT");
        service.returnIssuedMaterials(n.getId(), new ReturnIssueNoteRequest("damaged on delivery", null), STORES);
        Map<String, Object> toRaiser = verifyRaiserMail(n.getId(), RAISER_MAIL);
        assertEquals("materials returned to Stores", toRaiser.get("subjectSuffix"));
        assertTrue(toRaiser.get("message").toString().contains("damaged on delivery"));
        assertTrue(toRaiser.get("message").toString().contains("Sam Stores"));
    }

    // ================================================================== no duplicate / invalid email / failure

    @Test
    void whenTheRaiserIsAlsoStoresTheyGetOneMailNotTwo() {
        employee(RAISER, "Rani Raiser", STORES_MAIL);                  // the raiser is one of the Stores users
        IssueNote n = store(atRm(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rmApprove(n.getId(), new ApproveIssueNoteRequest("ok", null), RM);
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_ACTION_REQUIRED"), anyMap(), eq(List.of(STORES_MAIL)),
                isNull(), isNull(), eq("ISSUE_NOTE"), eq(String.valueOf(n.getId())));
        verifyNoRaiserMail();
    }

    @Test
    void aRaiserWithAUsernameGetsNoRaiserMailButTheRmIsStillMailed() {
        employee(RAISER, "Rani Raiser", "rani");                       // username, not name@domain
        signIn(RAISER, "USER");
        service.createIssueNote(request(), RAISER);
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_ACTION_REQUIRED"), anyMap(), eq(List.of(RM_MAIL)),
                isNull(), isNull(), eq("ISSUE_NOTE"), eq("777"));
        verifyNoRaiserMail();
    }

    @Test
    void aRaiserWithAUsernameGetsNoIssuedMailEither() {
        employee(RAISER, "Rani Raiser", "rani");
        IssueNote n = store(atStores(RAISER));
        signIn(STORES, "PROCUREMENT");
        service.issueGoods(n.getId(), new IssueGoodsRequest("done"), STORES);
        verify(emailService, never()).sendEmailFromTemplate(eq("ISSUE_NOTE_ISSUED"), anyMap(), anyString(), any(),
                anyString(), anyString());
        assertEquals(8, n.getStatus());                                // issued anyway
    }

    @Test
    void aMailFailureNeverBlocksTheAction() {
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyString(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        when(emailService.sendEmailFromTemplate(anyString(), anyMap(), anyList(), any(), any(), anyString(), anyString()))
                .thenThrow(new RuntimeException("smtp down"));
        IssueNote n = store(atRm(RAISER));
        signIn(RM, "SUPERVISOR");
        service.rmApprove(n.getId(), new ApproveIssueNoteRequest("ok", null), RM);
        assertEquals(3, n.getStatus());                                // approved anyway
    }
}
