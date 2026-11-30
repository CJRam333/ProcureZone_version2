package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import org.springframework.test.util.ReflectionTestUtils;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.common.exception.ResourceNotFoundException;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.dto.CreateIndentRequest;
import com.nslindia.procurezone.indent.dto.IndentDetailRequest;
import com.nslindia.procurezone.indent.dto.L1ApprovalRequest;
import com.nslindia.procurezone.indent.dto.L2ApprovalRequest;
import com.nslindia.procurezone.indent.dto.UpdateIndentRequest;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

import jakarta.persistence.EntityManager;

/**
 * Owner rule 2026-11-29 on the indent endpoints: create, update and the RM / HOD adjust accept whole numbers of at
 * least 1 and refuse everything else before anything is changed. Repositories are mocks; there is no database.
 *
 * <p>Create and update have a long road behind the quantity check; with mocks a request that PASSES the check ends
 * in {@link ResourceNotFoundException} ("User not found"), which is how these tests tell "accepted" from "refused".
 */
class IndentWholeQuantityTest {

    private IndentRepository indentRepository;
    private EmployeeRepository employeeRepository;
    private IndentService service;

    @BeforeEach
    void setUp() {
        indentRepository = mock(IndentRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        when(indentRepository.save(org.mockito.ArgumentMatchers.any(Indent.class))).thenAnswer(inv -> inv.getArgument(0));
        EmployeeReportingRepository reportingRepository = mock(EmployeeReportingRepository.class);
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
        ReflectionTestUtils.setField(service, "entityManager", mock(EntityManager.class));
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

    private static IndentDetailRequest line(String quantity) {
        return new IndentDetailRequest(7, null, 1, new BigDecimal(quantity), null, null, null, null, "p", null, null);
    }

    private static IndentDetailRequest lineWith(String quantity, String rm, String dept) {
        return new IndentDetailRequest(7, null, 1, new BigDecimal(quantity), rm == null ? null : new BigDecimal(rm),
                dept == null ? null : new BigDecimal(dept), null, null, "p", null, null);
    }

    private static CreateIndentRequest create(IndentDetailRequest... lines) {
        return new CreateIndentRequest(null, null, null, null, null, "c", null, List.of(lines));
    }

    private Indent stored(int id, Indent i) {
        ReflectionTestUtils.setField(i, "id", id);
        IndentDetail d = new IndentDetail();
        ReflectionTestUtils.setField(d, "id", 5);
        d.setQuantity(BigDecimal.valueOf(20));
        i.addDetail(d);
        when(indentRepository.findById(id)).thenReturn(Optional.of(i));
        return i;
    }

    // ------------------------------------------------------------------ create

    @Test
    void createAcceptsOneTwoAndTen() {
        // no sign-in: the employee lookup that follows the quantity check finds nobody, which proves the check passed
        for (String q : new String[] { "1", "2", "10", "3.0" }) {
            Exception e = assertThrows(ResourceNotFoundException.class,
                    () -> service.createIndent(create(line(q)), email(RAISER)), q);
            assertTrue(e.getMessage().startsWith("User not found"), q + " passed the check and moved on");
        }
    }

    @Test
    void createRefusesZeroFractionsAndNegativesBeforeAnyLookupOrSave() {
        for (String q : new String[] { "0", "0.01", "2.5", "4.01", "-1" }) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> service.createIndent(create(line(q)), email(RAISER)), q);
            assertTrue(e.getMessage().startsWith("Quantity must be a whole number"), q + ": " + e.getMessage());
        }
        verify(indentRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void createNamesTheBadLine() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.createIndent(create(line("3"), line("2.5")), email(RAISER)));
        assertTrue(e.getMessage().contains("line 2"), e.getMessage());
    }

