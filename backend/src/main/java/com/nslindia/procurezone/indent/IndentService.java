package com.nslindia.procurezone.indent;

import java.time.LocalDateTime;
import java.time.Year;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.common.exception.ResourceNotFoundException;
import com.nslindia.procurezone.common.validation.WholeQuantity;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.indent.dto.ApprovalWorkflowResponse;
import com.nslindia.procurezone.indent.dto.CreateIndentRequest;
import com.nslindia.procurezone.indent.dto.IndentDetailRequest;
import com.nslindia.procurezone.indent.dto.IndentDetailResponse;
import com.nslindia.procurezone.indent.dto.IndentListResponse;
import com.nslindia.procurezone.indent.dto.IndentResponse;
import com.nslindia.procurezone.indent.dto.L1ApprovalRequest;
import com.nslindia.procurezone.indent.dto.L2ApprovalRequest;
import com.nslindia.procurezone.indent.dto.PendingApprovalResponse;
import com.nslindia.procurezone.indent.dto.UpdateIndentRequest;
import com.nslindia.procurezone.masterdata.Company;
import com.nslindia.procurezone.masterdata.Department;
import com.nslindia.procurezone.masterdata.Material;
import com.nslindia.procurezone.masterdata.Plant;
import com.nslindia.procurezone.masterdata.Section;
import com.nslindia.procurezone.masterdata.UnitOfMeasure;
import com.nslindia.procurezone.masterdata.repository.SectionRepository;
import com.nslindia.procurezone.notification.dto.EmailAttachment;
import com.nslindia.procurezone.notification.service.EmailService;
import com.nslindia.procurezone.notification.service.WorkflowMailRules;
import com.nslindia.procurezone.notification.service.WorkflowRecipientResolver;
import com.nslindia.procurezone.report.dto.IndentPdfData;
import com.nslindia.procurezone.report.service.PdfReportService;
import com.nslindia.procurezone.security.PlantSecurityService;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/**
 * Service for indent management operations.
 * Handles CRUD operations, workflow, and business logic.
 */
@Service
@Transactional
public class IndentService {

        private static final Logger logger = LoggerFactory.getLogger(IndentService.class);

        /** Sanity ceiling for any line-item quantity (business rule: no per-stage monotonic limit). */
        private static final java.math.BigDecimal MAX_QUANTITY = java.math.BigDecimal.valueOf(99999);

        private static final Map<Integer, String> SPRING_STATUS_LABELS = Map.of(
                1, "Draft",
                2, "Submitted",
                3, "Dept Head Approved",
                4, "Rejected",
                5, "Proc. In Progress",
                6, "PO Created",
                7, "On Hold",
                8, "Completed"
        );

        /** Display label of a saved, not yet submitted indent (see displayStatusFor). */
        static final String DRAFT_LABEL = "Draft";

        private String resolveStatusLabel(IndentStatus status) {
                if (status == null || status.getId() == null) return null;
                return SPRING_STATUS_LABELS.getOrDefault(status.getId(), status.getName());
        }

        /**
         * Derives the user-visible operational status label from the three workflow FK columns.
         * Hierarchical: RM stage decides first (approvedStatus), then Dept Head (finalStatus),
         * then procurement sub-stage (procurementStatus). Covers every combination observed in
         * production data (including legacy edge cases 3-5-6, 2-2-2, 4-1-1 and the pre-repair
         * corruption triples 3-3-x / 3-5-x). "In Progress" is a true fallback and should be
         * extremely rare.
         */
        static String deriveDisplayStatus(
                        Integer approvedId, Integer finalId, Integer procurementId) {

                if (approvedId == null) return "Pending";

                // RM stage
                if (approvedId == 1) return "Pending RM Approval";
                if (approvedId == 2) return "RM Rejected";

                // approvedId == 3 (RM approved) — now look at final status
                if (approvedId == 3) {
                        if (finalId == null || finalId == 1) return "RM Approved"; // awaiting Dept Head
                        if (finalId == 2) return "Dept. Head Rejected";

                        // finalId == 4 (Dept Head approved) — now look at procurement status
                        if (finalId == 4) {
                                // Package C: tbl_indent_status 2 = "Rejected". A Procurement-stage reject writes
                                // procurementStatus=2 (the legacy rejected value) while the indent stays (3,4,x).
                                if (procurementId != null && procurementId == 2) return "Procurement Rejected";
                                if (procurementId == null || procurementId <= 4) return "Dept. Head Approved";
                                if (procurementId == 5) return "Quotations Collected";
                                if (procurementId == 6) return "Negotiation Done";
                                if (procurementId == 7) return "PO Released";
                                if (procurementId == 8) return "Hold";
                                if (procurementId == 9) return "Cash Buy";
                                if (procurementId == 10) return "Goods Receipt";
                                if (procurementId == 11) return "Goods Issued";
                                return "In Procurement";
                        }

                        // finalId == 3 — legacy l2Approve corruption (3,3,x) before the 2026-07-02
                        // code fix; rows remain until the owner runs docs/fix-l2-approved-indents.sql
                        if (finalId == 3) return "Dept. Head Approved";

                        // finalId == 5 — legacy edge case (appears in production as 3,5,6 and as
                        // pre-repair 3,5,1 from the old finalApproveIndent bug)
                        if (finalId == 5) {
                                if (procurementId != null && procurementId == 6) return "Negotiation Done";
                                return "In Procurement";
                        }
                }

                // approvedId == 4 — legacy edge (4,1,1) — treat as approved / in workflow
                if (approvedId == 4) return "RM Approved";

                return "In Progress"; // true fallback — should now be extremely rare
        }

        /**
         * Display status shown for an indent: {@link #deriveDisplayStatus} plus ONE refinement
         * (2026-10-16). When the RM stage was auto-approved by the raiser THEMSELVES — the Supervisor
         * bypass in submitIndent sets approvedBy = the submitting Supervisor — "RM Approved" is
         * misleading (no RM acted; the indent is waiting for the HOD), so it reads
         * "Pending HOD Approval". Decided from the data (approver == raiser), not from who is viewing,
         * so the same indent shows the same status on every screen, export and report.
         * Every other state returns exactly what deriveDisplayStatus returns.
         */
        static String displayStatusFor(Indent indent) {
                // A saved-but-not-submitted indent is a Draft. Checked FIRST: its three workflow columns are
                // (1,1,1), identical to a submitted indent waiting for the RM, so deriveDisplayStatus alone
                // would call it "Pending RM Approval". The definition is the guard's own (status 1 with
                // approved, final and procurement all 1), so the label and the approval queues cannot disagree.
                if (IndentApprovalGuard.stageOf(indent) == IndentApprovalGuard.Stage.DRAFT) {
                        return DRAFT_LABEL;
                }
                Integer approvedId = indent.getApprovedStatus() != null ? indent.getApprovedStatus().getId() : null;
                Integer finalId = indent.getFinalStatus() != null ? indent.getFinalStatus().getId() : null;
                Integer procurementId = indent.getProcurementStatus() != null ? indent.getProcurementStatus().getId() : null;
                String label = deriveDisplayStatus(approvedId, finalId, procurementId);
                // Package C: older code wrote approvedStatus=4 ("Final Approved" in tbl_indent_status) on EVERY
                // reject, so a rejected indent (status 4) read "RM Approved". Those rows are not rewritten; they
                // are shown honestly as "Rejected" (the stage cannot be told: the approver was overwritten).
                if (indent.getStatus() != null && indent.getStatus().getId() != null
                                && indent.getStatus().getId() == 4 && approvedId != null && approvedId == 4) {
                        return "Rejected";
                }
                if ("RM Approved".equals(label) && approvedId != null && approvedId == 3
                                && isRmStageSelfApproved(indent)) {
                        return "Pending HOD Approval";
                }
                return label;
        }

        /** True when the L1 (RM) approver is the indent's own creator/requestor (auto self-approval). */
        private static boolean isRmStageSelfApproved(Indent indent) {
                Employee approver = indent.getApprovedBy();
                if (approver == null || approver.getEmployeeNumber() == null) {
                        return false;
                }
                Integer approverNo = approver.getEmployeeNumber();
                return (indent.getCreatedBy() != null && approverNo.equals(indent.getCreatedBy().getEmployeeNumber()))
                                || (indent.getEmployee() != null && approverNo.equals(indent.getEmployee().getEmployeeNumber()));
        }

        private final IndentRepository indentRepository;
        private final IndentDetailRepository indentDetailRepository;
        private final EmployeeRepository employeeRepository;
        private final AuditService auditService;
        private final ApprovalWorkflowRepository approvalWorkflowRepository;
        private final PlantSecurityService plantSecurityService;
        private final EmailService emailService;
        private final SectionRepository sectionRepository;
        private final EmployeeReportingRepository employeeReportingRepository;
        // Workflow email routing (reuse of the queue resolution logic) + indent PDF for attachments.
        private final WorkflowRecipientResolver workflowRecipientResolver;
        private final PdfReportService pdfReportService;
        private final com.nslindia.procurezone.repository.CompanyEmployeeRepository companyEmployeeRepository;
        // Company/stock resolution reads the SAME table the dropdown & Inventory use
        // (tbl_map_company_plant_material via CompanyPlantMaterialMap), NOT tbl_pz_map_company_plant_material.
        private final com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository companyPlantMaterialMapRepository;
        private final IndentDetailQtyAuditRepository qtyAuditRepository;
        // THE central approval check: stage derivation + who may act (see IndentApprovalGuard).
        private final IndentApprovalGuard approvalGuard;

        @PersistenceContext
        private EntityManager entityManager;

        public IndentService(IndentRepository indentRepository,
                        IndentDetailRepository indentDetailRepository,
                        EmployeeRepository employeeRepository,
                        AuditService auditService,
                        ApprovalWorkflowRepository approvalWorkflowRepository,
                        PlantSecurityService plantSecurityService,
                        EmailService emailService,
                        SectionRepository sectionRepository,
                        EmployeeReportingRepository employeeReportingRepository,
                        WorkflowRecipientResolver workflowRecipientResolver,
                        PdfReportService pdfReportService,
                        com.nslindia.procurezone.repository.CompanyEmployeeRepository companyEmployeeRepository,
                        com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository companyPlantMaterialMapRepository,
                        IndentDetailQtyAuditRepository qtyAuditRepository,
                        IndentApprovalGuard approvalGuard) {
                this.indentRepository = indentRepository;
                this.indentDetailRepository = indentDetailRepository;
                this.employeeRepository = employeeRepository;
                this.auditService = auditService;
                this.approvalWorkflowRepository = approvalWorkflowRepository;
                this.plantSecurityService = plantSecurityService;
                this.emailService = emailService;
                this.sectionRepository = sectionRepository;
                this.employeeReportingRepository = employeeReportingRepository;
                this.workflowRecipientResolver = workflowRecipientResolver;
                this.pdfReportService = pdfReportService;
                this.companyEmployeeRepository = companyEmployeeRepository;
                this.companyPlantMaterialMapRepository = companyPlantMaterialMapRepository;
                this.qtyAuditRepository = qtyAuditRepository;
                this.approvalGuard = approvalGuard;
        }

        /**
         * Normalized roles of the signed-in caller, from the security context (same source as every
         * other role check in this service). Empty when there is no principal, which makes the guard
         * deny: fail closed.
         */
        private static java.util.Set<String> callerRoles() {
                var auth = org.springframework.security.core.context.SecurityContextHolder
                                .getContext().getAuthentication();
                if (auth != null && auth.getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal p
                                && p.roles() != null) {
                        return p.roles();
                }
                return java.util.Set.of();
        }

        /** Runs the central guard for {@code currentUser} at {@code stage}. */
        private void assertActor(Indent indent, Employee currentUser, IndentApprovalGuard.Stage stage) {
                approvalGuard.assertCanActOn(indent, currentUser.getEmpNumber(), callerRoles(), stage);
        }

        /**
         * Owner rule 2026-11-29: every submitted line quantity is a whole number of at least 1. Checked BEFORE
         * anything is saved or cleared, so a bad line leaves the indent exactly as it was. The RM / dept
         * quantities on a request are optional and only checked when present.
         */
        private static void requireWholeQuantities(List<IndentDetailRequest> details) {
                if (details == null) {
                        return;
                }
                int line = 0;
                for (IndentDetailRequest d : details) {
                        line++;
                        String where = "line " + line;
                        WholeQuantity.require(d.quantity(), "Quantity", where);
                        if (d.rmQuantity() != null) {
                                WholeQuantity.require(d.rmQuantity(), "RM quantity", where);
                        }
                        if (d.deptQuantity() != null) {
                                WholeQuantity.require(d.deptQuantity(), "Dept quantity", where);
                        }
                }
        }

