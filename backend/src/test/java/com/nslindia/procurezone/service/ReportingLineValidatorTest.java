package com.nslindia.procurezone.service;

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

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.nslindia.procurezone.dto.CreateEmployeeReportingRequest;
import com.nslindia.procurezone.dto.UpdateEmployeeReportingRequest;
import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.identity.EmployeeRole;
import com.nslindia.procurezone.identity.EmployeeRoleRepository;
import com.nslindia.procurezone.identity.Role;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;

/**
 * Package C item 1: the reporting-line rules, one test per rule (negative AND positive), at the validator
 * and through the admin reporting service. No database.
 *
 * Cast: USER 100, RM 200 (no Department Head role), HOD 300 (Department Head, top), OTHER_HOD 310,
 * LONE 400 (no manager, no role), BADMGR 250 (manages RM2 but is not a Department Head).
 */
class ReportingLineValidatorTest {

    private static final int USER = 100, RM = 200, HOD = 300, OTHER_HOD = 310, LONE = 400, BADMGR = 250;

    private EmployeeReportingRepository reporting;
    private EmployeeRoleRepository roles;
    private EmployeeRepository employees;
    private ReportingLineValidator validator;

    private static EmployeeReporting row(int id, int sub, int sup, int status) {
        EmployeeReporting r = new EmployeeReporting();
        r.setId(id);
        r.setSubordinateEmployeeNumber(sub);
        r.setSupervisorEmployeeNumber(sup);
        r.setStatus(status);
        return r;
    }

    private void giveRole(int emp, String code) {
        Role role = new Role();
        role.setCode(code);
        EmployeeRole er = new EmployeeRole();
        er.setRole(role);
        er.setStatus(1);
        when(roles.findByEmployee_EmployeeNumberAndStatus(emp, 1)).thenReturn(List.of(er));
    }

    @BeforeEach
    void setUp() {
        reporting = mock(EmployeeReportingRepository.class);
        roles = mock(EmployeeRoleRepository.class);
        employees = mock(EmployeeRepository.class);
        when(employees.existsById(anyInt())).thenReturn(true);
        when(employees.findById(anyInt())).thenAnswer(inv -> {
            Employee e = new Employee();
            e.setEmployeeNumber(inv.getArgument(0));
            return Optional.of(e);
        });
        when(roles.findByEmployee_EmployeeNumberAndStatus(anyInt(), anyInt())).thenReturn(List.of());
        giveRole(HOD, "Department Head");
        giveRole(OTHER_HOD, "Department Head");
        // standard chain: RM 200 -> HOD 300 (top). USER 100 has no reports; RM manages USER.
        when(reporting.findActiveSupervisorRows(anyInt())).thenReturn(List.of());
        when(reporting.findActiveSupervisorRows(RM)).thenReturn(List.of(row(1, RM, HOD, 1)));
        when(reporting.findSubordinateNumbers(anyInt())).thenReturn(List.of());
        when(reporting.findSubordinateNumbers(RM)).thenReturn(List.of(USER));
        validator = new ReportingLineValidator(reporting, roles, employees);
    }

