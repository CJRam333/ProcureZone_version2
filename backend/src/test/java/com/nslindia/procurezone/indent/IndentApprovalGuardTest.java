package com.nslindia.procurezone.indent;

import static com.nslindia.procurezone.indent.ApprovalFixtures.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.indent.IndentApprovalGuard.Stage;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;

/**
 * Package A rules, one test per rule (negative AND positive). Pure unit tests: no database.
 */
class IndentApprovalGuardTest {

    private EmployeeReportingRepository repo;
    private IndentApprovalGuard guard;

    @BeforeEach
    void setUp() {
        repo = Mockito.mock(EmployeeReportingRepository.class);
        standardHierarchy(repo);
        guard = new IndentApprovalGuard(repo);
    }

    private static void assertForbidden(Runnable r) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, r::run);
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    }

    // ------------------------------------------------------------------ stage derivation

    @Test
    void stageIsDerivedFromTheThreeWorkflowColumns() {
        assertEquals(Stage.DRAFT, IndentApprovalGuard.stageOf(indent(RAISER, 1, 1, 1, 1)));
        assertEquals(Stage.RM, IndentApprovalGuard.stageOf(indent(RAISER, 2, 1, 1, 1)));
        // HOD stage whether the old smart route left S=3 or the detail page kept S=2
        assertEquals(Stage.HOD, IndentApprovalGuard.stageOf(indent(RAISER, 2, 3, 1, 1)));
        assertEquals(Stage.HOD, IndentApprovalGuard.stageOf(indent(RAISER, 3, 3, 1, 1)));
        assertEquals(Stage.PROCUREMENT, IndentApprovalGuard.stageOf(indent(RAISER, 3, 3, 4, 4)));
        assertEquals(Stage.PROCUREMENT, IndentApprovalGuard.stageOf(indent(RAISER, 3, 3, 4, 7)));
        // terminal: rejected S=4, RM rejected A=2 / A=4, HOD rejected F=2
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(indent(RAISER, 4, 4, 1, 1)));
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(indent(RAISER, 2, 2, 1, 1)));
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(indent(RAISER, 2, 4, 1, 1)));
        assertEquals(Stage.TERMINAL, IndentApprovalGuard.stageOf(indent(RAISER, 2, 3, 2, 2)));
        // on hold / unknown combinations have no approval stage
        assertEquals(Stage.UNKNOWN, IndentApprovalGuard.stageOf(indent(RAISER, 7, 1, 1, 1)));
        assertEquals(Stage.UNKNOWN, IndentApprovalGuard.stageOf(indent(RAISER, 7, 3, 1, 1)));
        Indent nulls = indent(RAISER, 2, 1, 1, 1);
        nulls.setFinalStatus(null);
        assertEquals(Stage.UNKNOWN, IndentApprovalGuard.stageOf(nulls));
    }

    // ------------------------------------------------------------------ the eight Package A rules

    /** Rule 1: an RM acts at the HOD stage -> rejected; an indent waiting for the HOD is isolated from the RM. */
    @Test
    void rmCannotActAtTheHodStage() {
        Indent waitingForHod = atHodStage(RAISER, RM);
        // as an RM-stage action: wrong stage (400)
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(waitingForHod, RM, roles("SUPERVISOR"), Stage.RM));
        // as an HOD-stage action: the RM lacks DEPTHEAD (403)
        assertForbidden(() -> guard.assertCanActOn(waitingForHod, RM, roles("SUPERVISOR"), Stage.HOD));
        // smart route (RM/HOD allowed): still refused
        assertForbidden(() -> guard.assertCanActAtCurrentStage(waitingForHod, RM, roles("SUPERVISOR"), Stage.RM, Stage.HOD));
        // even an RM who ALSO holds DEPTHEAD is refused: they are not the manager of the RM-stage approver
        assertForbidden(() -> guard.assertCanActOn(waitingForHod, RM, roles("SUPERVISOR", "DEPTHEAD"), Stage.HOD));
    }

    /** Rule 2: an HOD approving a raiser outside his chain -> rejected, even via direct URL. */
    @Test
    void hodOutsideTheChainIsRejected() {
        Indent mine = atHodStage(RAISER, RM);
        assertForbidden(() -> guard.assertCanActOn(mine, OTHER_HOD, roles("DEPTHEAD"), Stage.HOD));
        assertForbidden(() -> guard.assertCanActAtCurrentStage(mine, OTHER_HOD, roles("DEPTHEAD"), Stage.RM, Stage.HOD));
        // the real HOD passes
        assertDoesNotThrow(() -> guard.assertCanActOn(mine, HOD, roles("DEPTHEAD"), Stage.HOD));
    }

    /** Rule 3: ADMIN-only approves -> rejected, at every stage. */
    @Test
    void adminAloneNeverApproves() {
        for (String adminRole : new String[] { "ADMIN", "SUPERADMIN" }) {
            assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), ADMIN_USER, roles(adminRole), Stage.RM));
            assertForbidden(() -> guard.assertCanActOn(atHodStage(RAISER, RM), ADMIN_USER, roles(adminRole), Stage.HOD));
            assertForbidden(() -> guard.assertCanActOn(atProcurementStage(RAISER, RM), ADMIN_USER, roles(adminRole), Stage.PROCUREMENT));
            assertFalse(guard.canActAtCurrentStage(atRmStage(RAISER), ADMIN_USER, roles(adminRole), Stage.RM, Stage.HOD));
        }
    }

    /** Rule 4: the raiser approves their own indent at any stage -> rejected. */
    @Test
    void raiserCannotActOnTheirOwnIndentAtAnyStage() {
        // give the raiser EVERY role so only the self-check can stop them
        var all = roles("SUPERVISOR", "DEPTHEAD", "PROCUREMENT", "ADMIN");
        assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), RAISER, all, Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(atHodStage(RAISER, RM), RAISER, all, Stage.HOD));
        assertForbidden(() -> guard.assertCanActOn(atProcurementStage(RAISER, RM), RAISER, all, Stage.PROCUREMENT));
        // createdBy different from employee: either one counts as "the raiser"
        Indent onBehalf = atRmStage(RAISER);
        onBehalf.setCreatedBy(emp(RM));
        assertForbidden(() -> guard.assertCanActOn(onBehalf, RM, roles("SUPERVISOR"), Stage.RM));
    }

    /** Rule 5: a Supervisor pushes a procurement-stage indent -> rejected. */
    @Test
    void supervisorCannotTouchAProcurementStageIndent() {
        Indent withProcurement = atProcurementStage(RAISER, RM);
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(withProcurement, RM, roles("SUPERVISOR"), Stage.RM));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(withProcurement, RM, roles("SUPERVISOR"), Stage.HOD));
        assertForbidden(() -> guard.assertCanActOn(withProcurement, RM, roles("SUPERVISOR"), Stage.PROCUREMENT));
        // reject/request-info paths only allow RM/HOD/PROCUREMENT as stage and still need the right role
        assertForbidden(() -> guard.assertCanActAtCurrentStage(withProcurement, RM, roles("SUPERVISOR"),
                Stage.RM, Stage.HOD, Stage.PROCUREMENT));
        assertFalse(guard.canActAtCurrentStage(withProcurement, RM, roles("SUPERVISOR"), Stage.RM, Stage.HOD));
    }

    /** Rule 6: an RM who is also ADMIN approves someone outside his team -> rejected. */
    @Test
    void rmPlusAdminIsScopedLikeAnRmOnly() {
        var rmAdmin = roles("SUPERVISOR", "ADMIN");
        Indent otherTeam = atRmStage(RAISER);   // RAISER reports to RM(200), not OTHER_RM(210)
        assertForbidden(() -> guard.assertCanActOn(otherTeam, OTHER_RM, rmAdmin, Stage.RM));
        // and his own team still works
        assertDoesNotThrow(() -> guard.assertCanActOn(otherTeam, RM, rmAdmin, Stage.RM));
        // HOD + ADMIN likewise
        var hodAdmin = roles("DEPTHEAD", "ADMIN");
        assertForbidden(() -> guard.assertCanActOn(atHodStage(RAISER, RM), OTHER_HOD, hodAdmin, Stage.HOD));
        assertDoesNotThrow(() -> guard.assertCanActOn(atHodStage(RAISER, RM), HOD, hodAdmin, Stage.HOD));
    }

    /** Rule 7: Plant Manager has no approval power at any stage and no bypass. */
    @Test
    void plantManagerHasNoApprovalPower() {
        var pm = roles("PLANTMANAGER");
        assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), PM_USER, pm, Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(atHodStage(RAISER, RM), PM_USER, pm, Stage.HOD));
        assertForbidden(() -> guard.assertCanActOn(atProcurementStage(RAISER, RM), PM_USER, pm, Stage.PROCUREMENT));
        // PM even as the HOD's chain position does not help without DEPTHEAD
        assertForbidden(() -> guard.assertCanActOn(atHodStage(RAISER, RM), HOD, pm, Stage.HOD));
        assertFalse(guard.canActAtCurrentStage(atHodStage(RAISER, RM), HOD, pm, Stage.RM, Stage.HOD, Stage.PROCUREMENT));
    }

    /** Rule 8: the normal chain User -> RM -> HOD -> Procurement still works. */
    @Test
    void normalChainWorksEndToEnd() {
        // RM stage: the raiser's own RM
        Indent i = atRmStage(RAISER);
        assertEquals(Stage.RM, guard.assertCanActAtCurrentStage(i, RM, roles("SUPERVISOR"), Stage.RM, Stage.HOD));
        // after the RM approves (approvedBy = RM): the HOD above the RM
        Indent afterRm = atHodStage(RAISER, RM);
        assertEquals(Stage.HOD, guard.assertCanActAtCurrentStage(afterRm, HOD, roles("DEPTHEAD"), Stage.RM, Stage.HOD));
        // after the HOD approves: Procurement
        Indent afterHod = atProcurementStage(RAISER, RM);
        assertEquals(Stage.PROCUREMENT,
                guard.assertCanActAtCurrentStage(afterHod, PROCUREMENT_USER, roles("PROCUREMENT"), Stage.PROCUREMENT));
    }

    // ------------------------------------------------------------------ Supervisor bypass (Q1)

    @Test
    void supervisorRaisedIndentIsApprovedOnlyByTheSupervisorsHod() {
        // submitIndent records approvedBy = the raising Supervisor and leaves A=3, F=1
        Indent bypassed = atHodStage(SUP_RAISER, SUP_RAISER);
        assertDoesNotThrow(() -> guard.assertCanActOn(bypassed, HOD, roles("DEPTHEAD"), Stage.HOD));
        assertForbidden(() -> guard.assertCanActOn(bypassed, OTHER_HOD, roles("DEPTHEAD"), Stage.HOD));
        // the Supervisor cannot approve their own indent, and no RM step exists any more
        assertForbidden(() -> guard.assertCanActOn(bypassed, SUP_RAISER, roles("SUPERVISOR", "DEPTHEAD"), Stage.HOD));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(bypassed, HOD, roles("SUPERVISOR"), Stage.RM));
    }

    // ------------------------------------------------------------------ role is required, not just position

    @Test
    void rmMustHoldTheSupervisorRole() {
        assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), RM, roles("USER"), Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), RM, roles(), Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), RM, null, Stage.RM));
    }

    @Test
    void procurementStageNeedsTheProcurementRole() {
        assertForbidden(() -> guard.assertCanActOn(atProcurementStage(RAISER, RM), HOD, roles("DEPTHEAD"), Stage.PROCUREMENT));
        assertDoesNotThrow(() -> guard.assertCanActOn(atProcurementStage(RAISER, RM), PROCUREMENT_USER,
                roles("PROCUREMENT"), Stage.PROCUREMENT));
    }

    @Test
    void anonymousCallerIsDenied() {
        assertForbidden(() -> guard.assertCanActOn(atRmStage(RAISER), null, roles("SUPERVISOR"), Stage.RM));
    }

    @Test
    void rejectedAndDraftIndentsCannotBeActedOn() {
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(indent(RAISER, 4, 4, 1, 1), RM, roles("SUPERVISOR"), Stage.RM));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(indent(RAISER, 1, 1, 1, 1), RM, roles("SUPERVISOR"), Stage.RM));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(indent(RAISER, 7, 1, 1, 1), RM, roles("SUPERVISOR"), Stage.RM));
    }

    // ------------------------------------------------------------------ bad reporting data fails LOUDLY (D5)

    @Test
    void noReportingManagerFailsWithAClearMessage() {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRmStage(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertTrue(e.getMessage().startsWith("Reporting-data error:"), e.getMessage());
        assertTrue(e.getMessage().contains("no active reporting manager"), e.getMessage());
    }

    @Test
    void twoReportingManagersFailsWithAClearMessage() {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM), row(RAISER, OTHER_RM)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRmStage(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertTrue(e.getMessage().contains("2 active reporting managers"), e.getMessage());
    }

    @Test
    void selfReportingFailsWithAClearMessage() {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RAISER)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRmStage(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertTrue(e.getMessage().contains("report to themselves"), e.getMessage());
    }

    @Test
    void hodStageWithTwoManagersAboveTheRmFailsLoudly() {
        Mockito.when(repo.findActiveSupervisorRows(RM)).thenReturn(List.of(row(RM, HOD), row(RM, OTHER_HOD)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atHodStage(RAISER, RM), HOD, roles("DEPTHEAD"), Stage.HOD));
        assertTrue(e.getMessage().startsWith("Reporting-data error:"), e.getMessage());
    }

    @Test
    void hodStageWithoutRecordedRmStageApproverFailsLoudly() {
        Indent i = indent(RAISER, 2, 3, 1, 1);   // approvedBy missing
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(i, HOD, roles("DEPTHEAD"), Stage.HOD));
        assertTrue(e.getMessage().contains("no recorded RM-stage approver"), e.getMessage());
    }
}
