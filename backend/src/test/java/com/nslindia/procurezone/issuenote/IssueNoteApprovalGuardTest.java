package com.nslindia.procurezone.issuenote;

import static com.nslindia.procurezone.issuenote.IssueNoteFixtures.*;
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

import com.nslindia.procurezone.indent.IndentApprovalGuard;
import com.nslindia.procurezone.issuenote.IssueNoteApprovalGuard.Stage;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;

/**
 * Package B rules, one test per rule (negative AND positive). Pure unit tests: no database.
 */
class IssueNoteApprovalGuardTest {

    private EmployeeReportingRepository repo;
    private IssueNoteApprovalGuard guard;

    @BeforeEach
    void setUp() {
        repo = Mockito.mock(EmployeeReportingRepository.class);
        standardHierarchy(repo);
        guard = new IssueNoteApprovalGuard(new IndentApprovalGuard(repo));
    }

    private static void assertForbidden(Runnable r) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, r::run);
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
    }

    // ------------------------------------------------------------------ stage derivation

    @Test
    void stageIsDerivedFromTheWorkflowColumns() {
        assertEquals(Stage.DRAFT, IssueNoteApprovalGuard.stageOf(draft(RAISER)));
        assertEquals(Stage.RM, IssueNoteApprovalGuard.stageOf(atRm(RAISER)));
        assertEquals(Stage.STORES, IssueNoteApprovalGuard.stageOf(atStores(RAISER)));
        assertEquals(Stage.ISSUED, IssueNoteApprovalGuard.stageOf(issued(RAISER)));
        // terminal: cancelled 0, RM rejected 5 / A=2, manager rejected 6, stores rejected 9 / stores=2, returned 10
        for (int s : new int[] { 0, 5, 6, 9, 10 }) {
            assertEquals(Stage.TERMINAL, IssueNoteApprovalGuard.stageOf(note(RAISER, s, 1, 1)), "status " + s);
        }
        assertEquals(Stage.TERMINAL, IssueNoteApprovalGuard.stageOf(note(RAISER, 2, 2, 1)));
        assertEquals(Stage.TERMINAL, IssueNoteApprovalGuard.stageOf(note(RAISER, 3, 3, 2)));
        // legacy "manager approved" (4) and anything else has no stage
        assertEquals(Stage.UNKNOWN, IssueNoteApprovalGuard.stageOf(note(RAISER, 4, 1, 1)));
        assertEquals(Stage.UNKNOWN, IssueNoteApprovalGuard.stageOf(note(RAISER, 3, 1, 1)));
    }

    // ------------------------------------------------------------------ routing decision

    @Test
    void onlySupervisorAndHodRaiseDirectToStores() {
        assertTrue(IssueNoteApprovalGuard.raisesDirectToStores(roles("SUPERVISOR")));
        assertTrue(IssueNoteApprovalGuard.raisesDirectToStores(roles("DEPTHEAD")));
        assertTrue(IssueNoteApprovalGuard.raisesDirectToStores(roles("SUPERVISOR", "ADMIN")));
        assertFalse(IssueNoteApprovalGuard.raisesDirectToStores(roles("USER")));
        assertFalse(IssueNoteApprovalGuard.raisesDirectToStores(roles("USER", "ADMIN")));   // admin confers nothing
        assertFalse(IssueNoteApprovalGuard.raisesDirectToStores(roles("ADMIN", "SUPERADMIN")));
        assertFalse(IssueNoteApprovalGuard.raisesDirectToStores(roles("PLANTMANAGER")));
        assertFalse(IssueNoteApprovalGuard.raisesDirectToStores(roles()));
        assertFalse(IssueNoteApprovalGuard.raisesDirectToStores(null));
    }

    @Test
    void aSupervisorsOrHodsOwnNoteIsAlreadyAtStoresSoNobodyRmApprovesIt() {
        IssueNote supNote = atStores(SUP_RAISER);   // created straight at (3,3,1)
        // an RM-stage action is a wrong-stage error for everyone, HOD included
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(supNote, HOD, roles("SUPERVISOR", "DEPTHEAD"), Stage.RM));
        // Stores handles it
        assertDoesNotThrow(() -> guard.assertCanActOn(supNote, STORES, roles("ISSUECONFIRM"), Stage.STORES));
        // and the raiser cannot issue their own note even if they also hold a stores role
        assertForbidden(() -> guard.assertCanActOn(supNote, SUP_RAISER, roles("SUPERVISOR", "ISSUECONFIRM"), Stage.STORES));
    }

    // ------------------------------------------------------------------ a normal user's note: own RM only, never the HOD

    @Test
    void normalUsersNoteGoesToTheirOwnRmOnly() {
        IssueNote n = atRm(RAISER);
        assertDoesNotThrow(() -> guard.assertCanActOn(n, RM, roles("SUPERVISOR"), Stage.RM));
        // another Supervisor (not the raiser's RM)
        assertForbidden(() -> guard.assertCanActOn(n, OTHER_RM, roles("SUPERVISOR"), Stage.RM));
        // the HOD above the RM: holds DEPTHEAD, so even with SUPERVISOR too he is not the RM -> refused
        assertForbidden(() -> guard.assertCanActOn(n, HOD, roles("DEPTHEAD"), Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(n, HOD, roles("DEPTHEAD", "SUPERVISOR"), Stage.RM));
        // an HOD who really is the raiser's direct manager AND holds Supervisor is acting as the RM: allowed
        assertDoesNotThrow(() -> guard.assertCanActOn(atRm(SUP_RAISER), HOD, roles("DEPTHEAD", "SUPERVISOR"), Stage.RM));
        // ...but the HOD role alone, without Supervisor, grants nothing at the RM stage
        assertForbidden(() -> guard.assertCanActOn(atRm(SUP_RAISER), HOD, roles("DEPTHEAD"), Stage.RM));
    }

    // ------------------------------------------------------------------ admin never approves / rejects / issues

    @Test
    void adminNeverApprovesRejectsOrIssues() {
        for (String adminRole : new String[] { "ADMIN", "SUPERADMIN" }) {
            var r = roles(adminRole);
            assertForbidden(() -> guard.assertCanActOn(atRm(RAISER), ADMIN_USER, r, Stage.RM));
            assertForbidden(() -> guard.assertCanActOn(atStores(RAISER), ADMIN_USER, r, Stage.STORES));
            assertForbidden(() -> guard.assertCanActOn(issued(RAISER), ADMIN_USER, r, Stage.ISSUED));
            assertFalse(guard.canActOn(atRm(RAISER), ADMIN_USER, r, Stage.RM));
        }
        // an RM who is also ADMIN is scoped exactly like an RM: not someone else's team
        assertForbidden(() -> guard.assertCanActOn(atRm(RAISER), OTHER_RM, roles("SUPERVISOR", "ADMIN"), Stage.RM));
        assertDoesNotThrow(() -> guard.assertCanActOn(atRm(RAISER), RM, roles("SUPERVISOR", "ADMIN"), Stage.RM));
    }

    // ------------------------------------------------------------------ nobody approves their own

    @Test
    void nobodyActsOnTheirOwnNoteAtAnyStage() {
        var all = roles("SUPERVISOR", "DEPTHEAD", "ISSUECONFIRM", "PROCUREMENT", "ADMIN");
        assertForbidden(() -> guard.assertCanActOn(atRm(RAISER), RAISER, all, Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(atStores(RAISER), RAISER, all, Stage.STORES));
        assertForbidden(() -> guard.assertCanActOn(issued(RAISER), RAISER, all, Stage.ISSUED));
    }

    // ------------------------------------------------------------------ stage isolation

    @Test
    void stagesAreIsolated() {
        // the RM cannot act once the note is at Stores / issued / rejected
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atStores(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(issued(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(note(RAISER, 5, 2, 1), RM, roles("SUPERVISOR"), Stage.RM));
        // Stores cannot issue a note still waiting for the RM, or a draft
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRm(RAISER), STORES, roles("ISSUECONFIRM"), Stage.STORES));
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(draft(RAISER), STORES, roles("ISSUECONFIRM"), Stage.STORES));
        // an RM is not a Stores user
        assertForbidden(() -> guard.assertCanActOn(atStores(RAISER), RM, roles("SUPERVISOR"), Stage.STORES));
        // return only after issue
        assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atStores(RAISER), STORES, roles("ISSUECONFIRM"), Stage.ISSUED));
    }

    @Test
    void storesStageAndReturnRoles() {
        assertDoesNotThrow(() -> guard.assertCanActOn(atStores(RAISER), STORES, roles("ISSUECONFIRM"), Stage.STORES));
        assertDoesNotThrow(() -> guard.assertCanActOn(atStores(RAISER), STORES, roles("PROCUREMENT"), Stage.STORES));
        assertForbidden(() -> guard.assertCanActOn(atStores(RAISER), HOD, roles("DEPTHEAD"), Stage.STORES));
        // return: the same Stores users (ISSUECONFIRM / PROCUREMENT); nobody else
        assertDoesNotThrow(() -> guard.assertCanActOn(issued(RAISER), STORES, roles("ISSUECONFIRM"), Stage.ISSUED));
        assertDoesNotThrow(() -> guard.assertCanActOn(issued(RAISER), STORES, roles("PROCUREMENT"), Stage.ISSUED));
        assertForbidden(() -> guard.assertCanActOn(issued(RAISER), HOD, roles("DEPTHEAD", "SUPERVISOR"), Stage.ISSUED));
        assertForbidden(() -> guard.assertCanActOn(issued(RAISER), ADMIN_USER, roles("ADMIN"), Stage.ISSUED));
    }

    @Test
    void anonymousCallerIsDenied() {
        assertForbidden(() -> guard.assertCanActOn(atRm(RAISER), null, roles("SUPERVISOR"), Stage.RM));
        assertForbidden(() -> guard.assertCanActOn(atRm(RAISER), RM, null, Stage.RM));
    }

    // ------------------------------------------------------------------ bad reporting data fails loudly

    @Test
    void noReportingManagerFailsWithAClearMessage() {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRm(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertTrue(e.getMessage().startsWith("Reporting-data error:"), e.getMessage());
        assertTrue(e.getMessage().contains("no active reporting manager"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> guard.assertRmResolvable(atRm(RAISER)));
    }

    @Test
    void twoReportingManagersFailsWithAClearMessage() {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RM), row(RAISER, OTHER_RM)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRm(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertTrue(e.getMessage().contains("2 active reporting managers"), e.getMessage());
    }

    @Test
    void selfReportingFailsWithAClearMessage() {
        Mockito.when(repo.findActiveSupervisorRows(RAISER)).thenReturn(List.of(row(RAISER, RAISER)));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> guard.assertCanActOn(atRm(RAISER), RM, roles("SUPERVISOR"), Stage.RM));
        assertTrue(e.getMessage().contains("report to themselves"), e.getMessage());
    }
}