    private IllegalArgumentException rejected(int sub, int sup) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> validator.validateAssignment(sub, sup));
        assertTrue(e.getMessage().startsWith("Reporting-line rule:"), e.getMessage());
        return e;
    }

    // ---------------------------------------------------------------- rule 1: no self-reporting
    @Test
    void nobodyReportsToThemselves() {
        assertTrue(rejected(USER, USER).getMessage().contains("cannot report to themselves"));
    }

    // ---------------------------------------------------------------- the manager must exist
    @Test
    void theManagerMustExist() {
        when(employees.existsById(999)).thenReturn(false);
        assertTrue(rejected(USER, 999).getMessage().contains("does not exist"));
    }

    // ---------------------------------------------------------------- rule 3: a supervisor must have an HOD holding Department Head
    @Test
    void aUserCanReportToAnRmWhoHasAnHod() {
        assertDoesNotThrow(() -> validator.validateAssignment(USER, RM));
    }

    @Test
    void aSupervisorMayReportDirectlyToAnHod() {
        assertDoesNotThrow(() -> validator.validateAssignment(USER, HOD));
    }

    @Test
    void anRmWithNoManagerIsRefused() {
        // 400 has no manager and is not a Department Head: user 100 would have no HOD
        assertTrue(rejected(USER, LONE).getMessage().contains("has no manager"));
    }

    @Test
    void anRmWhoseManagerIsNotADepartmentHeadIsRefused() {
        when(reporting.findActiveSupervisorRows(RM)).thenReturn(List.of(row(1, RM, BADMGR, 1)));   // 250 holds no role
        assertTrue(rejected(USER, RM).getMessage().contains("does not hold the Department Head role"));
    }

    @Test
    void anRmWithTwoManagersIsRefused() {
        when(reporting.findActiveSupervisorRows(RM)).thenReturn(List.of(row(1, RM, HOD, 1), row(2, RM, OTHER_HOD, 1)));
        assertTrue(rejected(USER, RM).getMessage().contains("2 active managers"));
    }

    // ---------------------------------------------------------------- rule 4: no loops
    @Test
    void loopsAreRefused() {
        // chain 520 -> 510 -> 500: making 500 report to 520 closes the loop
        when(reporting.findActiveSupervisorRows(520)).thenReturn(List.of(row(5, 520, 510, 1)));
        when(reporting.findActiveSupervisorRows(510)).thenReturn(List.of(row(6, 510, 500, 1)));
        assertTrue(rejected(500, 520).getMessage().contains("reporting loop"));
    }

    // ---------------------------------------------------------------- rule 5: depth exactly user -> RM -> HOD
    @Test
    void aDepartmentHeadCannotReportToAnyone() {
        assertTrue(rejected(HOD, OTHER_HOD).getMessage().contains("top of the reporting chain"));
    }

    @Test
    void anHodAboveTheRmMustItselfBeTheTop() {
        when(reporting.hasSupervisor(HOD)).thenReturn(true);   // HOD reports to someone: depth would exceed 3
        assertTrue(rejected(USER, RM).getMessage().contains("itself reports to someone"));
    }

    @Test
    void someoneWhoManagesOthersMustReportToAnHodNotToAPlainUser() {
        // RM 200 manages USER; making RM report to LONE (not a Department Head) adds a layer
        assertTrue(rejected(RM, LONE).getMessage().contains("must be a Department Head"));
        assertDoesNotThrow(() -> validator.validateAssignment(RM, OTHER_HOD));
    }

    // ---------------------------------------------------------------- removal keeps an RM under an HOD
    @Test
    void anRmWithAnActiveTeamCannotLoseTheirHod() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> validator.validateRemoval(RM));
        assertTrue(e.getMessage().contains("must keep an HOD"));
        assertDoesNotThrow(() -> validator.validateRemoval(USER));            // no team
        when(reporting.findSubordinateNumbers(HOD)).thenReturn(List.of(RM));
        assertDoesNotThrow(() -> validator.validateRemoval(HOD));             // an HOD is the top anyway
    }

    // ---------------------------------------------------------------- unrelated bad rows never block a save
    @Test
    void anUnrelatedBadRowElsewhereDoesNotBlockTheSave() {
        when(reporting.findActiveSupervisorRows(LONE)).thenReturn(List.of(row(9, LONE, LONE, 1), row(10, LONE, HOD, 1)));
        assertDoesNotThrow(() -> validator.validateAssignment(USER, RM));
    }

    // ================================================================ through the admin reporting service

    private EmployeeReportingService service() {
        return new EmployeeReportingService(reporting, validator);
    }

    @Test
    void createRefusesAnInvalidLineAndWritesNothing() {
        CreateEmployeeReportingRequest bad = new CreateEmployeeReportingRequest(USER, LONE, null, 1);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service().createReportingRelationship(bad));
        assertTrue(e.getMessage().contains("has no manager"));
        verify(reporting, never()).save(any());
        verify(reporting, never()).deactivateActiveSupervisors(anyInt());
    }

    @Test
    void createAcceptsAValidLineAndRetiresTheOldManager() {
        when(reporting.save(any(EmployeeReporting.class))).thenAnswer(inv -> inv.getArgument(0));
        service().createReportingRelationship(new CreateEmployeeReportingRequest(USER, RM, null, 1));
        verify(reporting).deactivateActiveSupervisors(USER);
        verify(reporting).save(any(EmployeeReporting.class));
    }

    @Test
    void createRefusesSelfReportingThroughTheServiceToo() {
        assertThrows(RuntimeException.class,
                () -> service().createReportingRelationship(new CreateEmployeeReportingRequest(USER, USER, null, 1)));
        verify(reporting, never()).save(any());
    }

    @Test
    void updateCannotReactivateARowWhileAnotherManagerIsActive() {
        EmployeeReporting inactive = row(7, USER, RM, 0);
        when(reporting.findById(7)).thenReturn(Optional.of(inactive));
        when(reporting.findActiveSupervisorRows(USER)).thenReturn(List.of(row(8, USER, HOD, 1)));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service().updateReportingRelationship(7, new UpdateEmployeeReportingRequest(null, null, 1)));
        assertTrue(e.getMessage().contains("already has another active manager"), e.getMessage());
        verify(reporting, never()).save(any());
    }

    @Test
    void updateToAnInvalidManagerIsRefused() {
        EmployeeReporting active = row(7, USER, RM, 1);
        when(reporting.findById(7)).thenReturn(Optional.of(active));
        when(reporting.findActiveSupervisorRows(USER)).thenReturn(List.of(active));
        assertThrows(IllegalArgumentException.class,
                () -> service().updateReportingRelationship(7, new UpdateEmployeeReportingRequest(LONE, null, null)));
        verify(reporting, never()).save(any());
    }

    @Test
    void deleteCannotStripAnRmOfTheirHod() {
        EmployeeReporting rmRow = row(1, RM, HOD, 1);
        when(reporting.findById(1)).thenReturn(Optional.of(rmRow));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service().deleteReportingRelationship(1));
        assertTrue(e.getMessage().contains("must keep an HOD"));
        assertEquals(1, rmRow.getStatus());     // untouched
        verify(reporting, never()).save(any());

        EmployeeReporting userRow = row(2, USER, RM, 1);
        when(reporting.findById(2)).thenReturn(Optional.of(userRow));
        when(reporting.save(any(EmployeeReporting.class))).thenAnswer(inv -> inv.getArgument(0));
        assertDoesNotThrow(() -> service().deleteReportingRelationship(2));
        assertEquals(0, userRow.getStatus());
    }
}