        /**
         * Create a new indent with details
         */
        public IndentResponse createIndent(CreateIndentRequest request, String username) {
                logger.info("Creating indent for user: {}", username);

                requireWholeQuantities(request.details());

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Capture optional geo metadata server-side from the creating employee's record. These
                // are informational only and must NEVER block creation — every lookup is null-safe and
                // any missing value simply stays null (the columns are all nullable).
                //   company    ← tbl_map_company_emp (primary/first mapped company), else null
                //   department  ← emp_department, else null
                //   plant       ← NOT set from the employee: emp_location is a LOCATION id and plant is
                //                 a distinct master (tbl_plant_master vs tbl_location_master), so we must
                //                 not write a location id into the plant column. No employee→plant-id
                //                 exists, so plant stays null unless a client explicitly supplies one.
                //   section     ← no employee source; null unless supplied.
                // Each still honours an explicit request value as a fallback so older clients keep working.
                Integer resolvedCompanyId = request.companyId();
                try {
                        List<Integer> creatorCompanyIds =
                                companyEmployeeRepository.findCompanyIdsByEmpNumber(currentUser.getEmpNumber());
                        if (creatorCompanyIds != null && !creatorCompanyIds.isEmpty()) {
                                resolvedCompanyId = creatorCompanyIds.get(0);
                        }
                } catch (Exception e) {
                        logger.warn("Company lookup failed for employee {}; leaving company null",
                                        currentUser.getEmpNumber(), e);
                }
                Integer resolvedDepartmentId = currentUser.getDepartmentId() != null
                        ? currentUser.getDepartmentId() : request.departmentId();
                Integer resolvedPlantId = request.plantId(); // never from emp_location (distinct master)

                // Create indent entity
                Indent indent = new Indent();
                indent.setIndentYear(String.valueOf(Year.now().getValue()));
                indent.setIndentDate(LocalDateTime.now());
                if (resolvedCompanyId != null) {
                        indent.setCompany(entityManager.getReference(Company.class, resolvedCompanyId));
                }
                if (resolvedDepartmentId != null) {
                        indent.setDepartment(entityManager.getReference(Department.class, resolvedDepartmentId));
                }

                // Resolve section: use provided value if valid, otherwise fall back to first active section
                Integer sectionId = (request.sectionId() != null && request.sectionId() > 0)
                        ? request.sectionId() : null;
                if (sectionId == null) {
                        var activeSections = sectionRepository.findByStatus(1, PageRequest.of(0, 1));
                        sectionId = activeSections.isEmpty() ? null : activeSections.getContent().get(0).getId();
                }
                if (sectionId != null) {
                        indent.setSection(entityManager.getReference(Section.class, sectionId));
                }

                if (resolvedPlantId != null) {
                        indent.setPlant(entityManager.getReference(Plant.class, resolvedPlantId));
                }

                // The creator is the requesting employee (form no longer sends a separate employeeId).
                Integer indentEmployeeId = request.employeeId() != null
                        ? request.employeeId() : currentUser.getEmpNumber();
                indent.setEmployee(entityManager.getReference(Employee.class, indentEmployeeId));
                indent.setComments(request.comments());
                indent.setDeliveryDate(request.deliveryDate());
                indent.setCreatedBy(currentUser);
                indent.setStatus(entityManager.getReference(IndentStatus.class, 1)); // soft-delete active flag

                // Initialize three-column workflow status to Pending (ID=1)
                // DEPTHEAD bypass is intentionally NOT applied at creation time.
                // Auto-approval only fires in submitIndent() when the submitter is a DEPTHEAD
                // with no supervisor of their own in the reporting hierarchy.
                indent.setApprovedStatus(entityManager.getReference(IndentStatus.class, 1));
                indent.setFinalStatus(entityManager.getReference(IndentStatus.class, 1));
                indent.setProcurementStatus(entityManager.getReference(IndentStatus.class, 1));

                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                // Generate indent number: legacy-compatible sequential numeric
                // Mirrors legacy getIndentNo1(): ORDER BY indent_id DESC LIMIT 1, parseLong + 1
                String indentNumber = generateLegacyNumericIndentNumber();
                String indentYear = String.valueOf(Year.now().getValue());

                indent.setIndentNumber(indentNumber);
                indent.setIndentYear(indentYear);

                // Save indent first to get ID
                indent = indentRepository.save(indent); // Create indent details
                final Indent savedIndent = indent;
                for (IndentDetailRequest detailReq : request.details()) {
                        IndentDetail detail = new IndentDetail();
                        detail.setMaterial(entityManager.getReference(Material.class, detailReq.materialId()));
                        detail.setCompanyId(detailReq.companyId());
                        detail.setUnitOfMeasure(
                                        entityManager.getReference(UnitOfMeasure.class, detailReq.unitOfMeasureId()));
                        detail.setQuantity(detailReq.quantity());
                        detail.setRmQuantity(detailReq.rmQuantity());
                        detail.setDeptQuantity(detailReq.deptQuantity());
                        detail.setStockAvailable(detailReq.stockAvailable() != null ? detailReq.stockAvailable() : java.math.BigDecimal.ZERO);
                        detail.setPricing(detailReq.pricing() != null ? detailReq.pricing() : java.math.BigDecimal.ZERO);
                        detail.setPurpose(detailReq.purpose());
                        detail.setVendor(detailReq.vendor());
                        detail.setStatus(detailReq.status() != null ? detailReq.status() : 1);
                        detail.setLastModifiedDate(LocalDateTime.now());
                        detail.setLastModifiedBy(currentUser.getEmpNumber());

                        savedIndent.addDetail(detail);
                }

                // Save updated indent with details
                indent = indentRepository.save(savedIndent);

                // Audit log
                auditService.logEntityChange(
                                "CREATE",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Created indent %s with %d line items", indentNumber,
                                                request.details().size()));

                logger.info("Created indent {} with {} details", indentNumber, request.details().size());

