package com.nslindia.procurezone.issuenote;

import com.nslindia.procurezone.security.UserPrincipal;
import com.nslindia.procurezone.indent.IndentFormMetaService;
import com.nslindia.procurezone.issuenote.dto.*;
import com.nslindia.procurezone.issuenote.dto.IssueNoteFormMetaResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * REST controller for Issue Note operations
 * Handles material outflow tracking from stores
 * 
 * Endpoints:
 * - POST /api/v1/issue-notes - Create issue note
 * - GET /api/v1/issue-notes - List with filters
 * - GET /api/v1/issue-notes/{id} - Get by ID
 * - GET /api/v1/issue-notes/number/{issueNoteNumber} - Get by number
 * - POST /api/v1/issue-notes/{id}/submit - Submit for approval
 * - POST /api/v1/issue-notes/{id}/approve - Approve (Manager)
 * - POST /api/v1/issue-notes/{id}/reject - Reject (Manager)
 * - POST /api/v1/issue-notes/{id}/issue - Issue goods (Store keeper)
 * - POST /api/v1/issue-notes/{id}/reject-stores - Reject by stores
 * - POST /api/v1/issue-notes/{id}/cancel - Cancel
 * - GET /api/v1/issue-notes/pending-approval - Approval queue
 * - GET /api/v1/issue-notes/pending-issue - Store keeper queue
 * - GET /api/v1/issue-notes/by-department/{deptId} - By department
 * - GET /api/v1/issue-notes/my-issue-notes - My created issue notes
 * - GET /api/v1/issue-notes/statistics - Dashboard statistics
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/issue-notes")
@RequiredArgsConstructor
public class IssueNoteController {

        private final IssueNoteService issueNoteService;
        private final IndentFormMetaService indentFormMetaService;
        private final com.nslindia.procurezone.masterdata.repository.DepartmentRepository departmentRepository;

        /**
         * GET /api/v1/issue-notes/meta
         * Returns pre-populated form metadata for the issue note creation form.
         */
        @GetMapping("/meta")
        @PreAuthorize("isAuthenticated()")
        public ResponseEntity<IssueNoteFormMetaResponse> getFormMeta(Authentication authentication) {
                UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
                return ResponseEntity.ok(indentFormMetaService.getIssueNoteMeta(principal));
        }