    @Test
    void createAlsoChecksAnRmOrDeptQuantityCarriedOnTheRequest() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.createIndent(create(lineWith("3", "1.5", null)), email(RAISER))).getMessage()
                .startsWith("RM quantity must be a whole number"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.createIndent(create(lineWith("3", null, "0.5")), email(RAISER))).getMessage()
                .startsWith("Dept quantity must be a whole number"));
    }

    // ------------------------------------------------------------------ update (draft only)

    @Test
    void updateAcceptsWholeAndRefusesFractionsWithoutClearingTheExistingLines() {
        Indent draft = stored(11, indent(RAISER, 1, 1, 1, 1));
        draft.getStatus().setName("Draft");

        Exception ok = assertThrows(ResourceNotFoundException.class, () -> service.updateIndent(11,
                new UpdateIndentRequest(null, null, null, null, null, null, null, List.of(line("2"))), email(RAISER)));
        assertTrue(ok.getMessage().startsWith("User not found"));

        for (String q : new String[] { "0", "0.01", "2.5", "4.01", "-1" }) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.updateIndent(11,
                    new UpdateIndentRequest(null, null, null, null, null, null, null, List.of(line(q))), email(RAISER)), q);
            assertTrue(e.getMessage().startsWith("Quantity must be a whole number"), q + ": " + e.getMessage());
        }
        assertEquals(1, draft.getDetails().size(), "the saved line was not cleared by a refused update");
        verify(indentRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    // ------------------------------------------------------------------ RM adjust

    @Test
    void rmAdjustAcceptsOneTwoAndTen() {
        for (String q : new String[] { "1", "2", "10" }) {
            Indent i = stored(24, atRmStage(RAISER));
            signIn(RM, "SUPERVISOR");
            assertDoesNotThrow(() -> service.l1Approve(24,
                    new L1ApprovalRequest("ok", List.of(new L1ApprovalRequest.LineItemAdjustment(5, new BigDecimal(q), null))),
                    email(RM)), q);
            assertEquals(0, new BigDecimal(q).compareTo(i.getDetails().get(0).getRmQuantity()), q);
        }
    }

    @Test
    void rmAdjustRefusesZeroFractionsAndNegatives() {
        for (String q : new String[] { "0", "0.01", "2.5", "4.01", "-1" }) {
            Indent i = stored(24, atRmStage(RAISER));
            signIn(RM, "SUPERVISOR");
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.l1Approve(24,
                    new L1ApprovalRequest("ok", List.of(new L1ApprovalRequest.LineItemAdjustment(5, new BigDecimal(q), null))),
                    email(RM)), q);
            assertTrue(e.getMessage().startsWith("RM quantity must be a whole number"), q + ": " + e.getMessage());
            assertEquals(null, i.getDetails().get(0).getRmQuantity(), q + ": nothing was applied");
        }
    }

    // ------------------------------------------------------------------ HOD adjust

    @Test
    void hodAdjustAcceptsOneTwoAndTen() {
        for (String q : new String[] { "1", "2", "10" }) {
            Indent i = stored(25, atHodStage(RAISER, RM));
            signIn(HOD, "DEPTHEAD");
            assertDoesNotThrow(() -> service.l2Approve(25,
                    new L2ApprovalRequest("ok", List.of(new L2ApprovalRequest.LineItemAdjustment(5, new BigDecimal(q), null))),
                    email(HOD)), q);
            assertEquals(0, new BigDecimal(q).compareTo(i.getDetails().get(0).getDeptQuantity()), q);
        }
    }

    @Test
    void hodAdjustRefusesZeroFractionsAndNegatives() {
        for (String q : new String[] { "0", "0.01", "2.5", "4.01", "-1" }) {
            Indent i = stored(25, atHodStage(RAISER, RM));
            signIn(HOD, "DEPTHEAD");
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.l2Approve(25,
                    new L2ApprovalRequest("ok", List.of(new L2ApprovalRequest.LineItemAdjustment(5, new BigDecimal(q), null))),
                    email(HOD)), q);
            assertTrue(e.getMessage().startsWith("Dept quantity must be a whole number"), q + ": " + e.getMessage());
            assertEquals(null, i.getDetails().get(0).getDeptQuantity(), q + ": nothing was applied");
        }
    }

    @Test
    void theRefusalIsAnIllegalArgumentExceptionWhichTheRestHandlerAnswersWith400() {
        // RestExceptionHandler.handleIllegalArgument is @ResponseStatus(BAD_REQUEST); assert the type it is keyed on
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.createIndent(create(line("2.5")), email(RAISER)));
        assertInstanceOf(IllegalArgumentException.class, e);
    }
}