                return toIndentResponse(indent);
        }

        /**
         * Get indent by ID
         */
        // TODO(security): add caller-supplied UserPrincipal and check that the requesting
        // user's department matches indent.departmentId, or that the role is ADMIN/SUPERADMIN.
        // Currently any authenticated user can fetch any indent by ID (horizontal privilege gap).
        @Transactional(readOnly = true)
        public IndentResponse getIndentById(Integer id) {
                logger.info("Fetching indent with ID: {}", id);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                return toIndentResponse(indent);
        }

        /**
         * Indent detail for a specific caller: the same response plus {@code canApprove} /
         * {@code canReject}, computed by the central {@link IndentApprovalGuard} so the UI shows action
         * buttons exactly when the server would accept the action (instead of guessing from roles).
         * Procurement can reject at its stage but has no approve step, so canApprove stays false there.
         */
        @Transactional(readOnly = true)
        public IndentResponse getIndentById(Integer id, com.nslindia.procurezone.security.UserPrincipal caller) {
                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));
                IndentResponse response = toIndentResponse(indent);
                if (caller == null || caller.employeeNumber() == null) {
                        return response;
                }
                boolean canApprove = approvalGuard.canActAtCurrentStage(indent, caller.employeeNumber(),
                                caller.roles(), IndentApprovalGuard.Stage.RM, IndentApprovalGuard.Stage.HOD);
                boolean canReject = approvalGuard.canActAtCurrentStage(indent, caller.employeeNumber(),
                                caller.roles(), IndentApprovalGuard.Stage.RM, IndentApprovalGuard.Stage.HOD,
                                IndentApprovalGuard.Stage.PROCUREMENT);
                return response.withActions(canApprove, canReject);
        }

        /**
         * List indents with pagination.
         * approvedStatusId, finalStatusId, procurementStatusId filter by the three-column
         * workflow state; pass null to skip that filter dimension.
         */
        @Transactional(readOnly = true)
        public Page<IndentListResponse> filterIndents(
                        String search, Integer statusId, Integer departmentId, Integer plantId,
                        Integer companyId, LocalDateTime fromDate, LocalDateTime toDate,
                        Integer approvedStatusId, Integer finalStatusId, Integer procurementStatusId,
                        Pageable pageable) {

                // Role-based visibility — FAIL CLOSED. A non-admin principal that cannot be resolved
                // to an employee number (or a request with no/!UserPrincipal principal) NEVER receives
                // the unscoped list; it gets an EMPTY page, logged at ERROR so any recurrence is
                // immediately visible in app.log (this is how we catch the real trigger if it recurs).
                //   ADMIN / SUPERADMIN → global (unscoped, intended)
                //   PROCUREMENT        → only indents that reached procurement stage (approvedStatus=3, finalStatus=4)
                //   DEPTHEAD → own + 2 levels of reports (PLANTMANAGER is ghosted: no list scope of its own)
                //   SUPERVISOR         → own + direct subordinates
                //   USER               → own indents only
                var auth = org.springframework.security.core.context.SecurityContextHolder
                        .getContext().getAuthentication();
                if (auth == null || !(auth.getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal cu)) {
                        // No resolvable principal — fail closed, never leak the full list.
                        logger.error("filterIndents: no UserPrincipal in the security context for a list request "
                                        + "— returning EMPTY rather than unscoped data. Authentication: {}", auth);
                        return Page.empty(pageable);
                }

                java.util.Set<String> roles = cu.roles();
                boolean isGlobal = roles.stream().anyMatch(r ->
                        "SUPERADMIN".equals(r) || "ADMIN".equals(r));

                if (isGlobal) {
                        // ADMIN / SUPERADMIN — unscoped, intended.
                        return indentRepository
                                        .filterIndents(search, statusId, departmentId, plantId, companyId, fromDate, toDate,
                                                       approvedStatusId, finalStatusId, procurementStatusId, pageable)
                                        .map(this::toIndentListResponse);
                }

                boolean isProcurement = roles.contains("PROCUREMENT");
                if (isProcurement) {
                        // PROCUREMENT sees only indents that reached the procurement stage:
                        // approvedStatus=3 (RM approved) + finalStatus=4 (DeptHead approved, forwarded to procurement).
                        // procurementStatus is passed through so the user can still filter by sub-stage.
                        return indentRepository
                                        .filterIndents(search, statusId, departmentId, plantId, companyId, fromDate, toDate,
                                                3, 4, procurementStatusId, pageable)
                                        .map(this::toIndentListResponse);
                }

                // Every remaining role (DEPTHEAD, SUPERVISOR, USER; PLANTMANAGER is ghosted) is creator-scoped and
                // REQUIRES a resolvable employee number. Missing it → fail closed (empty), never unscoped.
                if (cu.employeeNumber() == null) {
                        logger.error("filterIndents: could not resolve an employee number for a non-admin principal "
                                        + "(roles={}) — returning EMPTY rather than unscoped data.", roles);
                        return Page.empty(pageable);
                }

                boolean isDeptScoped = roles.stream().anyMatch(r ->
                        "DEPTHEAD".equals(r));
                if (isDeptScoped) {
                        // 2-level hierarchy: own + direct reports + their direct reports
                        java.util.List<Integer> deptEmpNumbers = new java.util.ArrayList<>();
                        deptEmpNumbers.add(cu.employeeNumber());
                        java.util.List<Integer> deptL1Reports = employeeReportingRepository.findSubordinateNumbers(cu.employeeNumber());
                        deptEmpNumbers.addAll(deptL1Reports);
                        for (Integer l1Emp : deptL1Reports) {
                                deptEmpNumbers.addAll(employeeReportingRepository.findSubordinateNumbers(l1Emp));
                        }
                        return indentRepository
                                        .filterIndentsForCreators(deptEmpNumbers, search, statusId, departmentId, plantId,
                                                companyId, fromDate, toDate, approvedStatusId, finalStatusId,
                                                procurementStatusId, pageable)
                                        .map(this::toIndentListResponse);
                }

                boolean isSupervisor = roles.contains("SUPERVISOR");
                if (isSupervisor) {
                        java.util.List<Integer> empNumbers = new java.util.ArrayList<>();
                        empNumbers.add(cu.employeeNumber());
                        empNumbers.addAll(employeeReportingRepository.findSubordinateNumbers(cu.employeeNumber()));
                        return indentRepository
                                        .filterIndentsForCreators(empNumbers, search, statusId, departmentId, plantId,
                                                companyId, fromDate, toDate, approvedStatusId, finalStatusId,
                                                procurementStatusId, pageable)
                                        .map(this::toIndentListResponse);
                }

                // Default non-admin (USER) — own indents only.
                java.util.List<Integer> ownNumbers = java.util.List.of(cu.employeeNumber());
                return indentRepository
                                .filterIndentsForCreators(ownNumbers, search, statusId, departmentId, plantId,
                                        companyId, fromDate, toDate, approvedStatusId, finalStatusId,
                                        procurementStatusId, pageable)
                                .map(this::toIndentListResponse);
        }

        /**
         * Export indents matching filters — returns up to 50,000 rows for file export.
         * Routes through the role-scoped filterIndents() service method (NOT the raw repository),
         * so the exported rows are EXACTLY what the caller would see in the filtered list — same
         * visibility scope, same filters. This closes a prior leak where export hit the unscoped
         * repository query directly and returned all indents regardless of role.
         */
        @Transactional(readOnly = true)
        public java.util.List<IndentListResponse> exportIndents(
                        String search, Integer statusId, Integer departmentId, Integer plantId,
                        Integer companyId, LocalDateTime fromDate, LocalDateTime toDate,
                        Integer approvedStatusId, Integer finalStatusId, Integer procurementStatusId) {
                Pageable exportPageable = PageRequest.of(0, 50_000,
                        Sort.by("indentDate").descending());
                return filterIndents(search, statusId, departmentId, plantId, companyId, fromDate, toDate,
                                approvedStatusId, finalStatusId, procurementStatusId, exportPageable)
                                .getContent();
        }

        public Page<IndentListResponse> listIndents(Pageable pageable) {
                logger.info("Listing indents with pagination: {}", pageable);

                // A.1 FIX: Apply plant filtering based on user's allowed plants
                List<Integer> allowedPlantIds = plantSecurityService.getAllowedPlantIds();

                // A.2 FIX: Apply department filtering for DEPTHEAD role
                org.springframework.security.core.Authentication auth = org.springframework.security.core.context.SecurityContextHolder
                                .getContext().getAuthentication();

                boolean isDeptHead = false;
                Integer userDeptId = null;

                if (auth != null && auth
                                .getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal principal) {
                        isDeptHead = plantSecurityService.isDeptHead(principal);
                        if (isDeptHead) {
                                userDeptId = plantSecurityService.getUserDepartmentId(principal);
                                logger.debug("A.2 FIX: User is DEPTHEAD, filtering by department: {}", userDeptId);
                        }
                }

                if (allowedPlantIds.isEmpty()) {
                        // User has global access or no plant assigned
                        if (isDeptHead && userDeptId != null) {
                                // A.2 FIX: DEPTHEAD with global plant access - filter by department only
                                logger.debug("DEPTHEAD with global access, filtering by department: {}", userDeptId);
                                return indentRepository.findByDepartmentIdScoped(userDeptId, pageable)
                                                .map(this::toIndentListResponse);
                        }
                        // User has global access - return all indents
                        logger.debug("User has global/no-plant access, returning all indents");
                        return indentRepository.findAll(pageable)
                                        .map(this::toIndentListResponse);
                }

                // User has specific plant access
                if (isDeptHead && userDeptId != null) {
                        // A.2 FIX: DEPTHEAD with specific plant access - filter by both
                        logger.debug("DEPTHEAD filtering by plants: {} and department: {}", allowedPlantIds,
                                        userDeptId);
                        return indentRepository.findByPlantIdInAndDepartmentId(allowedPlantIds, userDeptId, pageable)
                                        .map(this::toIndentListResponse);
                }

                // User has specific plant access - filter by allowed plants
                logger.debug("Filtering indents by plants: {}", allowedPlantIds);
                return indentRepository.findByPlantIdIn(allowedPlantIds, pageable)
                                .map(this::toIndentListResponse);
        }

        /**
         * List indents by status
         */
        @Transactional(readOnly = true)
        public Page<IndentListResponse> listIndentsByStatus(Integer statusId, Pageable pageable) {
                logger.info("Listing indents with status ID: {}", statusId);

                return indentRepository.findByStatusId(statusId, pageable)
                                .map(this::toIndentListResponse);
        }

        /**
         * List indents by employee
         */
        @Transactional(readOnly = true)
        public Page<IndentListResponse> listIndentsByEmployee(Integer empNumber, Pageable pageable) {
                logger.info("Listing indents for employee: {}", empNumber);

                return indentRepository.findByCreatedByEmployeeNumber(empNumber, pageable)
                                .map(this::toIndentListResponse);
        }

        /**
         * Search indents
         */
        @Transactional(readOnly = true)
        public Page<IndentListResponse> searchIndents(String searchTerm, Pageable pageable) {
                logger.info("Searching indents with term: {}", searchTerm);

                return indentRepository.searchIndents(searchTerm, pageable)
                                .map(this::toIndentListResponse);
        }

        /**
         * Update indent (only in Draft status)
         */
        public IndentResponse updateIndent(Integer id, UpdateIndentRequest request, String username) {
                logger.info("Updating indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                // Check if indent is in draft status
                if (indent.getStatus().getId() != 1) {
                        throw new IllegalStateException(
                                        "Only draft indents can be updated. Current status: "
                                                        + indent.getStatus().getName());
                }

                requireWholeQuantities(request.details());

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Update indent fields
                if (request.companyId() != null) {
                        indent.setCompany(entityManager.getReference(Company.class, request.companyId()));
                }
                if (request.departmentId() != null) {
                        indent.setDepartment(entityManager.getReference(Department.class, request.departmentId()));
                }
                if (request.sectionId() != null) {
                        indent.setSection(entityManager.getReference(Section.class, request.sectionId()));
                }
                if (request.plantId() != null) {
                        indent.setPlant(entityManager.getReference(Plant.class, request.plantId()));
                }
                if (request.employeeId() != null) {
                        indent.setEmployee(entityManager.getReference(Employee.class, request.employeeId()));
                }
                if (request.comments() != null) {
                        indent.setComments(request.comments());
                }
                if (request.deliveryDate() != null) {
                        indent.setDeliveryDate(request.deliveryDate());
                }

                // Update details if provided
                if (request.details() != null && !request.details().isEmpty()) {
                        // Remove existing details
                        indent.getDetails().clear();
                        indentDetailRepository.flush();

                        // Add new details
                        for (IndentDetailRequest detailReq : request.details()) {
                                IndentDetail detail = new IndentDetail();
                                detail.setMaterial(entityManager.getReference(Material.class, detailReq.materialId()));
                                detail.setCompanyId(detailReq.companyId());
                                detail.setUnitOfMeasure(entityManager.getReference(UnitOfMeasure.class,
                                                detailReq.unitOfMeasureId()));
                                detail.setQuantity(detailReq.quantity());
                                detail.setRmQuantity(detailReq.rmQuantity());
                                detail.setDeptQuantity(detailReq.deptQuantity());
                                detail.setStockAvailable(detailReq.stockAvailable() != null ? detailReq.stockAvailable() : java.math.BigDecimal.ZERO);
                                detail.setPricing(detailReq.pricing() != null ? detailReq.pricing() : java.math.BigDecimal.ZERO);
                                detail.setPurpose(detailReq.purpose());
                                detail.setVendor(detailReq.vendor());
                                detail.setStatus(detailReq.status() != null ? detailReq.status() : 1);
                                detail.setLastModifiedDate(LocalDateTime.now());
                                detail.setLastModifiedBy(currentUser.getEmpNumber());

                                indent.addDetail(detail);
                        }
                }

                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Audit log
                auditService.logEntityChange(
                                "UPDATE",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Updated indent %s", indent.getIndentNumber()));

                logger.info("Updated indent {}", indent.getIndentNumber());

                return toIndentResponse(indent);
        }

        /**
         * Delete/Cancel indent (soft delete - change status)
         * B.3 FIX: Added cancellation reason support
         */
        public void deleteIndent(Integer id, String username) {
                // Delegate to cancelIndent with no reason (for backward compatibility)
                cancelIndent(id, null, username);
        }

        /**
         * B.3 FIX: Cancel indent with mandatory reason and email notification
         */
        public void cancelIndent(Integer id, String reason, String username) {
                logger.info("Cancelling indent ID: {} by user: {} with reason: {}", id, username, reason);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                // Only draft indents can be cancelled
                if (indent.getStatus().getId() != 1) {
                        throw new IllegalStateException(
                                        "Only draft indents can be cancelled. Current status: "
                                                        + indent.getStatus().getName());
                }

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Change status to 4 (Rejected/Cancelled)
                indent.setStatus(entityManager.getReference(IndentStatus.class, 4));
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                // B.3 FIX: Store cancellation reason in remarks
                if (reason != null && !reason.isBlank()) {
                        String cancellationRemarks = String.format("Cancelled by %s on %s. Reason: %s",
                                        currentUser.getFullName(),
                                        LocalDateTime.now()
                                                        .format(java.time.format.DateTimeFormatter
                                                                        .ofPattern("yyyy-MM-dd HH:mm")),
                                        reason);
                        indent.setRemarks(cancellationRemarks);
                }

                indentRepository.save(indent);

                // Audit log with cancellation reason
                String auditMessage = reason != null
                                ? String.format("Cancelled indent %s. Reason: %s", indent.getIndentNumber(), reason)
                                : String.format("Cancelled indent %s", indent.getIndentNumber());

                auditService.logEntityChange(
                                "CANCEL",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                auditMessage);

                // B.3 FIX: Send email notification to indent creator
                sendCancellationNotification(indent, currentUser, reason);

                logger.info("Cancelled indent {}", indent.getIndentNumber());
        }

        /**
         * B.3 FIX: Send email notification for indent cancellation
         */
        private void sendCancellationNotification(Indent indent, Employee cancelledBy, String reason) {
                try {
                        // Get indent creator
                        Employee indentCreator = indent.getEmployee();
                        if (!raiserMailable(indent, "Cancellation mail")) {
                                return;
                        }

                        // Build email variables
                        java.util.Map<String, Object> variables = new java.util.HashMap<>();
                        variables.put("indentNumber", indent.getIndentNumber());
                        variables.put("creatorName", indentCreator.getFullName());
                        variables.put("cancelledByName", cancelledBy.getFullName());
                        variables.put("cancellationDate", LocalDateTime.now().format(
                                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        variables.put("reason", reason != null ? reason : "No reason provided");
                        variables.put("department",
                                        indent.getDepartment() != null ? indent.getDepartment().getName() : "N/A");

                        // Try to send using template (subject comes from template)
                        boolean sent = emailService.sendEmailFromTemplate(
                                        "INDENT_CANCELLED",
                                        variables,
                                        indentCreator.getEmail(), null, "INDENT", String.valueOf(indent.getId()));

                        if (!sent) {
                                logger.warn("Failed to send cancellation email for indent {}",
                                                indent.getIndentNumber());
                        }
                } catch (Exception e) {
                        logger.error("Error sending cancellation notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
        }

        /**
         * Submit indent for approval
         * 
         * Legacy Business Logic: If the submitter has DEPTHEAD role (role_id=4),
         * the L1 approval is automatically bypassed and the indent goes directly
         * to L2 approval status (submitted with L1 auto-approved).
         */
        public IndentResponse submitIndent(Integer id, String username) {
                logger.info("Submitting indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                // Only draft indents can be submitted
                if (indent.getStatus().getId() != 1) {
                        throw new IllegalStateException(
                                        "Only draft indents can be submitted. Current status: "
                                                        + indent.getStatus().getName());
                }

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Creator-only submit (Package A). The Supervisor / Dept-Head bypasses below attach to
                // the SUBMITTER, so the submitter must be the person the indent is raised by - otherwise
                // a Supervisor could submit someone else's draft and have the RM stage self-approved.
                Integer submitterNo = currentUser.getEmpNumber();
                boolean isCreator = indent.getCreatedBy() != null
                                && submitterNo.equals(indent.getCreatedBy().getEmployeeNumber());
                boolean isRaisedFor = indent.getEmployee() == null
                                || submitterNo.equals(indent.getEmployee().getEmployeeNumber());
                if (!isCreator || !isRaisedFor) {
                        throw new org.springframework.web.server.ResponseStatusException(
                                        org.springframework.http.HttpStatus.FORBIDDEN,
                                        "Only the employee who raised this indent can submit it.");
                }

                // Change status to 2 (Submitted)
                indent.setStatus(entityManager.getReference(IndentStatus.class, 2));
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                // DEPT-LEVEL AUTO-APPROVAL — restored to the pre-097630e rule (2026-10-16): ONLY a
                // DEPTHEAD with NO active reporting manager of their own (the top of the chain — there is
                // no HOD above them) bypasses RM (L1) + Dept-Head (L2) and goes straight to Procurement.
                // 097630e had widened this to "holds DEPTHEAD or PLANTMANAGER, no other condition" to
                // mirror the frontend "Direct to Procurement" popup, which let any multi-role user who
                // also carried DEPTHEAD/PLANTMANAGER (e.g. an RM who is also a Dept Head) skip their own
                // HOD. That popup is removed in the same change. ADMIN/SUPERADMIN never affect routing:
                // isDeptHead matches the normalized DEPTHEAD role only.
                // A SUPERVISOR who is not a dept-level raiser bypasses only the RM stage (they ARE the
                // RM) and lands in the Dept-Head queue (unchanged).
                var bypassAuth = org.springframework.security.core.context.SecurityContextHolder
                        .getContext().getAuthentication();
                java.util.Set<String> raiserRoles =
                        (bypassAuth != null
                                && bypassAuth.getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal bp
                                && bp.roles() != null)
                                        ? bp.roles() : java.util.Set.of();
                boolean isDeptLevelRaiser = bypassAuth != null
                        && bypassAuth.getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal dp
                        && plantSecurityService.isDeptHead(dp)
                        && !employeeReportingRepository.hasSupervisor(currentUser.getEmpNumber());
                boolean isSupervisorRaiser = !isDeptLevelRaiser && raiserRoles.contains("SUPERVISOR");

                if (isDeptLevelRaiser) {
                        logger.info("Dept-level auto-approval: user {} is a DEPTHEAD with no reporting manager — "
                                        + "bypassing L1+L2, routing indent to Procurement", username);

                        // Auto-approve at BOTH L1 and L2 without changes: copy the requested quantity
                        // into rmQuantity AND deptQuantity so the line reflects a completed Dept-Head
                        // approval (the Dept Head column then shows a value, consistent with a manual
                        // l2Approve; deptQuantity stays null only when a Dept Head has NOT yet acted).
                        for (IndentDetail detail : indent.getDetails()) {
                                if (detail.getRmQuantity() == null) {
                                        detail.setRmQuantity(detail.getQuantity());
                                }
                                if (detail.getDeptQuantity() == null) {
                                        detail.setDeptQuantity(detail.getRmQuantity() != null
                                                        ? detail.getRmQuantity() : detail.getQuantity());
                                }
                                detail.setLastModifiedDate(LocalDateTime.now());
                                detail.setLastModifiedBy(currentUser.getEmpNumber());
                        }

                        // Full three-column state: RM approved (approved=3) + Dept-Head approved
                        // (final=4) + arrived at Procurement (procurement=4) — identical to a normal
                        // l2Approve end state, so deriveDisplayStatus(3,4,4) = "Dept. Head Approved"
                        // (procurement stage) instead of stopping at the Dept-Head queue.
                        indent.setStatus(entityManager.getReference(IndentStatus.class, 3)); // Dept Head Approved
                        indent.setApprovedBy(currentUser);
                        indent.setApprovedByDate(LocalDateTime.now());
                        indent.setApprovedStatus(entityManager.getReference(IndentStatus.class, 3));
                        indent.setFinalApprovedBy(currentUser);
                        indent.setFinalApprovedDate(LocalDateTime.now());
                        indent.setFinalStatus(entityManager.getReference(IndentStatus.class, 4));
                        indent.setProcurementStatus(entityManager.getReference(IndentStatus.class, 4));
                        indent.setRemarks("L1+L2 auto-approved (submitter is DEPTHEAD with no reporting manager) — routed to Procurement");
                } else if (isSupervisorRaiser) {
                        logger.info("Supervisor auto-approval: user {} is SUPERVISOR (the RM) — "
                                        + "bypassing the RM stage, routing indent to the Dept-Head queue", username);

                        // Auto-approve L1 only (the Supervisor IS the RM): copy the requested quantity
                        // into rmQuantity. deptQuantity stays NULL — the Dept Head has not acted yet, so
                        // the Dept Head column correctly renders blank until they do.
                        for (IndentDetail detail : indent.getDetails()) {
                                if (detail.getRmQuantity() == null) {
                                        detail.setRmQuantity(detail.getQuantity());
                                        detail.setLastModifiedDate(LocalDateTime.now());
                                        detail.setLastModifiedBy(currentUser.getEmpNumber());
                                }
                        }

                        // Three-column state = RM approved (approved=3), awaiting Dept Head
                        // (finalStatus=1, procurementStatus=1 — left as set at creation). status stays 2
                        // (Submitted). deriveDisplayStatus(3,1,1) = "RM Approved" → the Dept-Head queue
                        // (findDeptHeadQueueForCreators filters approvedStatus=3 AND finalStatus=1).
                        indent.setApprovedBy(currentUser);
                        indent.setApprovedByDate(LocalDateTime.now());
                        indent.setApprovedStatus(entityManager.getReference(IndentStatus.class, 3));
                        indent.setRemarks("L1 auto-approved (submitter is SUPERVISOR / RM) — awaiting Dept Head");
                }

                indent = indentRepository.save(indent);

                // Record workflow action
                boolean autoApproved = isDeptLevelRaiser || isSupervisorRaiser;
                String action = isDeptLevelRaiser ? "SUBMITTED_AUTO_L1_L2"
                                : isSupervisorRaiser ? "SUBMITTED_AUTO_L1" : "SUBMITTED";
                String bypassNote = isDeptLevelRaiser
                                ? "L1+L2 auto-approved (DEPTHEAD with no reporting manager) — routed to Procurement"
                                : isSupervisorRaiser
                                        ? "L1 auto-approved (SUPERVISOR/RM) — awaiting Dept Head"
                                        : null;
                recordWorkflowAction(indent, currentUser, action, bypassNote, 0);

                // Audit log
                String auditMessage = autoApproved
                                ? String.format("Submitted indent %s for approval (%s)", indent.getIndentNumber(), bypassNote)
                                : String.format("Submitted indent %s for approval", indent.getIndentNumber());
                auditService.logEntityChange(
                                "SUBMIT",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                auditMessage);

                logger.info("Submitted indent {} for approval{}", indent.getIndentNumber(),
                                autoApproved ? " (L1+L2 auto-approved → Procurement)" : "");

                // Notify the next actor (adapts to the bypass: RM / Dept Head / Procurement).
                sendIndentSubmittedNotification(indent, currentUser, isDeptLevelRaiser, isSupervisorRaiser);

                return toIndentResponse(indent);
        }

        /**
         * Stage-aware approve, used by the smart route (/approvals/indents/{id}/approve) and the legacy
         * /indents/{id}/approve. The stage is derived from approvedStatus / finalStatus /
         * procurementStatus (NOT the old indent_status column) and the call is handed to the matching
         * stage method, each of which runs the central {@link IndentApprovalGuard} itself:
         *   RM stage          -> {@link #l1Approve}
         *   HOD stage         -> {@link #l2Approve}
         *   Procurement stage -> nothing to approve here; Procurement uses Procurement Update
         * Any other stage fails loudly with a clear message.
         */
        public IndentResponse approveIndent(Integer id, String username, String remarks) {
                logger.info("Approving indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                IndentApprovalGuard.Stage stage = IndentApprovalGuard.stageOf(indent);
                switch (stage) {
                        case RM:
                                return l1Approve(id, new L1ApprovalRequest(remarks, null), username);
                        case HOD:
                                return l2Approve(id, new L2ApprovalRequest(remarks, null), username);
                        case PROCUREMENT: {
                                Employee currentUser = employeeRepository.findByEmail(username)
                                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));
                                // Non-Procurement callers get the 403; Procurement gets the explanation.
                                assertActor(indent, currentUser, IndentApprovalGuard.Stage.PROCUREMENT);
                                throw new IllegalStateException("Indent " + indent.getIndentNumber()
                                                + " is already approved and is with Procurement. Use Procurement Update"
                                                + " to progress it; there is no further approval step.");
                        }
                        default: {
                                Employee currentUser = employeeRepository.findByEmail(username)
                                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));
                                // Throws the stage-mismatch message (draft / rejected / on hold ...).
                                assertActor(indent, currentUser, IndentApprovalGuard.Stage.RM);
                                throw new IllegalStateException("Indent " + indent.getIndentNumber()
                                                + " is not at an approval stage.");
                        }
                }
        }

        /**
         * L1 Approval (RM/Section Head) with quantity adjustment.
         * 
         * This implements the legacy workflow where the Reporting Manager can:
         * 1. Approve the indent for their subordinate
         * 2. Adjust quantities for each line item (rmQuantity field)
         * 3. Add remarks for the adjustment
         * 
         * Status: 2 (Submitted) → 2 (still Submitted, but with L1 approval recorded)
         * The approvedStatus field tracks the L1 approval.
         * 
         * @param id       the indent ID
         * @param request  L1ApprovalRequest with remarks and optional quantity
         *                 adjustments
         * @param username the approving user's email
         * @return updated IndentResponse
         */
        public IndentResponse l1Approve(Integer id, L1ApprovalRequest request, String username) {
                logger.info("L1 Approving indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard: the indent must be AT the RM stage and the caller must be the raiser's
                // own Reporting Manager (holding SUPERVISOR). Never the raiser, never ADMIN-by-role.
                assertActor(indent, currentUser, IndentApprovalGuard.Stage.RM);

                // Apply quantity adjustments if provided. Audit rows are collected here and saved
                // after the indent persists — one row per line that ACTUALLY changed.
                LocalDateTime editedAt = LocalDateTime.now();
                java.util.List<IndentDetailQtyAudit> audits = new java.util.ArrayList<>();
                if (request.adjustments() != null && !request.adjustments().isEmpty()) {
                        for (L1ApprovalRequest.LineItemAdjustment adj : request.adjustments()) {
                                IndentDetail detail = indent.getDetails().stream()
                                                .filter(d -> d.getId().equals(adj.detailId()))
                                                .findFirst()
                                                .orElseThrow(() -> new ResourceNotFoundException(
                                                                "Indent detail not found with ID: " + adj.detailId()));

                                // Sanity bound only (business decision: monotonic-decrease limit removed):
                                // 0 < rmQuantity <= 99999. RM may increase or decrease freely, but not to zero.
                                // Whole number >= 1 (owner rule 2026-11-29) is checked first.
                                WholeQuantity.require(adj.rmQuantity(), "RM quantity", "line item " + adj.detailId());
                                if (adj.rmQuantity().signum() <= 0
                                                || adj.rmQuantity().compareTo(MAX_QUANTITY) > 0) {
                                        throw new IllegalArgumentException(
                                                        String.format("RM quantity (%.2f) must be greater than 0 and at most 99999 for line item %d",
                                                                        adj.rmQuantity(), adj.detailId()));
                                }

                                // Audit only a real change (old = original indent_details_qty).
                                if (adj.rmQuantity().compareTo(detail.getQuantity()) != 0) {
                                        audits.add(new IndentDetailQtyAudit(detail.getId(), "RM",
                                                        detail.getQuantity(), adj.rmQuantity(),
                                                        currentUser.getEmpNumber(), editedAt));
                                }

                                detail.setRmQuantity(adj.rmQuantity());
                                detail.setLastModifiedDate(editedAt);
                                detail.setLastModifiedBy(currentUser.getEmpNumber());

                                logger.debug("L1 adjusted line item {}: qty {} -> rm_qty {}",
                                                adj.detailId(), detail.getQuantity(), adj.rmQuantity());
                        }
                } else {
                        // No adjustments - copy original quantity to rmQuantity for all items
                        for (IndentDetail detail : indent.getDetails()) {
                                if (detail.getRmQuantity() == null) {
                                        detail.setRmQuantity(detail.getQuantity());
                                        detail.setLastModifiedDate(editedAt);
                                        detail.setLastModifiedBy(currentUser.getEmpNumber());
                                }
                        }
                }

                // Update L1 approval fields
                indent.setApprovedBy(currentUser);
                indent.setApprovedByDate(LocalDateTime.now());
                indent.setRemarks(request.remarks());
                indent.setApprovedStatus(entityManager.getReference(IndentStatus.class, 3)); // L1 Approved → DeptHead queue
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Persist the per-line quantity-edit audit trail (authoritative history).
                if (!audits.isEmpty()) {
                        qtyAuditRepository.saveAll(audits);
                }

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "L1_APPROVED", request.remarks(), 1);

                // Audit log
                String adjustmentInfo = request.adjustments() != null
                                ? String.format(" with %d quantity adjustments", request.adjustments().size())
                                : "";
                auditService.logEntityChange(
                                "L1_APPROVE",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("L1 Approved indent %s (RM/Section Head)%s",
                                                indent.getIndentNumber(), adjustmentInfo));

                // Send email notification to indent creator about L1 approval
                sendL1ApprovalNotification(indent, currentUser);

                logger.info("L1 Approved indent {} by RM", indent.getIndentNumber());

                return toIndentResponse(indent);
        }

        /**
         * L1 Rejection (RM/Section Head).
         */
        public IndentResponse l1Reject(Integer id, String username, String remarks) {
                logger.info("L1 Rejecting indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard: RM stage only, by the raiser's own Reporting Manager only.
                assertActor(indent, currentUser, IndentApprovalGuard.Stage.RM);

                // Update L1 rejection fields
                indent.setApprovedBy(currentUser);
                indent.setApprovedByDate(LocalDateTime.now());
                indent.setRemarks(remarks);
                indent.setStatus(entityManager.getReference(IndentStatus.class, 4)); // Rejected
                // tbl_indent_status: 2 = Rejected (4 = Final Approved, which made a reject read "RM Approved").
                // Legacy RM-rejected rows are (approved=2, final=1, procurement=1): same convention.
                indent.setApprovedStatus(entityManager.getReference(IndentStatus.class, 2)); // RM Rejected
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "L1_REJECTED", remarks, 1);

                // Audit log
                auditService.logEntityChange(
                                "L1_REJECT",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("L1 Rejected indent %s: %s", indent.getIndentNumber(), remarks));

                logger.info("L1 Rejected indent {}", indent.getIndentNumber());
                sendL1RejectionNotification(indent, currentUser, remarks);

                return toIndentResponse(indent);
        }

        /**
         * L2 Approval (Department Head) with quantity adjustment.
         * 
         * This implements the legacy workflow where the Department Head can:
         * 1. Approve the indent after L1 approval
         * 2. Further adjust quantities (deptQuantity field)
         * 3. Add remarks
         * 
         * Status: 2 (Submitted with L1 approval) → 3 (Department Head Approved)
         * 
         * @param id       the indent ID
         * @param request  L2ApprovalRequest with remarks and optional quantity
         *                 adjustments
         * @param username the approving user's email
         * @return updated IndentResponse
         */
        public IndentResponse l2Approve(Integer id, L2ApprovalRequest request, String username) {
                logger.info("L2 Approving indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard: HOD stage only (RM stage done or bypassed, A=3 / F=1), by a real
                // DEPTHEAD who is the manager of the RM-stage approver. Replaces the old S==2 and
                // approvedBy!=null checks (which broke after a smart-route approve left S=3).
                assertActor(indent, currentUser, IndentApprovalGuard.Stage.HOD);

                // Apply quantity adjustments if provided. Audit rows collected here, saved after
                // the indent persists — one row per line that ACTUALLY changed.
                LocalDateTime editedAt = LocalDateTime.now();
                java.util.List<IndentDetailQtyAudit> audits = new java.util.ArrayList<>();
                if (request.adjustments() != null && !request.adjustments().isEmpty()) {
                        for (L2ApprovalRequest.LineItemAdjustment adj : request.adjustments()) {
                                IndentDetail detail = indent.getDetails().stream()
                                                .filter(d -> d.getId().equals(adj.detailId()))
                                                .findFirst()
                                                .orElseThrow(() -> new ResourceNotFoundException(
                                                                "Indent detail not found with ID: " + adj.detailId()));

                                // Get the reference quantity (RM quantity if set, otherwise original)
                                java.math.BigDecimal referenceQty = detail.getRmQuantity() != null
                                                ? detail.getRmQuantity()
                                                : detail.getQuantity();

                                // Sanity bound only (business decision: monotonic-decrease limit removed):
                                // 0 < deptQuantity <= 99999. DeptHead may increase or decrease freely, but not to zero.
                                // Whole number >= 1 (owner rule 2026-11-29) is checked first.
                                WholeQuantity.require(adj.deptQuantity(), "Dept quantity", "line item " + adj.detailId());
                                if (adj.deptQuantity().signum() <= 0
                                                || adj.deptQuantity().compareTo(MAX_QUANTITY) > 0) {
                                        throw new IllegalArgumentException(
                                                        String.format("Dept quantity (%.2f) must be greater than 0 and at most 99999 for line item %d",
                                                                        adj.deptQuantity(), adj.detailId()));
                                }

                                // Audit only a real change (old = the reference qty the DeptHead saw).
                                if (adj.deptQuantity().compareTo(referenceQty) != 0) {
                                        audits.add(new IndentDetailQtyAudit(detail.getId(), "DEPTHEAD",
                                                        referenceQty, adj.deptQuantity(),
                                                        currentUser.getEmpNumber(), editedAt));
                                }

                                detail.setDeptQuantity(adj.deptQuantity());
                                detail.setLastModifiedDate(editedAt);
                                detail.setLastModifiedBy(currentUser.getEmpNumber());

                                logger.debug("L2 adjusted line item {}: rm_qty {} -> dept_qty {}",
                                                adj.detailId(), referenceQty, adj.deptQuantity());
                        }
                } else {
                        // No adjustments - copy RM quantity to deptQuantity for all items
                        for (IndentDetail detail : indent.getDetails()) {
                                if (detail.getDeptQuantity() == null) {
                                        java.math.BigDecimal referenceQty = detail.getRmQuantity() != null
                                                        ? detail.getRmQuantity()
                                                        : detail.getQuantity();
                                        detail.setDeptQuantity(referenceQty);
                                        detail.setLastModifiedDate(editedAt);
                                        detail.setLastModifiedBy(currentUser.getEmpNumber());
                                }
                        }
                }

                // Update L2 approval fields
                indent.setFinalApprovedBy(currentUser);
                indent.setFinalApprovedDate(LocalDateTime.now());
                indent.setFinalRemarks(request.remarks());
                indent.setStatus(entityManager.getReference(IndentStatus.class, 3)); // Department Head Approved
                // Three-column state must be (approvedStatus=3, finalStatus=4, procurementStatus=4)
                // so deriveDisplayStatus() returns "Dept. Head Approved" and the frontend
                // awaitingProcurement flag fires correctly.
                indent.setFinalStatus(entityManager.getReference(IndentStatus.class, 4));
                indent.setProcurementStatus(entityManager.getReference(IndentStatus.class, 4));
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Persist the per-line quantity-edit audit trail (authoritative history).
                if (!audits.isEmpty()) {
                        qtyAuditRepository.saveAll(audits);
                }

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "L2_APPROVED", request.remarks(), 2);

                // Audit log
                String adjustmentInfo = request.adjustments() != null
                                ? String.format(" with %d quantity adjustments", request.adjustments().size())
                                : "";
                auditService.logEntityChange(
                                "L2_APPROVE",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("L2 Approved indent %s (Dept Head)%s",
                                                indent.getIndentNumber(), adjustmentInfo));

                // Send email notification
                sendL2ApprovalNotification(indent, currentUser);

                logger.info("L2 Approved indent {} by Dept Head", indent.getIndentNumber());

                return toIndentResponse(indent);
        }

        /**
         * L2 Rejection (Department Head).
         */
        public IndentResponse l2Reject(Integer id, String username, String remarks) {
                logger.info("L2 Rejecting indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard: HOD stage only, by the HOD above the RM-stage approver only.
                assertActor(indent, currentUser, IndentApprovalGuard.Stage.HOD);

                // Update L2 rejection fields
                indent.setFinalApprovedBy(currentUser);
                indent.setFinalApprovedDate(LocalDateTime.now());
                indent.setFinalRemarks(remarks);
                indent.setStatus(entityManager.getReference(IndentStatus.class, 4)); // Rejected
                // tbl_indent_status: 2 = Rejected (4 = Final Approved, i.e. APPROVED, which is what this wrote).
                // Legacy HOD-rejected rows are (approved=3, final=2, procurement=2): same convention, so the
                // indent reads "Dept. Head Rejected" and never reaches the Procurement queue (procurement != 4).
                indent.setFinalStatus(entityManager.getReference(IndentStatus.class, 2)); // Dept. Head Rejected
                indent.setProcurementStatus(entityManager.getReference(IndentStatus.class, 2));
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "L2_REJECTED", remarks, 2);

                // Audit log
                auditService.logEntityChange(
                                "L2_REJECT",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("L2 Rejected indent %s: %s", indent.getIndentNumber(), remarks));

                logger.info("L2 Rejected indent {}", indent.getIndentNumber());
                sendL2RejectionNotification(indent, currentUser, remarks);

                return toIndentResponse(indent);
        }

        /**
         * RM queue: indents waiting at the RM stage whose raiser reports DIRECTLY to the caller.
         * Requires the SUPERVISOR role. Scope comes from the active reporting rows only. The final stage
         * filter makes the list a subset of what {@link IndentApprovalGuard} treats as the RM stage.
         * A raiser with bad reporting data (two managers) still appears for each manager, and the
         * guard then fails loudly with a clear "Reporting-data error" when the row is actioned.
         */
        private List<Indent> rmQueue(Employee actor) {
                Integer actorNo = actor.getEmpNumber();
                if (actorNo == null || !callerRoles().contains(IndentApprovalGuard.ROLE_SUPERVISOR)) {
                        return List.of();
                }
                List<Integer> directReports = employeeReportingRepository.findSubordinateNumbers(actorNo).stream()
                                .filter(n -> n != null && !n.equals(actorNo)).distinct().collect(Collectors.toList());
                if (directReports.isEmpty()) {
                        return List.of();
                }
                return indentRepository.findRmQueueForEmployees(directReports).stream()
                                .filter(i -> IndentApprovalGuard.stageOf(i) == IndentApprovalGuard.Stage.RM)
                                .filter(i -> !IndentApprovalGuard.isRaiser(i, actorNo))
                                .collect(Collectors.toList());
        }

        /**
         * HOD queue: indents waiting at the HOD stage whose RM-stage approver reports DIRECTLY to the
         * caller (raiser -> RM -> this HOD; for the Supervisor bypass the RM-stage approver is the
         * raiser, so it is the Supervisor's own manager). Requires the DEPTHEAD role. ADMIN adds nothing.
         */
        private List<Indent> hodQueue(Employee actor) {
                Integer actorNo = actor.getEmpNumber();
                if (actorNo == null || !callerRoles().contains(IndentApprovalGuard.ROLE_DEPTHEAD)) {
                        return List.of();
                }
                List<Integer> rmStageApprovers = employeeReportingRepository.findSubordinateNumbers(actorNo).stream()
                                .filter(n -> n != null && !n.equals(actorNo)).distinct().collect(Collectors.toList());
                if (rmStageApprovers.isEmpty()) {
                        return List.of();
                }
                return indentRepository.findHodQueueForApprovers(rmStageApprovers).stream()
                                .filter(i -> IndentApprovalGuard.stageOf(i) == IndentApprovalGuard.Stage.HOD)
                                .filter(i -> !IndentApprovalGuard.isRaiser(i, actorNo))
                                .collect(Collectors.toList());
        }

        /**
         * Get pending L1 (RM-stage) approvals for the caller: their direct reports' indents.
         */
        @Transactional(readOnly = true)
        public List<PendingApprovalResponse> getPendingL1Approvals(String username) {
                logger.info("Fetching pending L1 approvals for user: {}", username);

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                return rmQueue(currentUser).stream()
                                .map(this::toPendingApprovalResponse)
                                .collect(Collectors.toList());
        }

        /**
         * Get pending L2 (HOD-stage) approvals for the caller. Scope is the caller's own reporting chain
         * only: SUPERADMIN / ADMIN no longer see a company-wide list.
         */
        @Transactional(readOnly = true)
        public List<PendingApprovalResponse> getPendingL2Approvals(String username) {
                logger.info("Fetching pending L2 approvals for user: {}", username);

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                return hodQueue(currentUser).stream()
                                .map(this::toPendingApprovalResponse)
                                .collect(Collectors.toList());
        }

        /**
         * Send email notification for L1 approval.
         */
        // RM (L1) approved: route to the DEPT HEAD (next approver — the RM's own reporting manager,
        // matching the hierarchy-scoped L2 queue), CC the creator. If no Dept Head resolves, skip
        // (surfaced as a warning) rather than mail the wrong person.
        // Mail-links feature: the Dept Head gets INDENT_ACTION_REQUIRED ("<raiser> raised ... RM approved ... needs
        // your approval", with a link) and the RAISER gets INDENT_RAISER_UPDATE ("approved by RM, waiting for
        // <Dept Head>"). The creator is no longer CC'd on the Dept Head's mail: they have their own mail now, so
        // nobody gets two.
        private void sendL1ApprovalNotification(Indent indent, Employee approver) {
                java.util.List<String> nextActors = java.util.List.of();
                String holder = "your Department Head";
                try {
                        Employee indentCreator = indent.getEmployee();
                        String deptHeadEmail = approver != null
                                        ? workflowRecipientResolver.deptHeadEmailAboveRm(approver.getEmpNumber()).orElse(null)
                                        : null;
                        if (approver != null) {
                                holder = workflowRecipientResolver.reportingManager(approver.getEmpNumber())
                                                .map(e -> nameOf(e, "your Department Head"))
                                                .orElse("your Department Head");
                        }
                        if (deptHeadEmail == null) {
                                logger.warn("No Dept Head recipient resolved for indent {} — L1-approval email not sent",
                                                indent.getIndentNumber());
                        } else {
                                nextActors = java.util.List.of(deptHeadEmail);
                                String raisedBy = nameOf(indentCreator, "N/A");
                                sendActionRequired(indent, "raised by " + raisedBy + ", needs your approval",
                                                "Indent approved by RM, now needs your approval",
                                                raisedBy + " raised indent " + indent.getIndentNumber() + ". "
                                                                + nameOf(approver, "The Reporting Manager")
                                                                + " (Reporting Manager) approved it and it now needs your approval as Department Head.",
                                                "Waiting for your approval (Department Head)",
                                                nextActors, null, null);
                        }
                } catch (Exception e) {
                        logger.error("Error sending L1 approval notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
                sendRaiserUpdate(indent, "approved by RM, waiting for " + holder,
                                "Your indent was approved by your Reporting Manager",
                                nameOf(approver, "Your Reporting Manager") + " (Reporting Manager) approved indent "
                                                + indent.getIndentNumber() + ". It is now waiting for " + holder
                                                + " (Department Head) to approve.",
                                holder + " (Department Head)", nextActors);
        }

        private static String nameOf(Employee e, String fallback) {
                return e != null && e.getFullName() != null && !e.getFullName().isBlank() ? e.getFullName() : fallback;
        }

        /**
         * The raiser can be mailed only when they have a real name@domain address. 12 non-LDAP accounts carry a
         * plain username instead: a send there only fails, so it is skipped with one INFO line. Never blocks.
         */
        private boolean raiserMailable(Indent indent, String what) {
                Employee raiser = indent.getEmployee();
                if (raiser == null) {
                        logger.warn("{} not sent to the raiser: indent {} has no raiser", what, indent.getIndentNumber());
                        return false;
                }
                if (!WorkflowMailRules.isValidEmail(raiser.getEmail())) {
                        logger.info("{} not sent to the raiser of indent {} (employee {}): no valid name@domain email address",
                                        what, indent.getIndentNumber(), raiser.getEmpNumber());
                        return false;
                }
                return true;
        }

        /**
         * Next-actor mail (RM / Dept Head / Procurement): "&lt;raiser&gt; raised indent X ...", with the direct link.
         * The raiser is never CC'd here (they get their own tracking mail). Never throws into the caller's flow.
         */
        private void sendActionRequired(Indent indent, String subjectSuffix, String headline, String message,
                        String statusText, java.util.List<String> to, java.util.List<String> cc,
                        java.util.List<EmailAttachment> attachments) {
                Employee raiser = indent.getEmployee();
                java.util.Map<String, Object> variables = new java.util.HashMap<>();
                variables.put("indentNumber", indent.getIndentNumber());
                variables.put("department", indent.getDepartment() != null ? indent.getDepartment().getName() : "N/A");
                variables.put("raisedBy", nameOf(raiser, "N/A"));
                variables.put("subjectSuffix", subjectSuffix);
                variables.put("headline", headline);
                variables.put("message", message);
                variables.put("statusText", statusText);
                variables.put("eventDate", LocalDateTime.now().format(
                                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                java.util.List<String> safeCc = raiser != null ? WorkflowMailRules.without(cc, raiser.getEmail()) : cc;
                emailService.sendEmailFromTemplate("INDENT_ACTION_REQUIRED", variables, to, safeCc, attachments,
                                "INDENT", String.valueOf(indent.getId()));
        }

        /**
         * Raiser tracking mail: what just happened and who holds the indent now. Sent on every workflow event.
         * Skipped (one INFO line) when the raiser has no valid email; skipped when the raiser is also one of the
         * next actors ({@code nextActors}), because that mail already reaches them (ONE mail, not two).
         * A failure is logged and swallowed: it never blocks the business action.
         */
        private void sendRaiserUpdate(Indent indent, String subjectSuffix, String headline, String message,
                        String holder, java.util.List<String> nextActors) {
                try {
                        if (!raiserMailable(indent, "Tracking mail")) {
                                return;
                        }
                        Employee raiser = indent.getEmployee();
                        if (WorkflowMailRules.contains(nextActors, raiser.getEmail())) {
                                logger.info("Tracking mail for indent {} not sent separately: the raiser (employee {}) is also "
                                                + "the next actor and already gets that mail", indent.getIndentNumber(),
                                                raiser.getEmpNumber());
                                return;
                        }
                        java.util.Map<String, Object> variables = new java.util.HashMap<>();
                        variables.put("indentNumber", indent.getIndentNumber());
                        variables.put("department", indent.getDepartment() != null ? indent.getDepartment().getName() : "N/A");
                        variables.put("raisedBy", nameOf(raiser, "N/A"));
                        variables.put("subjectSuffix", subjectSuffix);
                        variables.put("headline", headline);
                        variables.put("message", message);
                        variables.put("holder", holder);
                        variables.put("eventDate", LocalDateTime.now().format(
                                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        emailService.sendEmailFromTemplate("INDENT_RAISER_UPDATE", variables, raiser.getEmail(), null,
                                        "INDENT", String.valueOf(indent.getId()));
                } catch (Exception e) {
                        logger.error("Error sending tracking mail for indent {}: {}", indent.getIndentNumber(),
                                        e.getMessage(), e);
                }
        }

        /**
         * Send email notification for L2 approval.
         */
        // Dept Head (L2) final approval: route to PROCUREMENT (global role queue) WITH the indent PDF
        // attached, CC the creator's RM. Also invoked on the DEPTHEAD (no reporting manager) submit bypass
        // (indent goes straight to Procurement). Skips (with a warning) if no procurement recipient.
        private void sendL2ApprovalNotification(Indent indent, Employee approver) {
                java.util.List<String> procurementEmails = java.util.List.of();
                Employee indentCreator = indent.getEmployee();
                // The approver IS the raiser on the Dept Head submit bypass (no approval stage applies).
                boolean selfRaised = approver != null && indentCreator != null
                                && java.util.Objects.equals(approver.getEmpNumber(), indentCreator.getEmpNumber());
                try {
                        procurementEmails = workflowRecipientResolver.procurementEmails();
                        if (procurementEmails.isEmpty()) {
                                logger.warn("No Procurement recipients resolved for indent {} — final-approval email not sent",
                                                indent.getIndentNumber());
                        } else {
                                // CC the creator's RM (the previous actor in the chain).
                                java.util.List<String> cc = indentCreator != null
                                                ? workflowRecipientResolver.reportingManagerEmail(indentCreator.getEmpNumber())
                                                                .map(java.util.List::of).orElse(null)
                                                : null;

                                // Attach a PDF of the indent (best-effort — a PDF failure must not block the mail).
                                java.util.List<EmailAttachment> attachments = null;
                                byte[] pdf = buildIndentPdf(indent);
                                if (pdf != null) {
                                        attachments = java.util.List.of(
                                                        EmailAttachment.pdf("indent-" + indent.getIndentNumber() + ".pdf", pdf));
                                }

                                String raisedBy = nameOf(indentCreator, "N/A");
                                sendActionRequired(indent, "raised by " + raisedBy + ", ready for Procurement",
                                                selfRaised ? "Indent from a Department Head, ready for Procurement"
                                                                : "Indent approved by Department Head, ready for Procurement",
                                                selfRaised
                                                                ? raisedBy + " (Department Head) raised indent " + indent.getIndentNumber()
                                                                                + ". No approval stage applies, so it came straight to Procurement."
                                                                : raisedBy + " raised indent " + indent.getIndentNumber() + ". "
                                                                                + nameOf(approver, "The Department Head")
                                                                                + " (Department Head) approved it. It is now with Procurement.",
                                                "Waiting for Procurement", procurementEmails, cc, attachments);
                        }
                } catch (Exception e) {
                        logger.error("Error sending L2 approval notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
                sendRaiserUpdate(indent,
                                selfRaised ? "submitted, waiting for Procurement" : "approved by Department Head, waiting for Procurement",
                                selfRaised ? "Your indent was submitted" : "Your indent was approved by the Department Head",
                                selfRaised
                                                ? "You raised indent " + indent.getIndentNumber() + ". No approval stage applies to you, "
                                                                + "so it is now waiting for Procurement."
                                                : nameOf(approver, "The Department Head") + " (Department Head) approved indent "
                                                                + indent.getIndentNumber() + ". It is now waiting for Procurement.",
                                "Procurement team", procurementEmails);
        }

        private void sendL1RejectionNotification(Indent indent, Employee rejector) {
                sendL1RejectionNotification(indent, rejector, null);
        }

        private void sendL1RejectionNotification(Indent indent, Employee rejector, String remarks) {
                try {
                        Employee indentCreator = indent.getEmployee();
                        if (!raiserMailable(indent, "L1 rejection mail")) {
                                return;
                        }
                        java.util.Map<String, Object> variables = new java.util.HashMap<>();
                        variables.put("indentNumber", indent.getIndentNumber());
                        variables.put("creatorName", indentCreator.getFullName());
                        variables.put("rejectorName", rejector.getFullName());
                        variables.put("rejectionDate", LocalDateTime.now().format(
                                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        variables.put("reason", remarks != null ? remarks : "No reason provided");
                        variables.put("department",
                                        indent.getDepartment() != null ? indent.getDepartment().getName() : "N/A");
                        emailService.sendEmailFromTemplate("INDENT_L1_REJECTED", variables, indentCreator.getEmail(), null,
                                        "INDENT", String.valueOf(indent.getId()));
                } catch (Exception e) {
                        logger.error("Error sending L1 rejection notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
        }

        private void sendL2RejectionNotification(Indent indent, Employee rejector) {
                sendL2RejectionNotification(indent, rejector, null);
        }

        private void sendL2RejectionNotification(Indent indent, Employee rejector, String remarks) {
                try {
                        Employee indentCreator = indent.getEmployee();
                        if (!raiserMailable(indent, "L2 rejection mail")) {
                                return;
                        }
                        java.util.Map<String, Object> variables = new java.util.HashMap<>();
                        variables.put("indentNumber", indent.getIndentNumber());
                        variables.put("creatorName", indentCreator.getFullName());
                        variables.put("rejectorName", rejector.getFullName());
                        variables.put("rejectionDate", LocalDateTime.now().format(
                                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        variables.put("reason", remarks != null ? remarks : "No reason provided");
                        variables.put("department",
                                        indent.getDepartment() != null ? indent.getDepartment().getName() : "N/A");
                        // CC the raiser's RM so the RM knows the HOD rejected their approved indent. Never CC the
                        // rejector: for a Supervisor-raised indent the raiser's manager IS the HOD who rejected.
                        java.util.List<String> cc = workflowRecipientResolver
                                        .reportingManagerEmail(indentCreator.getEmpNumber())
                                        .filter(e -> rejector.getEmail() == null || !e.equalsIgnoreCase(rejector.getEmail()))
                                        .map(java.util.List::of).orElse(null);
                        emailService.sendEmailFromTemplate("INDENT_L2_REJECTED", variables, indentCreator.getEmail(), cc,
                                        "INDENT", String.valueOf(indent.getId()));
                } catch (Exception e) {
                        logger.error("Error sending L2 rejection notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
        }

        /**
         * Indent submitted: notify the NEXT actor, adapting to the submit-time bypass so we never
         * send a broken or duplicate notification:
         * <ul>
         *   <li>DEPTHEAD raiser with no reporting manager (L1+L2 bypassed → straight to Procurement): send the
         *       final-approval → Procurement mail (with PDF), exactly as a normal L2 approval would.
         *       No INDENT_CREATED is sent (there is no RM/DeptHead stage to notify).</li>
         *   <li>SUPERVISOR raiser (L1 bypassed — they ARE the RM): the next actor is the Dept Head,
         *       so INDENT_CREATED ("pending your approval") goes to the Dept Head above the raiser.</li>
         *   <li>Plain USER: INDENT_CREATED goes to the creator's RM (the L1 approver).</li>
         * </ul>
         */
        private void sendIndentSubmittedNotification(Indent indent, Employee raiser,
                        boolean deptLevelRaiser, boolean supervisorRaiser) {
                try {
                        if (deptLevelRaiser) {
                                // Already at Procurement — reuse the exact final-approval routing (+PDF, CC RM).
                                sendL2ApprovalNotification(indent, raiser);
                                return;
                        }

                        Employee creator = indent.getEmployee();
                        // USER → RM; SUPERVISOR raiser (creator IS the RM) → the Dept Head above them.
                        String primary = supervisorRaiser
                                        ? workflowRecipientResolver.deptHeadEmailAboveRm(
                                                        creator != null ? creator.getEmpNumber() : null).orElse(null)
                                        : workflowRecipientResolver.reportingManagerEmail(
                                                        creator != null ? creator.getEmpNumber() : null).orElse(null);
                        String approverLabel = supervisorRaiser ? "Department Head" : "Reporting Manager";
                        String holder = workflowRecipientResolver
                                        .reportingManager(creator != null ? creator.getEmpNumber() : null)
                                        .map(e -> nameOf(e, "your " + approverLabel)).orElse("your " + approverLabel);
                        java.util.List<String> nextActors = primary == null ? java.util.List.of() : java.util.List.of(primary);
                        if (primary == null) {
                                logger.warn("No {} recipient resolved for submitted indent {} — approval mail not sent",
                                                supervisorRaiser ? "Dept Head" : "RM", indent.getIndentNumber());
                        } else {
                                String raisedBy = nameOf(creator, "N/A");
                                sendActionRequired(indent, "raised by " + raisedBy + ", needs your approval",
                                                "New indent needs your approval",
                                                supervisorRaiser
                                                                ? raisedBy + " (Supervisor) raised indent " + indent.getIndentNumber()
                                                                                + ". Reporting Manager approval does not apply to a Supervisor, so it needs your approval as Department Head."
                                                                : raisedBy + " raised indent " + indent.getIndentNumber()
                                                                                + ". It needs your approval as Reporting Manager.",
                                                "Waiting for your approval (" + approverLabel + ")",
                                                nextActors, null, null);
                        }
                        sendRaiserUpdate(indent, "waiting for " + holder,
                                        "Your indent was submitted",
                                        "You raised indent " + indent.getIndentNumber() + ". It is now waiting for " + holder
                                                        + " (" + approverLabel + ") to approve.",
                                        holder + " (" + approverLabel + ")", nextActors);
                } catch (Exception e) {
                        logger.error("Error sending submitted notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
        }

        /**
         * Procurement status changed (Quotations / Negotiation / PO Released / Hold / Cash Buy):
         * notify the indent creator. (Legacy had this coded-but-disabled; re-enabled here.)
         */
        private void sendProcurementStatusNotification(Indent indent, Integer procurementSubStatus,
                        String poNumber, String remarks) {
                try {
                        Employee creator = indent.getEmployee();
                        if (!raiserMailable(indent, "Procurement-status mail")) {
                                return;
                        }

                        String statusName = switch (procurementSubStatus == null ? -1 : procurementSubStatus) {
                                case 5 -> "Quotations Collected";
                                case 6 -> "Negotiation Done";
                                case 7 -> "PO Released";
                                case 8 -> "Hold";
                                case 9 -> "Cash Buy";
                                default -> "Updated";
                        };

                        java.util.Map<String, Object> variables = new java.util.HashMap<>();
                        variables.put("indentNumber", indent.getIndentNumber());
                        variables.put("department",
                                        indent.getDepartment() != null ? indent.getDepartment().getName() : "N/A");
                        variables.put("creatorName", creator.getFullName());
                        variables.put("procurementStatus", statusName);
                        variables.put("poNumber", poNumber != null ? poNumber : "N/A");
                        variables.put("statusDate", LocalDateTime.now().format(
                                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
                        variables.put("remarks", remarks != null ? remarks : "No remarks");

                        emailService.sendEmailFromTemplate("INDENT_PROCUREMENT_STATUS_CHANGED", variables,
                                        creator.getEmail(), null, "INDENT", String.valueOf(indent.getId()));
                } catch (Exception e) {
                        logger.error("Error sending procurement-status notification for indent {}: {}",
                                        indent.getIndentNumber(), e.getMessage(), e);
                }
        }

        /**
         * Build a PDF of the indent for the final-approval → Procurement email attachment.
         * Reuses the existing OpenPDF-based {@link PdfReportService} (Apache-2.0 licensed) — no new
         * dependency, no iText. Best-effort: returns null on any failure so the email still sends.
         */
        private byte[] buildIndentPdf(Indent indent) {
                try {
                        java.util.List<IndentPdfData.IndentItemPdfData> items = new java.util.ArrayList<>();
                        int sn = 1;
                        if (indent.getDetails() != null) {
                                for (IndentDetail d : indent.getDetails()) {
                                        items.add(IndentPdfData.IndentItemPdfData.builder()
                                                        .serialNumber(sn++)
                                                        .materialCode(d.getMaterial() != null ? d.getMaterial().getCode() : null)
                                                        .materialName(d.getMaterial() != null ? d.getMaterial().getName() : null)
                                                        .uomName(d.getUnitOfMeasure() != null ? d.getUnitOfMeasure().getName() : null)
                                                        .quantity(d.getQuantity())
                                                        .build());
                                }
                        }
                        Employee creator = indent.getEmployee();
                        IndentPdfData data = IndentPdfData.builder()
                                        .indentNumber(indent.getIndentNumber())
                                        .indentDate(indent.getIndentDate())
                                        .departmentName(indent.getDepartment() != null ? indent.getDepartment().getName() : null)
                                        .requestorName(creator != null ? creator.getFullName() : null)
                                        .status(indent.getStatus() != null ? indent.getStatus().getName() : null)
                                        .items(items)
                                        .totalItems(items.size())
                                        .build();
                        return pdfReportService.generateIndentPdf(data);
                } catch (Exception e) {
                        logger.error("Failed to build indent PDF for {}: {}",
                                        indent.getIndentNumber(), e.getMessage());
                        return null;
                }
        }

        /**
         * Reject indent
         */
        public IndentResponse rejectIndent(Integer id, String username, String remarks) {
                logger.info("Rejecting indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard (stage derived from the workflow columns): the RM may reject only at the
                // RM stage, the HOD only at the HOD stage, Procurement only at the Procurement stage -
                // each only for their own indents. A rejected / draft / held indent is refused.
                IndentApprovalGuard.Stage stage = approvalGuard.assertCanActAtCurrentStage(indent,
                                currentUser.getEmpNumber(), callerRoles(), IndentApprovalGuard.Stage.RM,
                                IndentApprovalGuard.Stage.HOD, IndentApprovalGuard.Stage.PROCUREMENT);

                // Package C: hand off by stage so every reject writes its OWN correct terminal state and records
                // the right approver (the old code overwrote approvedBy with the HOD and wrote approvedStatus=4
                // for every stage). RM -> l1Reject, HOD -> l2Reject, Procurement -> below.
                if (stage == IndentApprovalGuard.Stage.RM) {
                        return l1Reject(id, username, remarks);
                }
                if (stage == IndentApprovalGuard.Stage.HOD) {
                        return l2Reject(id, username, remarks);
                }

                // Procurement stage: rejected state = status 4 + procurementStatus 2 ("Rejected"); the RM and HOD
                // approvals above it stay as they were, and the label reads "Procurement Rejected".
                indent.setProcurementBy(currentUser);
                indent.setProcurementRemarks(remarks);
                indent.setStatus(entityManager.getReference(IndentStatus.class, 4)); // Rejected
                indent.setProcurementStatus(entityManager.getReference(IndentStatus.class, 2));
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                recordWorkflowAction(indent, currentUser, "PROCUREMENT_REJECTED", remarks, 3);

                auditService.logEntityChange(
                                "PROCUREMENT_REJECT",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Procurement rejected indent %s: %s", indent.getIndentNumber(), remarks));

                logger.info("Procurement rejected indent {}", indent.getIndentNumber());

                // The raiser is told (there is no next actor: the indent is closed). Never blocks the reject.
                sendRaiserUpdate(indent, "rejected by Procurement", "Your indent was rejected by Procurement",
                                nameOf(currentUser, "Procurement") + " (Procurement) rejected indent " + indent.getIndentNumber()
                                                + ". Reason: " + (remarks != null && !remarks.isBlank() ? remarks : "No reason provided")
                                                + ". Please review and raise a corrected indent if needed.",
                                "Nobody: the indent is closed (rejected)", java.util.List.of());

                return toIndentResponse(indent);
        }

        /**
         * Put indent on hold
         * Any approved status → Status 7 (On Hold)
         */
        public IndentResponse holdIndent(Integer id, String username, String remarks) {
                logger.info("Putting indent ID: {} on hold by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                // Can only hold indents in approval workflow (status 2-5)
                int currentStatus = indent.getStatus().getId();
                if (currentStatus < 2 || currentStatus > 5) {
                        throw new IllegalStateException(
                                        "Cannot hold indent in current status: " + indent.getStatus().getName() +
                                                        ". Only indents in approval workflow can be held.");
                }

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Store previous status for resuming (use remarks to track)
                String holdRemarks = String.format("HOLD_FROM_STATUS_%d: %s", currentStatus, remarks);

                // Update hold fields
                indent.setStatus(entityManager.getReference(IndentStatus.class, 7)); // On Hold
                indent.setRemarks(holdRemarks);
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "ON_HOLD", remarks, currentStatus);

                // Audit log
                auditService.logEntityChange(
                                "HOLD",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Put indent %s on hold: %s", indent.getIndentNumber(), remarks));

                logger.info("Put indent {} on hold", indent.getIndentNumber());

                return toIndentResponse(indent);
        }

        /**
         * Complete indent
         * Status 5 (Procurement Approved) → Status 8 (Completed)
         */
        public IndentResponse completeIndent(Integer id, String username, String remarks) {
                logger.info("Completing indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                // Only procurement approved indents can be completed (status = 5)
                if (indent.getStatus().getId() != 5) {
                        throw new IllegalStateException(
                                        "Only procurement approved indents can be completed. Current status: "
                                                        + indent.getStatus().getName());
                }

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Update completion fields
                indent.setStatus(entityManager.getReference(IndentStatus.class, 8)); // Completed
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "COMPLETED", remarks, 4);

                // Audit log
                auditService.logEntityChange(
                                "COMPLETE",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Completed indent %s", indent.getIndentNumber()));

                logger.info("Completed indent {}", indent.getIndentNumber());

                return toIndentResponse(indent);
        }

        /**
         * Resume indent from hold
         * Status 7 (On Hold) → Previous status (decoded from remarks) or Status 3
         */
        public IndentResponse resumeIndent(Integer id, String username, String remarks) {
                logger.info("Resuming indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                // Only on hold indents can be resumed (status = 7)
                if (indent.getStatus().getId() != 7) {
                        throw new IllegalStateException(
                                        "Only on-hold indents can be resumed. Current status: "
                                                        + indent.getStatus().getName());
                }

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Try to restore previous status from remarks
                int previousStatus = 3; // Default to Dept Head Approved
                String currentRemarks = indent.getRemarks();
                if (currentRemarks != null && currentRemarks.startsWith("HOLD_FROM_STATUS_")) {
                        try {
                                int underscoreIdx = currentRemarks.indexOf(":", 17);
                                if (underscoreIdx > 0) {
                                        previousStatus = Integer.parseInt(currentRemarks.substring(17, underscoreIdx));
                                }
                        } catch (NumberFormatException e) {
                                logger.warn("Could not parse previous status from remarks, defaulting to 3");
                        }
                }

                // Update resume fields
                indent.setStatus(entityManager.getReference(IndentStatus.class, previousStatus));
                indent.setRemarks(remarks != null ? remarks : "Resumed from hold");
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                // Record workflow action
                recordWorkflowAction(indent, currentUser, "RESUMED", remarks, previousStatus);

                // Audit log
                auditService.logEntityChange(
                                "RESUME",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Resumed indent %s to status %d", indent.getIndentNumber(),
                                                previousStatus));

                logger.info("Resumed indent {} to status {}", indent.getIndentNumber(), previousStatus);

                return toIndentResponse(indent);
        }

        /**
         * Update procurement sub-stage on an indent.
         * Sub-status values (indent_procurement_status FK):
         *   5 = Quotations Collected, 6 = Negotiation Done,
         *   7 = PO Released (poNumber + deliveryDate required),
         *   8 = Hold (remarks required), 9 = Cash Buy (deliveryDate required)
         */
        public IndentResponse updateProcurementStatus(
                        Integer id, String username,
                        Integer procurementSubStatus, String poNumber,
                        java.time.LocalDate deliveryDate, String remarks) {
                logger.info("Updating procurement sub-status on indent {} to {} by {}", id, procurementSubStatus, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard: Procurement stage only (RM + HOD approved, not rejected/cancelled), and
                // only a real PROCUREMENT user. ADMIN confers nothing; a rejected indent is refused.
                assertActor(indent, currentUser, IndentApprovalGuard.Stage.PROCUREMENT);

                // Validate required fields per sub-status
                if (procurementSubStatus == 7 && (poNumber == null || deliveryDate == null)) {
                        throw new IllegalArgumentException("PO Released requires poNumber and deliveryDate");
                }
                if (procurementSubStatus == 8 && (remarks == null || remarks.isBlank())) {
                        throw new IllegalArgumentException("Hold requires remarks");
                }
                if (procurementSubStatus == 9 && deliveryDate == null) {
                        throw new IllegalArgumentException("Cash Buy requires deliveryDate");
                }

                indent.setProcurementStatus(entityManager.getReference(IndentStatus.class, procurementSubStatus));
                if (poNumber != null) indent.setPoNumber(poNumber);
                if (deliveryDate != null) indent.setDeliveryDate(deliveryDate);
                if (remarks != null) indent.setProcurementRemarks(remarks);
                indent.setProcurementBy(currentUser);
                indent.setLastModifiedDate(LocalDateTime.now());
                indent.setLastModifiedBy(currentUser.getEmpNumber());

                indent = indentRepository.save(indent);

                auditService.logEntityChange(
                                "PROCUREMENT_UPDATE",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Procurement sub-status updated to %d on indent %s",
                                                procurementSubStatus, indent.getIndentNumber()));

                // Notify the indent creator of the procurement status change.
                sendProcurementStatusNotification(indent, procurementSubStatus, poNumber, remarks);

                return toIndentResponse(indent);
        }

        /**
         * Request additional information on an indent
         */
        public IndentResponse requestInfo(Integer id, String username, String infoRequested) {
                logger.info("Requesting info on indent ID: {} by user: {}", id, username);

                Indent indent = indentRepository.findById(id)
                                .orElseThrow(() -> new ResourceNotFoundException("Indent not found with ID: " + id));

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                // Central guard: only the actor whose turn it is (RM at the RM stage, HOD at the HOD
                // stage) may ask for more information; no ADMIN, no Procurement, no bystanders.
                approvalGuard.assertCanActAtCurrentStage(indent, currentUser.getEmpNumber(), callerRoles(),
                                IndentApprovalGuard.Stage.RM, IndentApprovalGuard.Stage.HOD);

                // Record workflow action for info request
                recordWorkflowActionWithInfo(indent, currentUser, "INFO_REQUESTED", infoRequested, null, 1);

                // Audit log
                auditService.logEntityChange(
                                "REQUEST_INFO",
                                "Indent",
                                indent.getId(),
                                currentUser.getEmpNumber(),
                                username,
                                String.format("Requested additional info on indent %s", indent.getIndentNumber()));

                logger.info("Requested additional info on indent {}", indent.getIndentNumber());

                return toIndentResponse(indent);
        }

        /**
         * Pending approvals for the calling user: ONLY the user's own scope, never wider (Package A).
         *  - holds SUPERVISOR: indents waiting at the RM stage for their direct reports
         *  - holds DEPTHEAD:   indents waiting at the HOD stage under them (their direct reports' approvals)
         * A user holding both roles gets both lists. ADMIN / SUPERADMIN / PLANTMANAGER add NOTHING: an
         * ADMIN-only user gets an empty list (the old global fallback queue is gone). The optional
         * departmentId only NARROWS the result.
         */
        @Transactional(readOnly = true)
        public List<PendingApprovalResponse> getPendingApprovals(String username, Integer departmentId) {
                logger.info("Fetching pending approvals for user: {} in department: {}", username, departmentId);

                Employee currentUser = employeeRepository.findByEmail(username)
                                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));

                List<Indent> scope = new java.util.ArrayList<>(rmQueue(currentUser));
                scope.addAll(hodQueue(currentUser));

                return scope.stream()
                                .filter(i -> departmentId == null
                                                || (i.getDepartment() != null && departmentId.equals(i.getDepartment().getId())))
                                .map(this::toPendingApprovalResponse)
                                .collect(Collectors.toList());
        }

        /**
         * Get approval workflow history for an indent
         */
        @Transactional(readOnly = true)
        public List<ApprovalWorkflowResponse> getApprovalHistory(Integer indentId) {
                logger.info("Fetching approval history for indent ID: {}", indentId);

                // Verify indent exists
                indentRepository.findById(indentId)
                                .orElseThrow(() -> new ResourceNotFoundException(
                                                "Indent not found with ID: " + indentId));

                List<ApprovalWorkflow> history = approvalWorkflowRepository
                                .findByIndentIdOrderByActionDateAsc(indentId);

                return history.stream()
                                .map(this::toApprovalWorkflowResponse)
                                .collect(Collectors.toList());
        }

        /**
         * Get indents by department (for Department Head)
         */
        @Transactional(readOnly = true)
        public Page<IndentListResponse> getIndentsByDepartment(Integer departmentId, Pageable pageable) {
                logger.info("Fetching indents for department ID: {}", departmentId);

                return indentRepository.findByDepartmentId(departmentId, pageable)
                                .map(this::toIndentListResponse);
        }

        // Helper methods

        /**
         * Record workflow action
         */
        private void recordWorkflowAction(Indent indent, Employee approver, String action, String remarks,
                        Integer level) {
                ApprovalWorkflow workflow = new ApprovalWorkflow();
                workflow.setIndent(indent);
                workflow.setApprover(approver);
                workflow.setAction(action);
                workflow.setActionDate(LocalDateTime.now());
                workflow.setRemarks(remarks);
                workflow.setLevel(level);

                approvalWorkflowRepository.save(workflow);
                logger.debug("Recorded workflow action: {} by {} for indent {}", action, approver.getEmpName(),
                                indent.getIndentNumber());
        }

        /**
         * Record workflow action with info request
         */
        private void recordWorkflowActionWithInfo(Indent indent, Employee approver, String action, String infoRequested,
                        String remarks, Integer level) {
                ApprovalWorkflow workflow = new ApprovalWorkflow();
                workflow.setIndent(indent);
                workflow.setApprover(approver);
                workflow.setAction(action);
                workflow.setActionDate(LocalDateTime.now());
                workflow.setInfoRequested(infoRequested);
                workflow.setRemarks(remarks);
                workflow.setLevel(level);

                approvalWorkflowRepository.save(workflow);
                logger.debug("Recorded workflow action: {} by {} for indent {}", action, approver.getEmpName(),
                                indent.getIndentNumber());
        }

        private PendingApprovalResponse toPendingApprovalResponse(Indent indent) {
                // Get the submission date from workflow history
                LocalDateTime submittedDate = indent.getLastModifiedDate();

                return new PendingApprovalResponse(
                                indent.getId(),
                                indent.getIndentNumber(),
                                indent.getIndentDate(),
                                indent.getCompany() != null ? indent.getCompany().getName() : null,
                                indent.getDepartment() != null ? indent.getDepartment().getName() : null,
                                indent.getEmployee() != null ? indent.getEmployee().getEmpName() : null,
                                indent.getDeliveryDate(),
                                indent.getStatus() != null ? indent.getStatus().getName() : null,
                                indent.getDetails().size(),
                                submittedDate);
        }

        private ApprovalWorkflowResponse toApprovalWorkflowResponse(ApprovalWorkflow workflow) {
                return new ApprovalWorkflowResponse(
                                workflow.getId(),
                                workflow.getIndent() != null ? workflow.getIndent().getId() : null,
                                workflow.getApprover() != null ? workflow.getApprover().getEmployeeNumber() : null,
                                workflow.getApprover() != null ? workflow.getApprover().getEmpName() : null,
                                workflow.getAction(),
                                workflow.getActionDate(),
                                workflow.getRemarks(),
                                workflow.getLevel(),
                                workflow.getInfoRequested());
        }

        // Mapping methods

        private IndentResponse toIndentResponse(Indent indent) {
                // Cache company-name lookups per distinct materialId so we do at most one query
                // per material across all line items of this indent.
                Map<Integer, String> companiesByMaterial = new java.util.HashMap<>();
                // Cache current-stock lookups per distinct materialId (one query per material).
                Map<Integer, java.math.BigDecimal> stockByMaterial = new java.util.HashMap<>();
                // Per-line quantity-edit history, resolved from the audit table in one query.
                Map<Integer, java.util.List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> historyByDetail =
                                buildIndentQtyHistory(indent.getDetails());
                List<IndentDetailResponse> detailResponses = indent.getDetails().stream()
                                .map(detail -> toIndentDetailResponse(detail, companiesByMaterial, stockByMaterial, historyByDetail))
                                .collect(Collectors.toList());

                return new IndentResponse(
                                indent.getId(),
                                indent.getIndentNumber(),
                                indent.getIndentYear(),
                                indent.getIndentDate(),
                                indent.getCompany() != null ? indent.getCompany().getId() : null,
                                indent.getCompany() != null ? indent.getCompany().getName() : null,
                                indent.getDepartment() != null ? indent.getDepartment().getId() : null,
                                indent.getDepartment() != null ? indent.getDepartment().getName() : null,
                                indent.getSection() != null ? indent.getSection().getId() : null,
                                indent.getSection() != null ? indent.getSection().getName() : null,
                                indent.getPlant() != null ? indent.getPlant().getId() : null,
                                indent.getPlant() != null ? indent.getPlant().getName() : null,
                                indent.getEmployee() != null ? indent.getEmployee().getEmployeeNumber().intValue()
                                                : null,
                                indent.getEmployee() != null ? indent.getEmployee().getEmpName() : null,
                                indent.getComments(),
                                indent.getDeliveryDate(),
                                indent.getPoNumber(),
                                indent.getCreatedBy() != null ? indent.getCreatedBy().getEmployeeNumber().intValue()
                                                : null,
                                indent.getCreatedBy() != null ? indent.getCreatedBy().getEmpName() : null,
                                indent.getApprovedBy() != null ? indent.getApprovedBy().getEmployeeNumber().intValue()
                                                : null,
                                indent.getApprovedBy() != null ? indent.getApprovedBy().getEmpName() : null,
                                indent.getApprovedByDate(),
                                indent.getFinalApprovedBy() != null
                                                ? indent.getFinalApprovedBy().getEmployeeNumber().intValue()
                                                : null,
                                indent.getFinalApprovedBy() != null ? indent.getFinalApprovedBy().getEmpName() : null,
                                indent.getFinalApprovedDate(),
                                indent.getProcurementBy() != null
                                                ? indent.getProcurementBy().getEmployeeNumber().intValue()
                                                : null,
                                indent.getProcurementBy() != null ? indent.getProcurementBy().getEmpName() : null,
                                indent.getRemarks(),
                                indent.getFinalRemarks(),
                                indent.getStatus() != null ? indent.getStatus().getId() : null,
                                resolveStatusLabel(indent.getStatus()),
                                indent.getApprovedStatus() != null ? indent.getApprovedStatus().getId() : null,
                                resolveStatusLabel(indent.getApprovedStatus()),
                                indent.getFinalStatus() != null ? indent.getFinalStatus().getId() : null,
                                resolveStatusLabel(indent.getFinalStatus()),
                                indent.getProcurementStatus() != null ? indent.getProcurementStatus().getId() : null,
                                resolveStatusLabel(indent.getProcurementStatus()),
                                indent.getLastModifiedDate(),
                                indent.getLastModifiedBy(),
                                displayStatusFor(indent),
                                detailResponses,
                                IndentApprovalGuard.stageOf(indent).name(),
                                false,   // caller-specific: set by getIndentById(id, caller) only
                                false);
        }

        private IndentDetailResponse toIndentDetailResponse(IndentDetail detail,
                        Map<Integer, String> companiesByMaterial,
                        Map<Integer, java.math.BigDecimal> stockByMaterial,
                        Map<Integer, java.util.List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> historyByDetail) {
                Integer materialId = detail.getMaterial() != null ? detail.getMaterial().getId() : null;
                String companies = resolveLineCompany(detail.getCompanyId(), materialId, companiesByMaterial);
                java.math.BigDecimal currentStock = resolveCurrentStock(materialId, stockByMaterial);
                // Effective = the most-advanced stage's value: dept ?? rm ?? original.
                java.math.BigDecimal effective = detail.getDeptQuantity() != null ? detail.getDeptQuantity()
                                : (detail.getRmQuantity() != null ? detail.getRmQuantity() : detail.getQuantity());
                java.util.List<com.nslindia.procurezone.common.dto.QuantityEditDTO> history =
                                historyByDetail.getOrDefault(detail.getId(), java.util.List.of());
                return new IndentDetailResponse(
                                detail.getId(),
                                materialId,
                                detail.getMaterial() != null ? detail.getMaterial().getCode() : null,
                                detail.getMaterial() != null ? detail.getMaterial().getName() : null,
                                detail.getMaterial() != null ? detail.getMaterial().getDescription() : null,
                                detail.getUnitOfMeasure() != null ? detail.getUnitOfMeasure().getId() : null,
                                detail.getUnitOfMeasure() != null ? detail.getUnitOfMeasure().getCode() : null,
                                detail.getUnitOfMeasure() != null ? detail.getUnitOfMeasure().getName() : null,
                                detail.getQuantity(),
                                detail.getRmQuantity(),
                                detail.getDeptQuantity(),
                                effective,
                                detail.getStockAvailable(),
                                detail.getPricing(),
                                detail.getPurpose(),
                                detail.getVendor(),
                                detail.getStatus(),
                                detail.getCompanyId(),
                                companies,
                                history,
                                currentStock);
        }

        /**
         * Current authoritative stock for a material — aggregated map_quantity_stores across all
         * companies/plants (same source as the material dropdown / Inventory). Cached per materialId.
         */
        private java.math.BigDecimal resolveCurrentStock(Integer materialId, Map<Integer, java.math.BigDecimal> cache) {
                if (materialId == null) return null;
                return cache.computeIfAbsent(materialId, id ->
                                companyPlantMaterialMapRepository.sumQuantityByMaterial(id)
                                                .orElse(java.math.BigDecimal.ZERO));
        }

        /**
         * Builds each line item's quantity-edit history (oldest first) from the indent audit table,
         * in a single query. Editor emp-numbers are resolved to names with a per-call cache.
         */
        private Map<Integer, java.util.List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> buildIndentQtyHistory(
                        java.util.List<IndentDetail> details) {
                Map<Integer, java.util.List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> byDetail =
                                new java.util.HashMap<>();
                java.util.List<Integer> detailIds = details.stream()
                                .map(IndentDetail::getId)
                                .filter(java.util.Objects::nonNull)
                                .collect(Collectors.toList());
                if (detailIds.isEmpty()) return byDetail;

                Map<Integer, String> nameCache = new java.util.HashMap<>();
                for (IndentDetailQtyAudit a : qtyAuditRepository.findByDetailIdInOrderByEditedAtAsc(detailIds)) {
                        String editorName = nameCache.computeIfAbsent(a.getEditedBy(), empNo ->
                                        employeeRepository.findById(empNo).map(Employee::getEmpName)
                                                        .orElse("Emp #" + empNo));
                        byDetail.computeIfAbsent(a.getDetailId(), k -> new java.util.ArrayList<>())
                                        .add(new com.nslindia.procurezone.common.dto.QuantityEditDTO(
                                                        a.getStage(), a.getOldQuantity(), a.getNewQuantity(),
                                                        editorName, a.getEditedAt()));
                }
                return byDetail;
        }

        /**
         * Resolve the comma-separated list of company names stocking a material, using a
         * per-request cache so each distinct materialId is queried at most once. Line items
         * do not capture their own company, so we return ALL active companies for the material.
         * Null/empty resolves to "".
         */
        private String resolveCompaniesForMaterial(Integer materialId, Map<Integer, String> cache) {
                if (materialId == null) return "";
                return cache.computeIfAbsent(materialId, id -> {
                        List<String> names = companyPlantMaterialMapRepository.findCompanyNamesByMaterial(id);
                        return (names == null || names.isEmpty()) ? "" : String.join(", ", names);
                });
        }

        /**
         * Company shown for a line item: the SPECIFIC company selected at creation, when captured.
         * Newer line items store the chosen companyId, so we show just that one company's name.
         * Legacy rows (companyId == null, or a company id that no longer resolves) fall back to the
         * multi-company resolver so they don't display blank. entityManager.find is L1-cached within
         * the transaction, so repeated look-ups of the same company cost nothing extra.
         */
        private String resolveLineCompany(Integer lineCompanyId, Integer materialId, Map<Integer, String> cache) {
                if (lineCompanyId != null) {
                        Company company = entityManager.find(Company.class, lineCompanyId);
                        if (company != null && company.getName() != null) {
                                return company.getName();
                        }
                }
                return resolveCompaniesForMaterial(materialId, cache);
        }

        private IndentListResponse toIndentListResponse(Indent indent) {
                // Cache company-name lookups per distinct materialId so we query each material at most
                // once across this indent's line items (reuses the same Map-repo resolver as the detail page).
                Map<Integer, String> companiesByMaterial = new java.util.HashMap<>();
                return new IndentListResponse(
                                indent.getId(),
                                indent.getIndentNumber(),
                                indent.getIndentYear(),
                                indent.getIndentDate(),
                                indent.getCompany() != null ? indent.getCompany().getName() : null,
                                indent.getDepartment() != null ? indent.getDepartment().getName() : null,
                                indent.getEmployee() != null ? indent.getEmployee().getEmpName() : null,
                                indent.getDeliveryDate(),
                                resolveStatusLabel(indent.getStatus()),
                                indent.getStatus() != null ? indent.getStatus().getId() : null,
                                indent.getApprovedStatus() != null ? indent.getApprovedStatus().getId() : null,
                                indent.getFinalStatus() != null ? indent.getFinalStatus().getId() : null,
                                indent.getProcurementStatus() != null ? indent.getProcurementStatus().getId() : null,
                                indent.getDetails().size(),
                                displayStatusFor(indent),
                                indent.getLastModifiedDate(),
                                indent.getDetails().stream()
                                        .map(d -> new IndentListResponse.ItemSummary(
                                                d.getMaterial() != null ? d.getMaterial().getName() : null,
                                                d.getMaterial() != null ? d.getMaterial().getDescription() : null,
                                                resolveLineCompany(
                                                        d.getCompanyId(),
                                                        d.getMaterial() != null ? d.getMaterial().getId() : null,
                                                        companiesByMaterial),
                                                d.getUnitOfMeasure() != null ? d.getUnitOfMeasure().getCode() : null,
                                                d.getQuantity()))
                                        .collect(Collectors.toList()));
        }

        /**
         * Generate the next indent number using the legacy sequential approach.
         *
         * Step 1 — mirrors legacy getIndentNo1():
         *   fetch the most recently inserted record (ORDER BY indent_id DESC LIMIT 1),
         *   parse indent_no as Long, increment by 1.
         *
         * Step 2 — fallback when the latest record has a non-numeric indent_no
         *   (e.g. alphanumeric records created by a previous mis-configured deployment):
         *   scan all rows, take MAX of those whose indent_no is purely numeric, +1.
         *
         * Step 3 — no numeric records at all: start from 1.
         */
        private String generateLegacyNumericIndentNumber() {
                List<String> latest = indentRepository.findLatestIndentNumbers(PageRequest.of(0, 1));
                if (!latest.isEmpty() && latest.get(0) != null) {
                        try {
                                return String.valueOf(Long.parseLong(latest.get(0)) + 1);
                        } catch (NumberFormatException e) {
                                logger.warn("Latest indent_no '{}' is non-numeric; falling back to MAX numeric scan",
                                                latest.get(0));
                        }
                }
                Long maxNumeric = indentRepository.findMaxNumericIndentNumber();
                if (maxNumeric != null && maxNumeric > 0) {
                        return String.valueOf(maxNumeric + 1);
                }
                return "1";
        }

        /** Returns the Indian financial year string, e.g. "2026-27" for Apr 2026 – Mar 2027. */
        public static String getCurrentFinancialYear() {
                java.time.LocalDate today = java.time.LocalDate.now();
                int year = today.getMonthValue() >= 4 ? today.getYear() : today.getYear() - 1;
                return year + "-" + String.valueOf(year + 1).substring(2);
        }

        /** Read-only preview of what the next indent number will be (does not consume the number). */
        @Transactional(readOnly = true)
        public String previewNextIndentNumber() {
                return generateLegacyNumericIndentNumber();
        }
}