        /**
         * Create a new issue note
         * Authorized: USER, SUPERVISOR, DEPTHEAD. ADMIN / SUPERADMIN confer no right to raise (Package B).
         * A Supervisor's or HOD's own note goes straight to Stores; a normal user's goes to their own RM.
         */
        @PostMapping
        @PreAuthorize("hasAnyRole('USER', 'SUPERVISOR', 'DEPTHEAD')")
        public ResponseEntity<Map<String, Object>> createIssueNote(
                        @Valid @RequestBody CreateIssueNoteRequest request,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("Creating issue note for department: {} by user: {}",
                                request.departmentId(), userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.createIssueNote(
                                request, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Issue note created successfully");
                responseMap.put("data", response);

                return ResponseEntity.status(HttpStatus.CREATED).body(responseMap);
        }

        /**
         * Get all issue notes with pagination and filters.
         * approvedStatus + storesByStatus match the two-column workflow (issue_note_approved_status,
         * issue_note_storesby_status). Returns a standard Spring Page so totalElements serialises correctly.
         * status (issue_note_status) and fromDate/toDate (issue date, inclusive) are the Issue Note Report filters.
         */
        @GetMapping
        @PreAuthorize("hasAnyRole('USER', 'ISSUECONFIRM', 'RECEIPTCONFIRM', 'ADMIN', 'SUPERADMIN', 'PROCUREMENT', 'DEPTHEAD', 'VIEWER', 'SUPERVISOR')")
        public ResponseEntity<Page<IssueNoteSummaryResponse>> getAllIssueNotes(
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "20") int size,
                        @RequestParam(required = false) String search,
                        @RequestParam(required = false) Integer approvedStatus,
                        @RequestParam(required = false) Integer storesByStatus,
                        @RequestParam(required = false) Integer departmentId,
                        @RequestParam(required = false) Integer status,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate fromDate,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate toDate) {

                return ResponseEntity.ok(issueNoteService.getAll(
                                page, size, search, approvedStatus, storesByStatus, departmentId,
                                status, fromDate, toDate));
        }

        /**
         * Get issue note by ID
         */
        @GetMapping("/{id}")
        @PreAuthorize("hasAnyRole('USER', 'ISSUECONFIRM', 'RECEIPTCONFIRM', 'ADMIN', 'SUPERADMIN', 'PROCUREMENT', 'DEPTHEAD', 'VIEWER', 'SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> getIssueNoteById(@PathVariable Integer id,
                        Authentication authentication) {
                UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
                IssueNoteResponse response = issueNoteService.getById(id, principal);

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * Get issue note by issue note number
         */
        @GetMapping("/by-number")
        @PreAuthorize("hasAnyRole('USER', 'ISSUECONFIRM', 'RECEIPTCONFIRM', 'ADMIN', 'SUPERADMIN', 'PROCUREMENT', 'DEPTHEAD', 'VIEWER', 'SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> getIssueNoteByNumber(
                        @RequestParam String issueNoteNumber) {

                IssueNoteResponse response = issueNoteService.getByIssueNoteNumber(issueNoteNumber);

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * Submit issue note for approval
         * Changes status from 1 (Created) to 2 (Pending Approval)
         */
        @PostMapping("/{id}/submit")
        // Kept aligned with the create endpoint's role set (USER/SUPERVISOR/DEPTHEAD); creator-only is
        // enforced in the service (nobody submits someone else's note, ADMIN included).
        @PreAuthorize("hasAnyRole('USER', 'SUPERVISOR', 'DEPTHEAD')")
        public ResponseEntity<Map<String, Object>> submitForApproval(
                        @PathVariable Integer id,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("Submitting issue note {} for approval by user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.submitForApproval(
                                id, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Issue note submitted for approval");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * RM Approve issue note (Reporting Manager)
         * Changes status from 2 (Pending RM Approval) to 3 (RM Approved)
         */
        @PostMapping("/{id}/rm-approve")
        // Package B: RM = the raiser's own manager holding SUPERVISOR (the guard enforces WHO). The HOD
        // role alone grants nothing at the RM stage; ADMIN / SUPERADMIN never approve.
        @PreAuthorize("hasRole('SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> rmApproveIssueNote(
                        @PathVariable Integer id,
                        @Valid @RequestBody ApproveIssueNoteRequest request,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("RM approving issue note {} by user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.rmApprove(
                                id, request, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Issue note RM approved successfully");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * RM Reject issue note (Reporting Manager)
         * Changes status from 2 (Pending RM Approval) to 5 (Rejected by RM)
         */
        @PostMapping("/{id}/rm-reject")
        // Package B: RM = the raiser's own manager holding SUPERVISOR (the guard enforces WHO).
        @PreAuthorize("hasRole('SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> rmRejectIssueNote(
                        @PathVariable Integer id,
                        @Valid @RequestBody RejectIssueNoteRequest request,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("RM rejecting issue note {} by user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.rmReject(
                                id, request, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Issue note RM rejected");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * DEPRECATED — Manager approval stage removed to match legacy 3-stage flow.
         * Legacy flow: Creator → RM → Stores. No Dept Head stage exists.
         */
        @PostMapping("/{id}/approve")
        @PreAuthorize("hasAnyRole('DEPTHEAD', 'ADMIN', 'SUPERADMIN')")
        public ResponseEntity<Map<String, Object>> approveIssueNote(
                        @PathVariable Integer id,
                        @Valid @RequestBody ApproveIssueNoteRequest request,
                        Authentication authentication) {

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", false);
                responseMap.put("message", "Manager approval stage has been removed. After RM approval, issue notes go directly to Stores.");
                return ResponseEntity.status(HttpStatus.GONE).body(responseMap);
        }

        /**
         * DEPRECATED — Manager rejection stage removed to match legacy 3-stage flow.
         */
        @PostMapping("/{id}/reject")
        @PreAuthorize("hasAnyRole('DEPTHEAD', 'ADMIN', 'SUPERADMIN')")
        public ResponseEntity<Map<String, Object>> rejectByManager(
                        @PathVariable Integer id,
                        @Valid @RequestBody RejectIssueNoteRequest request,
                        Authentication authentication) {

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", false);
                responseMap.put("message", "Manager rejection stage has been removed. RM can reject via /rm-reject.");
                return ResponseEntity.status(HttpStatus.GONE).body(responseMap);
        }

        /**
         * Issue goods from stores (Store keeper)
         * Changes status from 4 (Approved) or 7 (Pending Store Issue) to 8 (Issued)
         * Updates inventory balances
         */
        @PostMapping("/{id}/issue")
        // Package B: Stores users only; ADMIN / SUPERADMIN never issue. The guard also forbids the raiser.
        @PreAuthorize("hasAnyRole('ISSUECONFIRM', 'PROCUREMENT')")
        public ResponseEntity<Map<String, Object>> issueGoods(
                        @PathVariable Integer id,
                        @Valid @RequestBody IssueGoodsRequest request,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("Issuing goods for issue note {} by user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.issueGoods(
                                id, request, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Goods issued successfully");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * Reject by stores (insufficient stock or other reason)
         * Changes status from 7 (Pending Store Issue) to 9 (Rejected by Stores)
         */
        @PostMapping("/{id}/reject-stores")
        // Package B: Stores users only; ADMIN / SUPERADMIN never reject. The guard also forbids the raiser.
        @PreAuthorize("hasAnyRole('ISSUECONFIRM', 'PROCUREMENT')")
        public ResponseEntity<Map<String, Object>> rejectByStores(
                        @PathVariable Integer id,
                        @Valid @RequestBody RejectIssueNoteRequest request,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("Rejecting issue note {} by stores, user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.rejectByStores(
                                id, request, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Issue note rejected by stores");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * Cancel issue note
         * Only allowed for status 1 (Created) or 2 (Pending Approval)
         */
        @PostMapping("/{id}/cancel")
        // Package B: creator-only (enforced in the service); ADMIN / SUPERADMIN removed.
        @PreAuthorize("hasAnyRole('USER', 'SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> cancelIssueNote(
                        @PathVariable Integer id,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("Cancelling issue note {} by user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.cancelIssueNote(
                                id, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Issue note cancelled");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }

        /**
         * DEPRECATED — Manager approval queue removed. Manager approval stage no longer exists.
         * Use /pending-rm-approval for RM queue or /pending-issue for Stores queue.
         */
        @GetMapping("/pending-approval")
        @PreAuthorize("hasAnyRole('DEPTHEAD', 'ADMIN', 'SUPERADMIN')")
        public ResponseEntity<Map<String, Object>> getPendingApproval(
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "10") int size) {

                Map<String, Object> response = new HashMap<>();
                response.put("success", false);
                response.put("message", "Manager approval stage removed. Use /pending-rm-approval or /pending-issue.");
                return ResponseEntity.status(HttpStatus.GONE).body(response);
        }

        /**
         * Get pending RM approval queue (for supervisors/reporting managers)
         * Status = 2 (Pending RM Approval)
         */
        @GetMapping("/pending-rm-approval")
        // Package B: the RM queue is the caller's OWN direct reports only (never company-wide).
        @PreAuthorize("hasRole('SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> getPendingRmApproval(
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "10") int size,
                        Authentication authentication) {

                UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
                Page<IssueNoteSummaryResponse> issueNotePage = issueNoteService.getPendingRmApproval(
                                page, size, principal.employeeNumber());

                Map<String, Object> response = new HashMap<>();
                response.put("content", issueNotePage.getContent());
                response.put("currentPage", issueNotePage.getNumber());
                response.put("totalItems", issueNotePage.getTotalElements());
                response.put("totalPages", issueNotePage.getTotalPages());

                return ResponseEntity.ok(response);
        }

        /**
         * Get pending issue queue (for store keepers)
         * Status = 4 (Approved) or 7 (Pending Store Issue)
         */
        @GetMapping("/pending-issue")
        // Package B: Stores users only; ADMIN / SUPERADMIN see no approval queue.
        @PreAuthorize("hasAnyRole('ISSUECONFIRM', 'PROCUREMENT')")
        public ResponseEntity<Map<String, Object>> getPendingIssue(
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "10") int size,
                        Authentication authentication) {

                UserPrincipal principal = (UserPrincipal) authentication.getPrincipal();
                Page<IssueNoteSummaryResponse> issueNotePage = issueNoteService.getPendingIssue(
                                page, size, principal.employeeNumber());

                Map<String, Object> response = new HashMap<>();
                response.put("content", issueNotePage.getContent());
                response.put("currentPage", issueNotePage.getNumber());
                response.put("totalItems", issueNotePage.getTotalElements());
                response.put("totalPages", issueNotePage.getTotalPages());

                return ResponseEntity.ok(response);
        }

        /**
         * Get issue notes by department
         */
        @GetMapping("/by-department/{deptId}")
        @PreAuthorize("hasAnyRole('USER', 'DEPTHEAD', 'ADMIN', 'SUPERADMIN', 'SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> getByDepartment(
                        @PathVariable Integer deptId,
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "10") int size) {

                Page<IssueNoteSummaryResponse> issueNotePage = issueNoteService.getByDepartment(deptId, page, size);

                Map<String, Object> response = new HashMap<>();
                response.put("content", issueNotePage.getContent());
                response.put("currentPage", issueNotePage.getNumber());
                response.put("totalItems", issueNotePage.getTotalElements());
                response.put("totalPages", issueNotePage.getTotalPages());

                return ResponseEntity.ok(response);
        }

        /**
         * Get issue notes created by the current user
         */
        @GetMapping("/my-issue-notes")
        @PreAuthorize("hasAnyRole('USER', 'ADMIN', 'SUPERADMIN', 'SUPERVISOR')")
        public ResponseEntity<Map<String, Object>> getMyIssueNotes(
                        @RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "10") int size,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                Page<IssueNoteSummaryResponse> issueNotePage = issueNoteService.getByCreator(
                                userPrincipal.employeeNumber(),
                                page, size);

                Map<String, Object> response = new HashMap<>();
                response.put("content", issueNotePage.getContent());
                response.put("currentPage", issueNotePage.getNumber());
                response.put("totalItems", issueNotePage.getTotalElements());
                response.put("totalPages", issueNotePage.getTotalPages());

                return ResponseEntity.ok(response);
        }

        /**
         * Export issue notes as Excel or CSV, respecting the same filters AND role-visibility as
         * the list endpoint (the service routes through the scoped getAll()). Available to every
         * role that can view the list — you can only export what you can already see.
         * GET /api/v1/issue-notes/export?format=xlsx|csv&search=&approvedStatus=&storesByStatus=&departmentId=
         *     &status=&fromDate=&toDate=   (the Issue Note Report's filters; at most 50,000 rows)
         */
        @GetMapping("/export")
        @PreAuthorize("hasAnyRole('USER', 'ISSUECONFIRM', 'RECEIPTCONFIRM', 'ADMIN', 'SUPERADMIN', 'PROCUREMENT', 'DEPTHEAD', 'VIEWER', 'SUPERVISOR')")
        public ResponseEntity<byte[]> exportIssueNotes(
                        @RequestParam(defaultValue = "csv") String format,
                        @RequestParam(required = false) String search,
                        @RequestParam(required = false) Integer approvedStatus,
                        @RequestParam(required = false) Integer storesByStatus,
                        @RequestParam(required = false) Integer departmentId,
                        @RequestParam(required = false) Integer status,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate fromDate,
                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) java.time.LocalDate toDate) throws java.io.IOException {

                java.util.List<IssueNoteSummaryResponse> rows =
                                issueNoteService.exportAll(search, approvedStatus, storesByStatus, departmentId,
                                                status, fromDate, toDate);
                Map<Integer, String> departmentNames = departmentNamesFor(rows);

                if ("csv".equalsIgnoreCase(format)) {
                        StringBuilder sb = new StringBuilder();
                        sb.append("Issue Note No.,Date,Department,Issued To,Status,Items,Total Amount\n");
                        for (var r : rows) {
                                sb.append(csv(r.issueNoteNumber())).append(',')
                                  .append(r.issueDate() != null ? r.issueDate().toLocalDate() : "").append(',')
                                  .append(csv(departmentLabel(r.departmentId(), departmentNames))).append(',')
                                  .append(csv(r.issuedTo())).append(',')
                                  .append(csv(r.statusDescription())).append(',')
                                  .append(r.lineItemCount() != null ? r.lineItemCount() : 0).append(',')
                                  .append(r.totalAmount() != null ? r.totalAmount() : "0.00").append('\n');
                        }
                        // UTF-8 with a byte-order mark so Excel opens names and symbols correctly.
                        byte[] bytes = ("\uFEFF" + sb).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        return ResponseEntity.ok()
                                        .header("Content-Disposition", "attachment; filename=\"issue-notes-" + java.time.LocalDate.now() + ".csv\"")
                                        .header("Content-Type", "text/csv; charset=UTF-8")
                                        .body(bytes);
                }

                // Excel
                try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
                        org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("Issue Notes");
                        org.apache.poi.ss.usermodel.Row header = sheet.createRow(0);
                        String[] cols = {"Issue Note No.", "Date", "Department", "Issued To", "Status", "Items", "Total Amount"};
                        for (int i = 0; i < cols.length; i++) {
                                header.createCell(i).setCellValue(cols[i]);
                        }
                        int rowNum = 1;
                        for (var r : rows) {
                                org.apache.poi.ss.usermodel.Row row = sheet.createRow(rowNum++);
                                row.createCell(0).setCellValue(r.issueNoteNumber() != null ? r.issueNoteNumber() : "");
                                row.createCell(1).setCellValue(r.issueDate() != null ? r.issueDate().toLocalDate().toString() : "");
                                row.createCell(2).setCellValue(departmentLabel(r.departmentId(), departmentNames));
                                row.createCell(3).setCellValue(r.issuedTo() != null ? r.issuedTo() : "");
                                row.createCell(4).setCellValue(r.statusDescription() != null ? r.statusDescription() : "");
                                row.createCell(5).setCellValue(r.lineItemCount() != null ? r.lineItemCount() : 0);
                                row.createCell(6).setCellValue(r.totalAmount() != null ? r.totalAmount().toPlainString() : "0.00");
                        }
                        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                        wb.write(bos);
                        return ResponseEntity.ok()
                                        .header("Content-Disposition", "attachment; filename=\"issue-notes-" + java.time.LocalDate.now() + ".xlsx\"")
                                        .header("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                                        .body(bos.toByteArray());
                }
        }

        private static String csv(String value) {
                if (value == null) return "";
                return "\"" + value.replace("\"", "\"\"") + "\"";
        }

        /** Department names for the rows of an export (one query), so the file shows names, not ids. */
        private Map<Integer, String> departmentNamesFor(java.util.List<IssueNoteSummaryResponse> rows) {
                java.util.Set<Integer> ids = new java.util.HashSet<>();
                for (var r : rows) {
                        if (r.departmentId() != null) {
                                ids.add(r.departmentId());
                        }
                }
                Map<Integer, String> names = new HashMap<>();
                if (!ids.isEmpty()) {
                        departmentRepository.findAllById(ids).forEach(d -> names.put(d.getId(), d.getName()));
                }
                return names;
        }

        /** The department's name; its id in words when the department no longer resolves; blank when none. */
        private static String departmentLabel(Integer id, Map<Integer, String> names) {
                if (id == null) return "";
                String name = names.get(id);
                return (name == null || name.isBlank()) ? "Department " + id : name;
        }

        /**
         * Get dashboard statistics
         */
        @GetMapping("/statistics")
        @PreAuthorize("hasAnyRole('ADMIN', 'SUPERADMIN', 'ISSUECONFIRM')")
        public ResponseEntity<Map<String, Object>> getStatistics() {
                IssueNoteStatisticsResponse stats = issueNoteService.getStatistics();

                Map<String, Object> response = new HashMap<>();
                response.put("success", true);
                response.put("data", stats);

                return ResponseEntity.ok(response);
        }

        // =====================================================
        // B.2 FIX: ISSUE NOTE RETURN ENDPOINT
        // =====================================================

        /**
         * B.2 FIX: Return issued materials back to stores
         * Records the return (status 8 -> 10). Does NOT change stock: stock changes only via the SAP import.
         */
        @PostMapping("/{id}/return")
        // Package B: Stores users only (ISSUECONFIRM / PROCUREMENT, as for issue and reject-stores); ADMIN /
        // SUPERADMIN removed.
        @PreAuthorize("hasAnyRole('ISSUECONFIRM', 'PROCUREMENT')")
        public ResponseEntity<Map<String, Object>> returnMaterials(
                        @PathVariable Integer id,
                        @Valid @RequestBody ReturnIssueNoteRequest request,
                        Authentication authentication) {

                UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();

                log.info("Processing return for issue note {} by user: {}", id, userPrincipal.employeeNumber());

                IssueNoteResponse response = issueNoteService.returnIssuedMaterials(
                                id, request, userPrincipal.employeeNumber());

                Map<String, Object> responseMap = new HashMap<>();
                responseMap.put("success", true);
                responseMap.put("message", "Materials returned to stores successfully");
                responseMap.put("data", response);

                return ResponseEntity.ok(responseMap);
        }
}
