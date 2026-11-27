package com.nslindia.procurezone.issuenote;

import static com.nslindia.procurezone.issuenote.IssueNoteFixtures.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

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
import com.nslindia.procurezone.issuenote.dto.CreateIssueNoteRequest;
import com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository;
import com.nslindia.procurezone.masterdata.Department;
import com.nslindia.procurezone.masterdata.repository.DepartmentRepository;
import com.nslindia.procurezone.notification.service.EmailService;
import com.nslindia.procurezone.notification.service.WorkflowRecipientResolver;
import com.nslindia.procurezone.repository.CompanyEmployeeRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

/**
 * Package C item 10: a Supervisor's / HOD's own issue note mails STORES with its own template
 * (ISSUE_NOTE_AUTO_TO_STORES), not the "pending your approval" ISSUE_NOTE_CREATED; the normal-user mail is
 * unchanged; the template migration is data-only. Mocks only.
 */
class IssueNoteStoresMailTest {

    private static final String STORES_MAIL = "stores@test.local";
    private static final String RM_MAIL = "rm@test.local";

    private IssueNoteRepository issueNoteRepository;
    private EmployeeRepository employeeRepository;
    private EmailService emailService;
    private WorkflowRecipientResolver resolver;
    private DepartmentRepository departmentRepository;
    private IssueNoteService service;

    @BeforeEach
    void setUp() {
        issueNoteRepository = mock(IssueNoteRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        emailService = mock(EmailService.class);
        resolver = mock(WorkflowRecipientResolver.class);
        departmentRepository = mock(DepartmentRepository.class);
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
        service = new IssueNoteService(issueNoteRepository, mock(AuditService.class), emailService, resolver,
                employeeRepository, reporting, mock(CompanyEmployeeRepository.class), stock,
                mock(com.nslindia.procurezone.masterdata.repository.CompanyRepository.class), departmentRepository,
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

    private void signIn(int empNo, String name, int deptId, String... roles) {
        Employee e = new Employee();
        e.setEmployeeNumber(empNo);
        e.setFullName(name);
        e.setEmail("emp" + empNo + "@test.local");
        e.setDepartmentId(deptId);
        when(employeeRepository.findById(empNo)).thenReturn(Optional.of(e));
        Department d = mock(Department.class);
        when(d.getName()).thenReturn("Seed Production");
        when(departmentRepository.findById(deptId)).thenReturn(Optional.of(d));
        UserPrincipal p = new UserPrincipal(1L, empNo, "E" + empNo, "emp" + empNo, name,
                "emp" + empNo + "@test.local", Set.of(roles), true, false, false, false, null, null, List.of());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(p, null, p.authorities()));
    }

    private static CreateIssueNoteRequest request() {
        return new CreateIssueNoteRequest(null, null, null, null, null, "p", "c",
                List.of(new CreateIssueNoteRequest.IssueNoteLineItem(7, null, BigDecimal.valueOf(5), null, "p", null)));
    }

    @SuppressWarnings("unchecked")
    @Test
    void aSupervisorsOwnNoteMailsStoresWithTheDedicatedTemplateAndRealNames() {
        signIn(SUP_RAISER, "Sunita Supervisor", 5, "SUPERVISOR");
        service.createIssueNote(request(), SUP_RAISER);

        ArgumentCaptor<Map<String, Object>> vars = ArgumentCaptor.forClass(Map.class);
        // Mail-links feature: the creator is no longer CC'd (they get their own ISSUE_NOTE_RAISER_UPDATE instead).
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_AUTO_TO_STORES"), vars.capture(),
                eq(List.of(STORES_MAIL)), isNull(), isNull(),
                eq("ISSUE_NOTE"), eq("777"));
        assertEquals("Sunita Supervisor", vars.getValue().get("raisedBy"));      // a name, not "User #110"
        assertEquals("Seed Production", vars.getValue().get("department"));      // a name, not "Dept #5"
        assertTrue(vars.getValue().containsKey("issueNoteNumber"));
        assertTrue(vars.getValue().containsKey("issueDate"));
        // and the "pending your approval" template is NOT used for this case
        verify(emailService, never()).sendEmailFromTemplate(eq("ISSUE_NOTE_CREATED"), anyMap(), anyList(), any(),
                any(), anyString(), anyString());
    }

    @Test
    void anHodsOwnNoteUsesTheSameStoresTemplate() {
        signIn(HOD, "Hari HOD", 5, "DEPTHEAD");
        service.createIssueNote(request(), HOD);
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_AUTO_TO_STORES"), anyMap(), eq(List.of(STORES_MAIL)),
                any(), isNull(), eq("ISSUE_NOTE"), eq("777"));
    }

    @Test
    void aNormalUsersNoteStillMailsTheRmButWithTheActionRequiredTemplate() {
        // Mail-links feature: same recipient (the RM), new wording that names the raiser; ISSUE_NOTE_CREATED is
        // no longer used (its text could not carry "<raiser> raised ..." and the link).
        signIn(RAISER, "Rani Raiser", 5, "USER");
        service.createIssueNote(request(), RAISER);
        verify(emailService).sendEmailFromTemplate(eq("ISSUE_NOTE_ACTION_REQUIRED"), anyMap(), eq(List.of(RM_MAIL)),
                isNull(), isNull(), eq("ISSUE_NOTE"), eq("777"));
        verify(emailService, never()).sendEmailFromTemplate(eq("ISSUE_NOTE_AUTO_TO_STORES"), anyMap(), anyList(),
                any(), any(), anyString(), anyString());
    }

    // ---- the migration is data-only and idempotent ---------------------------------------------------

    @Test
    void theTemplateMigrationIsInsertOnlyAndIdempotent() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V62__add_issue_note_auto_to_stores_template.sql"));
        String code = sql.replaceAll("(?m)^\\s*--.*$", "");                     // ignore comments
        assertTrue(code.contains("INSERT INTO tbl_email_template"));
        assertTrue(code.contains("WHERE NOT EXISTS"), "must be guarded so a second run inserts nothing");
        assertTrue(code.contains("ISSUE_NOTE_AUTO_TO_STORES"));
        assertFalse(code.matches("(?is).*\\b(ALTER|DROP|UPDATE|DELETE|TRUNCATE|CREATE)\\b.*"), "data-only: INSERT only");
        assertFalse(code.matches("(?is).*\\b(CONSTRAINT|UNIQUE|FOREIGN\\s+KEY|CHECK\\s*\\()\\b?.*"), "no constraints");
    }

    @Test
    void noMigrationAfterV60AddsAConstraintOrKey() throws Exception {
        // Package C safety rule: UAT data still has violating rows, so a constraint in a startup migration would
        // take the app down. DDL proposals live in docs/investigation/dq/constraints/ as files only.
        try (Stream<Path> files = Files.list(Path.of("src/main/resources/db/migration"))) {
            for (Path f : files.filter(p -> p.getFileName().toString().matches("V(6[2-9]|[7-9]\\d|\\d{3,})__.*\\.sql")).toList()) {
                String code = Files.readString(f).replaceAll("(?m)^\\s*--.*$", "");
                assertFalse(code.matches("(?is).*\\b(ADD\\s+CONSTRAINT|UNIQUE|FOREIGN\\s+KEY|CHECK\\s*\\(|ADD\\s+(UNIQUE\\s+)?(KEY|INDEX))\\b.*"),
                        f.getFileName() + " adds a constraint / key");
            }
        }
    }
}
