package com.nslindia.procurezone.dashboard.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.nslindia.procurezone.dashboard.dto.PendingWork.Item;
import com.nslindia.procurezone.dashboard.dto.PendingWork.ListResult;
import com.nslindia.procurezone.dashboard.dto.PendingWork.Summary;
import com.nslindia.procurezone.dashboard.dto.PendingWork.Tile;
import com.nslindia.procurezone.entity.EmployeeReporting;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.Indent;
import com.nslindia.procurezone.indent.IndentApprovalGuard;
import com.nslindia.procurezone.indent.IndentApprovalGuard.Stage;
import com.nslindia.procurezone.indent.IndentRepository;
import com.nslindia.procurezone.indent.IndentService;
import com.nslindia.procurezone.indent.dto.PendingApprovalResponse;
import com.nslindia.procurezone.issuenote.IssueNote;
import com.nslindia.procurezone.issuenote.IssueNoteApprovalGuard;
import com.nslindia.procurezone.issuenote.IssueNoteRepository;
import com.nslindia.procurezone.issuenote.IssueNoteService;
import com.nslindia.procurezone.issuenote.dto.IssueNoteSummaryResponse;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.security.UserPrincipal;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Dashboard "pending work" (UAT round 2, item D13): what is waiting, for whom, and nothing else.
 *
 * <p><b>One tile = one number = one list.</b> {@link #summary} counts exactly the items {@link #list} returns for
 * the same key (the count is {@code items.size()}), so a tile and the page it opens cannot disagree.
 *
 * <p><b>Pending means waiting on a person.</b> Never drafts, rejected, cancelled, issued or completed documents.
 * The stage definitions are not repeated here: they are {@link IndentApprovalGuard#stageOf} and
 * {@link IssueNoteApprovalGuard#stageOf} (the guards themselves are untouched). Where an approval page already
 * has a queue, the tile reuses that exact queue ({@link IndentService#getPendingL1Approvals},
 * {@link IndentService#getPendingL2Approvals}, {@link IssueNoteService#getPendingRmApproval},
 * {@link IssueNoteService#getPendingIssue}), so the tile also equals the approval list the person works from.
 *
 * <p>Per role (a user holding several roles gets the union):
 * <ul>
 *   <li>SUPERVISOR: indents and issue notes waiting for MY approval (direct reports only);</li>
 *   <li>DEPTHEAD: indents at the HOD stage under me;</li>
 *   <li>PROCUREMENT: indents at the Procurement stage (PO released / cash buy = finished, not counted);</li>
 *   <li>ISSUECONFIRM or PROCUREMENT: issue notes ready to issue;</li>
 *   <li>everyone: my own documents still in progress, with who holds each;</li>
 *   <li>ADMIN / SUPERADMIN: system-wide counts per stage, monitoring only (not clickable, no action).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
@Transactional(readOnly = true)
public class PendingWorkService {

    static final String MINE = "mine";
    static final String RM_INDENTS = "rm-indents";
    static final String HOD_INDENTS = "hod-indents";
    static final String RM_ISSUE_NOTES = "rm-issue-notes";
    static final String PROCUREMENT_INDENTS = "procurement-indents";
    static final String STORES_ISSUE_NOTES = "stores-issue-notes";
    static final String ADMIN_RM_INDENTS = "admin-rm-indents";
    static final String ADMIN_HOD_INDENTS = "admin-hod-indents";
    static final String ADMIN_PROCUREMENT_INDENTS = "admin-procurement-indents";
    static final String ADMIN_RM_ISSUE_NOTES = "admin-rm-issue-notes";
    static final String ADMIN_STORES_ISSUE_NOTES = "admin-stores-issue-notes";

    private static final int ALL = 10_000;

    private static final Map<String, String> LABELS = new LinkedHashMap<>();
    static {
        LABELS.put(RM_INDENTS, "Indents waiting for my approval");
        LABELS.put(HOD_INDENTS, "Indents waiting for my approval (Department Head)");
        LABELS.put(RM_ISSUE_NOTES, "Issue notes waiting for my approval");
        LABELS.put(PROCUREMENT_INDENTS, "Indents with Procurement");
        LABELS.put(STORES_ISSUE_NOTES, "Issue notes ready to issue");
        LABELS.put(MINE, "My documents still in progress");
        LABELS.put(ADMIN_RM_INDENTS, "Indents waiting for a Reporting Manager (all)");
        LABELS.put(ADMIN_HOD_INDENTS, "Indents waiting for a Department Head (all)");
        LABELS.put(ADMIN_PROCUREMENT_INDENTS, "Indents with Procurement (all)");
        LABELS.put(ADMIN_RM_ISSUE_NOTES, "Issue notes waiting for a Reporting Manager (all)");
        LABELS.put(ADMIN_STORES_ISSUE_NOTES, "Issue notes waiting for Stores (all)");
    }

    private final IndentService indentService;
    private final IssueNoteService issueNoteService;
    private final IndentRepository indentRepository;
    private final IssueNoteRepository issueNoteRepository;
    private final EmployeeRepository employeeRepository;
    private final EmployeeReportingRepository reportingRepository;

    // ------------------------------------------------------------------------------------------ public API

    /** The tiles this caller sees, each with its pending number. */
    public Summary summary(UserPrincipal caller) {
        List<Tile> tiles = new ArrayList<>();
        for (String key : keysFor(caller)) {
            tiles.add(tile(key, build(key, caller, false).size()));
        }
        return new Summary(tiles);
    }

    /** The documents behind one tile. Unknown, unavailable or monitoring-only keys are a 404. */
    public ListResult list(UserPrincipal caller, String key) {
        if (key == null || !keysFor(caller).contains(key) || key.startsWith("admin-")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such pending list for you.");
        }
        List<Item> items = build(key, caller, true);
        return new ListResult(tile(key, items.size()), items);
    }

    /** The tile keys available to {@code caller}, in display order. */
    static List<String> keysFor(UserPrincipal caller) {
        Set<String> roles = caller.roles();
        List<String> keys = new ArrayList<>();
        if (roles.contains("SUPERVISOR")) {
            keys.add(RM_INDENTS);
            keys.add(RM_ISSUE_NOTES);
        }
        if (roles.contains("DEPTHEAD")) {
            keys.add(HOD_INDENTS);
        }
        if (roles.contains("PROCUREMENT")) {
            keys.add(PROCUREMENT_INDENTS);
        }
        if (roles.contains("ISSUECONFIRM") || roles.contains("PROCUREMENT")) {
            keys.add(STORES_ISSUE_NOTES);
        }
        if (caller.employeeNumber() != null) {
            keys.add(MINE);
        }
        if (roles.contains("ADMIN") || roles.contains("SUPERADMIN")) {
            keys.add(ADMIN_RM_INDENTS);
            keys.add(ADMIN_HOD_INDENTS);
            keys.add(ADMIN_PROCUREMENT_INDENTS);
            keys.add(ADMIN_RM_ISSUE_NOTES);
            keys.add(ADMIN_STORES_ISSUE_NOTES);
        }
        return keys;
    }

    // ------------------------------------------------------------------------------------------ one builder

    private List<Item> build(String key, UserPrincipal caller, boolean withHolders) {
        Integer me = caller.employeeNumber();
        return switch (key) {
            case RM_INDENTS -> fromQueue(indentService.getPendingL1Approvals(caller.email()),
                    "Waiting for your approval (Reporting Manager)");
            case HOD_INDENTS -> fromQueue(indentService.getPendingL2Approvals(caller.email()),
                    "Waiting for your approval (Department Head)");
            case RM_ISSUE_NOTES -> fromNotes(issueNoteService.getPendingRmApproval(0, ALL, me),
                    "Waiting for your approval (Reporting Manager)", "You");
            case STORES_ISSUE_NOTES -> fromNotes(issueNoteService.getPendingIssue(0, ALL, me),
                    "Ready to issue", "Stores");
            case PROCUREMENT_INDENTS -> indentsAt(Stage.PROCUREMENT, me, false, withHolders);
            case MINE -> mine(me, withHolders);
            case ADMIN_RM_INDENTS -> indentsAt(Stage.RM, null, false, false);
            case ADMIN_HOD_INDENTS -> indentsAt(Stage.HOD, null, false, false);
            case ADMIN_PROCUREMENT_INDENTS -> indentsAt(Stage.PROCUREMENT, null, false, false);
            case ADMIN_RM_ISSUE_NOTES -> notesAt(IssueNoteApprovalGuard.Stage.RM, null, false, false);
            case ADMIN_STORES_ISSUE_NOTES -> notesAt(IssueNoteApprovalGuard.Stage.STORES, null, false, false);
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No such pending list.");
        };
    }

    private static Tile tile(String key, long count) {
        return new Tile(key, LABELS.get(key), count, !key.startsWith("admin-"));
    }

    // ------------------------------------------------------------------------------------------ reused queues

    private static List<Item> fromQueue(List<PendingApprovalResponse> queue, String stage) {
        List<Item> items = new ArrayList<>();
        for (PendingApprovalResponse r : queue) {
            items.add(new Item("INDENT", r.indentId(), r.indentNumber(), r.employeeName(), r.indentDate(), stage, "You"));
        }
        return sorted(items);
    }

    private static List<Item> fromNotes(Page<IssueNoteSummaryResponse> page, String stage, String heldBy) {
        List<Item> items = new ArrayList<>();
        for (IssueNoteSummaryResponse r : page.getContent()) {
            items.add(new Item("ISSUE_NOTE", r.id(), r.issueNoteNumber(), r.employeeName(), r.issueDate(), stage, heldBy));
        }
        return sorted(items);
    }

    // ------------------------------------------------------------------------------------------ guard-stage lists

    /**
     * Indents at {@code stage} by the guard's definition; PROCUREMENT additionally drops finished ones (PO released /
     * cash buy) and soft-deleted rows. {@code actor} (when given) is excluded from acting on their own indent, the
     * same rule the guard applies; {@code raiserOnly} restricts to indents {@code actor} raised.
     */
    private List<Item> indentsAt(Stage stage, Integer actor, boolean raiserOnly, boolean withHolders) {
        List<Item> items = new ArrayList<>();
        for (Indent i : indentRepository.findDashboardCandidates()) {
            if (IndentApprovalGuard.stageOf(i) != stage || isFinishedWithProcurement(i)) {
                continue;
            }
            boolean mine = actor != null && isRaiser(i, actor);
            if (raiserOnly ? !mine : (actor != null && mine)) {
                continue;
            }
            items.add(indentItem(i, stage, withHolders));
        }
        return sorted(items);
    }

    private List<Item> notesAt(IssueNoteApprovalGuard.Stage stage, Integer actor, boolean raiserOnly, boolean withHolders) {
        List<Item> items = new ArrayList<>();
        for (IssueNote n : issueNoteRepository.findDashboardCandidates()) {
            if (IssueNoteApprovalGuard.stageOf(n) != stage) {
                continue;
            }
            boolean mine = actor != null && actor.equals(n.getCreatedBy());
            if (raiserOnly ? !mine : (actor != null && mine)) {
                continue;
            }
            items.add(noteItem(n, stage, withHolders));
        }
        return sorted(items);
    }

    /** My own in-flight documents (indents at RM / HOD / Procurement, issue notes at RM / Stores) and who holds each. */
    private List<Item> mine(Integer me, boolean withHolders) {
        List<Item> items = new ArrayList<>();
        for (Stage s : new Stage[] { Stage.RM, Stage.HOD, Stage.PROCUREMENT }) {
            items.addAll(indentsAt(s, me, true, withHolders));
        }
        for (IssueNoteApprovalGuard.Stage s : new IssueNoteApprovalGuard.Stage[] {
                IssueNoteApprovalGuard.Stage.RM, IssueNoteApprovalGuard.Stage.STORES }) {
            items.addAll(notesAt(s, me, true, withHolders));
        }
        return sorted(items);
    }

    private static boolean isFinishedWithProcurement(Indent i) {
        Integer p = i.getProcurementStatus() == null ? null : i.getProcurementStatus().getId();
        Integer s = i.getStatus() == null ? null : i.getStatus().getId();
        return (p != null && (p == 7 || p == 9)) || (s != null && s == 0);
    }

    private static boolean isRaiser(Indent i, Integer emp) {
        return (i.getEmployee() != null && emp.equals(i.getEmployee().getEmployeeNumber()))
                || (i.getCreatedBy() != null && emp.equals(i.getCreatedBy().getEmployeeNumber()));
    }

    // ------------------------------------------------------------------------------------------ item building

    private Item indentItem(Indent i, Stage stage, boolean withHolders) {
        Employee raiser = i.getEmployee() != null ? i.getEmployee() : i.getCreatedBy();
        String stageText = switch (stage) {
            case RM -> "Waiting for Reporting Manager";
            case HOD -> "Waiting for Department Head";
            default -> "With Procurement";
        };
        String heldBy = null;
        if (withHolders) {
            heldBy = switch (stage) {
                case RM -> managerName(raiser == null ? null : raiser.getEmployeeNumber());
                case HOD -> i.getApprovedBy() == null
                        ? "Not recorded (no RM-stage approver on this indent)"
                        : managerName(i.getApprovedBy().getEmployeeNumber());
                default -> "Procurement";
            };
        }
        return new Item("INDENT", i.getId(), i.getIndentNumber(), nameOf(raiser), i.getIndentDate(), stageText, heldBy);
    }

    private Item noteItem(IssueNote n, IssueNoteApprovalGuard.Stage stage, boolean withHolders) {
        String stageText = stage == IssueNoteApprovalGuard.Stage.RM ? "Waiting for Reporting Manager" : "Waiting for Stores";
        String heldBy = null;
        if (withHolders) {
            heldBy = stage == IssueNoteApprovalGuard.Stage.RM ? managerName(n.getCreatedBy()) : "Stores";
        }
        String raiser = n.getCreatedBy() == null ? null : employeeRepository.findById(n.getCreatedBy())
                .map(PendingWorkService::nameOf).orElse("Employee " + n.getCreatedBy());
        return new Item("ISSUE_NOTE", n.getId(), n.getIssueNoteNumber(), raiser, n.getIssueDate(), stageText, heldBy);
    }

    /**
     * The name of {@code empNumber}'s single active reporting manager, or a plain-language statement of the data
     * problem. A bad hierarchy is shown, never worked around (same rule as the approval guard).
     */
    private String managerName(Integer empNumber) {
        if (empNumber == null) {
            return "Not recorded";
        }
        List<EmployeeReporting> rows = reportingRepository.findActiveSupervisorRows(empNumber);
        if (rows.isEmpty()) {
            return "Reporting manager not set";
        }
        if (rows.size() > 1) {
            return "Several reporting managers set (data error)";
        }
        Integer manager = rows.get(0).getSupervisorEmployeeNumber();
        if (manager == null || manager.equals(empNumber)) {
            return "Reporting manager set to themselves (data error)";
        }
        return employeeRepository.findById(manager).map(PendingWorkService::nameOf).orElse("Employee " + manager);
    }

    private static String nameOf(Employee e) {
        if (e == null) {
            return null;
        }
        String name = e.getEmpName();
        return (name == null || name.isBlank()) ? "Employee " + e.getEmployeeNumber() : name;
    }

    private static List<Item> sorted(List<Item> items) {
        items.sort(Comparator.comparing(Item::date, Comparator.nullsLast(Comparator.<LocalDateTime>naturalOrder())));
        return items;
    }

    /** Exposed for tests: every key has a label. */
    static Set<String> allKeys() {
        return LABELS.keySet();
    }
}
