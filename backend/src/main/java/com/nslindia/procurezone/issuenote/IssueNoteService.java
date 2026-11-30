package com.nslindia.procurezone.issuenote;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nslindia.procurezone.audit.AuditService;
import com.nslindia.procurezone.common.exception.ResourceNotFoundException;
import com.nslindia.procurezone.common.validation.WholeQuantity;
import com.nslindia.procurezone.identity.Employee;
import com.nslindia.procurezone.identity.EmployeeRepository;
import com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository;
import com.nslindia.procurezone.issuenote.dto.*;
import com.nslindia.procurezone.masterdata.PlantRepository;
import com.nslindia.procurezone.masterdata.repository.CompanyRepository;
import com.nslindia.procurezone.masterdata.repository.DepartmentRepository;
import com.nslindia.procurezone.masterdata.repository.MaterialRepository;
import com.nslindia.procurezone.masterdata.repository.SectionRepository;
import com.nslindia.procurezone.notification.service.WorkflowMailRules;
import com.nslindia.procurezone.notification.service.EmailService;
import com.nslindia.procurezone.repository.CompanyEmployeeRepository;
import com.nslindia.procurezone.repository.EmployeeReportingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Service for Issue Note operations
 * Handles material outflow from stores to departments/projects
 * 
 * @author NSL India
 * @version 1.0
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IssueNoteService {

    private final IssueNoteRepository issueNoteRepository;
    private final AuditService auditService;
    private final EmailService emailService;
    // Shared workflow email routing (reuse of the RM/Procurement resolution used by the queues).
    private final com.nslindia.procurezone.notification.service.WorkflowRecipientResolver workflowRecipientResolver;
    private final EmployeeRepository employeeRepository;
    private final EmployeeReportingRepository employeeReportingRepository;
    private final CompanyEmployeeRepository companyEmployeeRepository;
    private final CompanyPlantMaterialMapRepository companyPlantMaterialMapRepository;
    private final CompanyRepository companyRepository;
    private final DepartmentRepository departmentRepository;
    private final SectionRepository sectionRepository;
    private final PlantRepository plantRepository;
    private final MaterialRepository materialRepository;
    // THE central approval check: stage derivation + who may act (see IssueNoteApprovalGuard).
    private final IssueNoteApprovalGuard approvalGuard;
    private final IssueNoteDetailQtyAuditRepository qtyAuditRepository;

    /** Sanity ceiling for any line-item quantity (business rule: no monotonic/stock limit). */
    private static final BigDecimal MAX_QUANTITY = BigDecimal.valueOf(99999);

    private static final String ENTITY_TYPE = "Issue Note";
    private static final String ERROR_NOT_FOUND = "Issue Note not found with ID: ";

    /**
     * Derives user-visible display status from the two-column issue note workflow:
     * approvedStatus = RM approval (1=pending, 2=rejected, 3=approved)
     * storesByStatus = Stores action  (1=pending, 2=rejected, 11=issued)
     * Covers every combination in production data: (3,11) (3,2) (2,1) (3,1) (1,1).
     * "In Progress" is a true fallback and should be extremely rare.
     * Package-private for DeriveIssueNoteDisplayStatusTest.
     */
    static String deriveIssueNoteDisplayStatus(Integer approvedStatusId, Integer storesByStatusId) {
        if (approvedStatusId == null || approvedStatusId == 1) return "Pending RM Approval";
        if (approvedStatusId == 2) return "RM Rejected";
        if (approvedStatusId == 3) {
            if (storesByStatusId == null || storesByStatusId == 1) return "RM Approved"; // awaiting stores
            if (storesByStatusId == 2)  return "Stores Rejected";
            if (storesByStatusId == 11) return "Goods Issued";
        }
        return "In Progress";
    }

    /**
     * Create a new issue note
     */
    @Transactional
    public IssueNoteResponse createIssueNote(CreateIssueNoteRequest request, Integer userId) {
        log.info("Creating new issue note for company: {}, department: {}",
                request.companyId(), request.departmentId());

        // Generate issue note number
        String issueNoteNumber = generateIssueNoteNumber();

        // Package B routing: a Supervisor's or an HOD's OWN issue note needs no approval and goes
        // straight to Stores. A normal user's note goes (after submit) to their own RM only, never the HOD.
        // ADMIN confers nothing: an ADMIN-only caller never reaches here (controller role gate).
        boolean directToStores = IssueNoteApprovalGuard.raisesDirectToStores(callerRoles());

        // Capture optional geo metadata server-side from the creating employee's record. These are
        // informational only and must NEVER block creation — every lookup is null-safe and any
        // missing value simply stays null (the columns are all nullable).
        //   company    ← tbl_map_company_emp (primary/first mapped company), else null
        //   department  ← emp_department, else null
        //   plant       ← NOT set from the employee: emp_location is a LOCATION id and plant is a
        //                 distinct master (tbl_plant_master vs tbl_location_master), so we must not
        //                 write a location id into the plant column. No employee→plant-id exists, so
        //                 plant stays null unless a client explicitly supplies one.
        //   section     ← no employee source; null unless supplied.
        //   location    ← emp_location has no target column on the issue note, so it is not stored.
        // Each still honours an explicit request value as a fallback so older clients keep working.
        Employee creator = employeeRepository.findById(userId).orElse(null);
        Integer resolvedCompanyId = request.companyId();
        try {
            List<Integer> creatorCompanyIds = companyEmployeeRepository.findCompanyIdsByEmpNumber(userId);
            if (creatorCompanyIds != null && !creatorCompanyIds.isEmpty()) {
                resolvedCompanyId = creatorCompanyIds.get(0);
            }
        } catch (Exception e) {
            log.warn("Company lookup failed for employee {}; leaving company null", userId, e);
        }
        Integer resolvedDepartmentId = (creator != null && creator.getDepartmentId() != null)
                ? creator.getDepartmentId() : request.departmentId();
        Integer resolvedPlantId = request.plantId();     // never from emp_location (distinct master)
        Integer resolvedSectionId = request.sectionId(); // no employee source; nullable

        // Build issue note entity
        IssueNote issueNote = IssueNote.builder()
                .issueNoteNumber(issueNoteNumber)
                // issue_note_year is NOT NULL in the DB and must never depend on the
                // frontend payload — computed server-side (India FY, e.g. "2026-27"),
                // same helper the indent flow uses.
                .issueNoteYear(com.nslindia.procurezone.indent.IndentService.getCurrentFinancialYear())
                .issueDate(LocalDateTime.now())
                .companyId(resolvedCompanyId)
                .departmentId(resolvedDepartmentId)
                .sectionId(resolvedSectionId)
                .plantId(resolvedPlantId)
                .issuedTo(request.issuedTo())
                .purpose(request.purpose())
                .comments(request.comments())
                .createdBy(userId)
                .status(directToStores ? 3 : 1) // Supervisor / HOD skip approval, go directly to stores
                // Two-column workflow model (legacy convention, same as production data):
                // approvedStatus 1=pending RM, 3=RM approved; storesByStatus 1=pending stores.
                // Supervisor / HOD bypass lands directly in the stores queue as (3,1).
                .approvedStatus(directToStores ? 3 : 1)
                .storesByStatus(1)
                .supervisorBypass(directToStores)
                .lastModifiedDate(LocalDateTime.now())
                .lastModifiedBy(userId)
                .build();

        // Owner rule 2026-11-29: every line quantity is a whole number of at least 1. Checked before any
        // save, so a bad line fails fast with a 400 and creates nothing.
        int lineNo = 0;
        for (var lineItem : request.lineItems()) {
            lineNo++;
            WholeQuantity.require(lineItem.quantity(), "Quantity", "line " + lineNo);
        }

        // 0-stock guard (2026-08-13): a material with ZERO balance in stores cannot be raised on a
        // NEW issue note. This is a NARROW check (available == 0 → blocked) and is DISTINCT from the
        // 2026-07-27 removal of the over-request cap: a material with stock > 0 may STILL be requested
        // above its balance (that over-request is only enforced later at the Stores/issueGoods stage).
        // Authoritative source is the SAME aggregate that stage uses — tbl_map_company_plant_material
        // via sumQuantityByMaterial — so the creation gate and the issue-time gate agree. Validated
        // before the first save so an invalid line fails fast with a 400 (also rolls back @Transactional).
        for (var lineItem : request.lineItems()) {
            BigDecimal available = companyPlantMaterialMapRepository
                    .sumQuantityByMaterial(lineItem.materialId())
                    .orElse(BigDecimal.ZERO);
            if (available.signum() <= 0) {
                throw new IllegalArgumentException(String.format(
                        "Cannot create issue note: material %d has no available stock (balance in stores is 0).",
                        lineItem.materialId()));
            }
        }

        // Save issue note first to get ID
        issueNote = issueNoteRepository.save(issueNote);

        // Create line items. (Business rule 2026-07-27: the creation-stage "exceeds available stock"
        // cap was removed — an issue note may be raised for any quantity in [0, 99999]. Stock is still
        // validated later at the Stores/issueGoods stage before goods are actually released.)
        for (var lineItem : request.lineItems()) {
            IssueNoteDetails detail = IssueNoteDetails.builder()
                    .issueNote(issueNote)
                    .materialId(lineItem.materialId())
                    .companyId(lineItem.companyId())
                    .quantity(lineItem.quantity())
                    .quantityStores(lineItem.quantityStores())
                    .rate(lineItem.rate())
                    .amount(lineItem.rate() != null ? lineItem.rate().multiply(lineItem.quantity()) : null)
                    .purpose(lineItem.purpose())
                    .status(1)
                    .lastModifiedDate(LocalDateTime.now())
                    .lastModifiedBy(userId)
                    .build();

            issueNote.addDetail(detail);
        }

        issueNote = issueNoteRepository.save(issueNote);

        // Email notification
        final IssueNote savedNote = issueNote;
        java.util.Map<String, Object> createdVars = new HashMap<>();
        createdVars.put("createdBy", personName(userId));
        createdVars.put("issuedTo", savedNote.getIssuedTo() != null ? savedNote.getIssuedTo() : "N/A");
        createdVars.put("department", departmentNameOf(savedNote));
        sendIssueNoteNotification("ISSUE_NOTE_CREATED", savedNote, createdVars);

        // Audit log
        auditService.logEntityChange(
                "ISSUE_NOTE_CREATED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "Created"));

        log.info("Created issue note: {}", issueNoteNumber);
        return mapToResponse(issueNote);
    }

    /**
     * Submit issue note for approval
     */
    @Transactional
    public IssueNoteResponse submitForApproval(Integer id, Integer userId) {
        log.info("Submitting issue note {} for approval", id);

        IssueNote issueNote = findById(id);

        // Creator-only: nobody submits someone else's note.
        if (userId == null || !userId.equals(issueNote.getCreatedBy())) {
            throw forbidden("Only the employee who raised this issue note can submit it.");
        }

        if (!issueNote.canBeSubmitted()) {
            throw new IllegalStateException("Issue Note cannot be submitted in current state: " +
                    issueNote.getStatusDescription());
        }

        // Fail loudly NOW if the raiser has no / two / a self-referencing reporting manager, instead of
        // leaving the note stuck at the RM stage with nobody able to approve it.
        approvalGuard.assertRmResolvable(issueNote);

        issueNote.setStatus(2); // Pending Approval
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Audit log
        auditService.logEntityChange(
                "ISSUE_NOTE_SUBMITTED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "Submitted for approval"));

        log.info("Issue note {} submitted for approval", issueNote.getIssueNoteNumber());
        return mapToResponse(issueNote);
    }

    /**
     * RM (Reporting Manager) Approve issue note
     */
    @Transactional
    public IssueNoteResponse rmApprove(Integer id, ApproveIssueNoteRequest request, Integer userId) {
        log.info("RM approving issue note {}", id);

        IssueNote issueNote = findById(id);

        // Central guard: the note must be AT the RM stage and the caller must be the raiser's own
        // Reporting Manager (holding SUPERVISOR). Never the raiser, never ADMIN, never an HOD by role.
        approvalGuard.assertCanActOn(issueNote, userId, callerRoles(), IssueNoteApprovalGuard.Stage.RM);

        // Pass 3 — optional per-line RM quantity adjustments. The requester's original quantity
        // (issue_note_details_quantity) is NEVER overwritten; the RM value goes to the new
        // rmQuantity column. Audit rows are collected and saved only for lines that actually change.
        LocalDateTime editedAt = LocalDateTime.now();
        java.util.List<IssueNoteDetailQtyAudit> audits = new java.util.ArrayList<>();
        if (request.items() != null && !request.items().isEmpty()) {
            for (ApproveIssueNoteRequest.LineItemQtyAdjustment item : request.items()) {
                IssueNoteDetails detail = issueNote.getDetails().stream()
                        .filter(d -> d.getId().equals(item.detailId()))
                        .findFirst()
                        .orElseThrow(() -> new ResourceNotFoundException(
                                "Issue note detail not found with ID: " + item.detailId()));

                // Sanity bound only (business decision: monotonic-decrease limit removed):
                // 0 < rmQuantity <= 99999. RM may increase or decrease freely, but not to zero.
                // Whole number >= 1 (owner rule 2026-11-29) is checked first.
                WholeQuantity.require(item.rmQuantity(), "RM quantity", "line item " + item.detailId());
                if (item.rmQuantity().signum() <= 0
                        || item.rmQuantity().compareTo(MAX_QUANTITY) > 0) {
                    throw new IllegalArgumentException(String.format(
                            "RM quantity (%.2f) must be greater than 0 and at most 99999 for line item %d",
                            item.rmQuantity(), item.detailId()));
                }

                // Audit only a real change (old = the requester's original quantity).
                if (item.rmQuantity().compareTo(detail.getQuantity()) != 0) {
                    audits.add(new IssueNoteDetailQtyAudit(detail.getId(), "RM",
                            detail.getQuantity(), item.rmQuantity(), userId, editedAt));
                }
                detail.setRmQuantity(item.rmQuantity());
            }
        }

        issueNote.setStatus(3); // RM Approved
        issueNote.setRmApprovedBy(userId);
        issueNote.setRmApprovedByDate(LocalDateTime.now());
        issueNote.setRmApprovedStatus(1); // Approved (legacy rm_status audit column)
        issueNote.setApprovedStatus(3);   // two-column model: 3 = RM approved (drives displayStatus)
        issueNote.setRmApprovedRemarks(request.remarks());
        issueNote.setComments((issueNote.getComments() != null ? issueNote.getComments() : "") +
                "\nRM approval remarks: " + request.remarks());
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Persist the per-line quantity-edit audit trail (authoritative history).
        if (!audits.isEmpty()) {
            qtyAuditRepository.saveAll(audits);
        }

        // Audit log
        Map<String, Object> extraDetails = new HashMap<>();
        extraDetails.put("rmApprover", userId);
        extraDetails.put("rmRemarks", request.remarks());
        auditService.logEntityChange(
                "ISSUE_NOTE_RM_APPROVED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "RM approved", extraDetails));

        log.info("Issue note {} RM approved", issueNote.getIssueNoteNumber());
        java.util.Map<String, Object> rmApprovedVars = new HashMap<>();
        rmApprovedVars.put("approverName", personName(userId));
        rmApprovedVars.put("approvalDate", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        rmApprovedVars.put("department", departmentNameOf(issueNote));
        sendIssueNoteNotification("ISSUE_NOTE_RM_APPROVED", issueNote, rmApprovedVars);
        return mapToResponse(issueNote);
    }

    /**
     * RM (Reporting Manager) Reject issue note
     */
    @Transactional
    public IssueNoteResponse rmReject(Integer id, RejectIssueNoteRequest request, Integer userId) {
        log.info("RM rejecting issue note {}", id);

        IssueNote issueNote = findById(id);

        // Central guard: RM stage only, by the raiser's own Reporting Manager only.
        approvalGuard.assertCanActOn(issueNote, userId, callerRoles(), IssueNoteApprovalGuard.Stage.RM);

        issueNote.setStatus(5); // Rejected by RM
        issueNote.setRmApprovedBy(userId);
        issueNote.setRmApprovedByDate(LocalDateTime.now());
        issueNote.setRmApprovedStatus(6); // Rejected (legacy rm_status audit column)
        issueNote.setApprovedStatus(2);   // two-column model: 2 = RM rejected (drives displayStatus)
        issueNote.setRmApprovedRemarks(request.reason());
        issueNote.setComments((issueNote.getComments() != null ? issueNote.getComments() : "") +
                "\nRM rejection reason: " + request.reason());
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Audit log
        Map<String, Object> extraDetails = new HashMap<>();
        extraDetails.put("rmRejectedBy", userId);
        extraDetails.put("rmRejectionReason", request.reason());
        auditService.logEntityChange(
                "ISSUE_NOTE_RM_REJECTED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "RM rejected", extraDetails));

        log.info("Issue note {} RM rejected", issueNote.getIssueNoteNumber());
        java.util.Map<String, Object> rmRejectedVars = new HashMap<>();
        rmRejectedVars.put("rejectorName", personName(userId));
        rmRejectedVars.put("rejectionDate", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        rmRejectedVars.put("reason", request.reason() != null ? request.reason() : "No reason provided");
        rmRejectedVars.put("department", departmentNameOf(issueNote));
        sendIssueNoteNotification("ISSUE_NOTE_RM_REJECTED", issueNote, rmRejectedVars);
        return mapToResponse(issueNote);
    }

    /**
     * Issue goods from stores (critical - updates inventory)
     */
    @Transactional
    public IssueNoteResponse issueGoods(Integer id, IssueGoodsRequest request, Integer userId) {
        log.info("Issuing goods for issue note {}", id);

        IssueNote issueNote = findById(id);

        // Central guard: Stores stage only, by a Stores user (ISSUECONFIRM / PROCUREMENT), never the raiser.
        approvalGuard.assertCanActOn(issueNote, userId, callerRoles(), IssueNoteApprovalGuard.Stage.STORES);

        // Stock availability check — read the SAME source the creation/dropdown path uses:
        // tbl_map_company_plant_material.map_quantity_stores (CompanyPlantMaterialMap.quantity),
        // aggregated per material across company/plant (status 0/1). The old check read
        // tbl_inventory_balance, which is EMPTY in production, so it always saw 0 and wrongly failed
        // with "Insufficient stock". Matched on material id only — robust to a null issue-note
        // plant/company (both are now optional) and consistent with how creation reads stock.
        for (IssueNoteDetails detail : issueNote.getDetails()) {
            BigDecimal available = companyPlantMaterialMapRepository
                    .sumQuantityByMaterial(detail.getMaterialId())
                    .orElse(BigDecimal.ZERO);
            if (available.compareTo(detail.getQuantity()) < 0) {
                throw new IllegalStateException(
                        String.format("Insufficient stock for material %d. Required: %s, Available: %s",
                                detail.getMaterialId(), detail.getQuantity(), available));
            }
        }

        // NOTE (stock decrement): intentionally NOT decrementing here. The old path called
        // inventoryService.deductStock(), which reads/writes tbl_inventory_balance (empty) and would
        // now throw "No inventory found …" — a new blocker. Physical inventory is managed in SAP, and
        // whether the new system should decrement tbl_map_company_plant_material.map_quantity_stores
        // on issue is a pending business decision (see PROJECT_STABILIZATION_LOG 2026-07-09). For now
        // issuing validates against real stock and records the issue WITHOUT decrementing.

        issueNote.setStatus(8); // Issued
        issueNote.setStoresBy(userId);
        issueNote.setStoresByDate(LocalDateTime.now());
        issueNote.setStoresByStatus(11); // 11 = Issued, matches legacy storesby_status value
        issueNote.setComments(issueNote.getComments() + "\nIssue remarks: " + request.remarks());
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Audit log
        Map<String, Object> extraDetails = new HashMap<>();
        extraDetails.put("issuedBy", userId);
        extraDetails.put("issueRemarks", request.remarks());
        auditService.logEntityChange(
                "ISSUE_NOTE_ISSUED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "Goods issued", extraDetails));

        log.info("Issue note {} goods issued successfully", issueNote.getIssueNoteNumber());
        java.util.Map<String, Object> issuedVars = new HashMap<>();
        issuedVars.put("issuedByName", personName(userId));
        issuedVars.put("department", departmentNameOf(issueNote));
        issuedVars.put("issueDate", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        sendIssueNoteNotification("ISSUE_NOTE_ISSUED", issueNote, issuedVars);
        return mapToResponse(issueNote);
    }

    /**
     * Reject by stores (insufficient stock)
     */
    @Transactional
    public IssueNoteResponse rejectByStores(Integer id, RejectIssueNoteRequest request, Integer userId) {
        log.info("Rejecting issue note {} by stores", id);

        IssueNote issueNote = findById(id);

        // Central guard: Stores stage only, by a Stores user, never the raiser.
        approvalGuard.assertCanActOn(issueNote, userId, callerRoles(), IssueNoteApprovalGuard.Stage.STORES);

        issueNote.setStatus(9); // Rejected by Stores
        issueNote.setStoresBy(userId);
        issueNote.setStoresByDate(LocalDateTime.now());
        issueNote.setStoresByStatus(2); // 2 = Rejected, matches legacy storesby_status value
        issueNote.setComments(issueNote.getComments() + "\nStores rejection reason: " + request.reason());
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Audit log
        Map<String, Object> extraDetails = new HashMap<>();
        extraDetails.put("rejectedBy", userId);
        extraDetails.put("rejectionReason", request.reason());
        auditService.logEntityChange(
                "ISSUE_NOTE_REJECTED_STORES",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "Rejected by stores", extraDetails));

        log.info("Issue note {} rejected by stores", issueNote.getIssueNoteNumber());
        java.util.Map<String, Object> storesRejectedVars = new HashMap<>();
        storesRejectedVars.put("rejectorName", personName(userId));
        storesRejectedVars.put("rejectionDate", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        storesRejectedVars.put("reason", request.reason() != null ? request.reason() : "No reason provided");
        storesRejectedVars.put("department", departmentNameOf(issueNote));
        sendIssueNoteNotification("ISSUE_NOTE_STORES_REJECTED", issueNote, storesRejectedVars);
        return mapToResponse(issueNote);
    }

    /**
     * Cancel issue note (only if status = 1 or 2)
     */
    @Transactional
    public IssueNoteResponse cancelIssueNote(Integer id, Integer userId) {
        log.info("Cancelling issue note {}", id);

        IssueNote issueNote = findById(id);

        // Creator-only: nobody cancels someone else's note (ADMIN included).
        if (userId == null || !userId.equals(issueNote.getCreatedBy())) {
            throw forbidden("Only the employee who raised this issue note can cancel it.");
        }

        if (!issueNote.canBeCancelled()) {
            throw new IllegalStateException("Issue Note cannot be cancelled in current state: " +
                    issueNote.getStatusDescription());
        }

        // Soft-delete: status=0 means cancelled/inactive, matches legacy issue_note_status=0
        issueNote.setStatus(0);
        issueNote.setComments(issueNote.getComments() + "\nCancelled by user");
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Audit log
        auditService.logEntityChange(
                "ISSUE_NOTE_CANCELLED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "Cancelled"));

        log.info("Issue note {} cancelled", issueNote.getIssueNoteNumber());
        return mapToResponse(issueNote);
    }

    /**
     * Get all issue notes with pagination and combined filters.
     * approvedStatus + storesByStatus drive the two-column workflow filter.
     * Visibility is role-scoped:
     *   USER             → own issue notes only
     *   SUPERVISOR       → own + direct subordinates'
     *   DEPTHEAD → their department (PLANTMANAGER is ghosted: no list scope of its own)
     *   PROCUREMENT / ISSUECONFIRM / ADMIN / SUPERADMIN → global
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getAll(int page, int size,
            String search, Integer approvedStatus, Integer storesByStatus, Integer departmentId) {
        return getAll(page, size, search, approvedStatus, storesByStatus, departmentId, null, null, null);
    }

    /**
     * Same as above plus the report filters: {@code status} (issue_note_status) and an issue-date range
     * ({@code fromDate} inclusive from 00:00, {@code toDate} inclusive to 23:59:59). Null skips a filter.
     * Role visibility is exactly the same as the list page.
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getAll(int page, int size,
            String search, Integer approvedStatus, Integer storesByStatus, Integer departmentId,
            Integer status, java.time.LocalDate fromDate, java.time.LocalDate toDate) {
        LocalDateTime fromDt = fromDate != null ? fromDate.atStartOfDay() : null;
        LocalDateTime toDt = toDate != null ? toDate.atTime(23, 59, 59) : null;
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "issueDate"));
        String normalizedSearch = (search != null && !search.isBlank()) ? search.trim() : null;

        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal cu) {
            java.util.Set<String> roles = cu.roles();
            boolean isGlobal = roles.stream().anyMatch(r ->
                    "SUPERADMIN".equals(r) || "ADMIN".equals(r) ||
                    "PROCUREMENT".equals(r) || "ISSUECONFIRM".equals(r));
            boolean isDeptScoped = !isGlobal && roles.stream().anyMatch(r ->
                    "DEPTHEAD".equals(r));
            boolean isSupervisor = !isGlobal && !isDeptScoped && roles.contains("SUPERVISOR");
            boolean isUserOnly   = !isGlobal && !isDeptScoped && !isSupervisor;

            if (isDeptScoped && cu.deptId() != null) {
                return issueNoteRepository
                        .filterIssueNotes(normalizedSearch, approvedStatus, storesByStatus, cu.deptId(),
                                status, fromDt, toDt, pageable)
                        .map(this::mapToSummaryResponse);
            } else if (isSupervisor && cu.employeeNumber() != null) {
                java.util.List<Integer> empNumbers = new java.util.ArrayList<>();
                empNumbers.add(cu.employeeNumber());
                empNumbers.addAll(employeeReportingRepository.findSubordinateNumbers(cu.employeeNumber()));
                return issueNoteRepository
                        .filterIssueNotesForCreators(empNumbers, normalizedSearch, approvedStatus, storesByStatus,
                                departmentId, status, fromDt, toDt, pageable)
                        .map(this::mapToSummaryResponse);
            } else if (isUserOnly && cu.employeeNumber() != null) {
                java.util.List<Integer> empNumbers = java.util.List.of(cu.employeeNumber());
                return issueNoteRepository
                        .filterIssueNotesForCreators(empNumbers, normalizedSearch, approvedStatus, storesByStatus,
                                departmentId, status, fromDt, toDt, pageable)
                        .map(this::mapToSummaryResponse);
            }
            // isGlobal or edge case: fall through to unscoped query.
        }

        return issueNoteRepository
                .filterIssueNotes(normalizedSearch, approvedStatus, storesByStatus, departmentId,
                        status, fromDt, toDt, pageable)
                .map(this::mapToSummaryResponse);
    }

    /**
     * Get issue note by ID
     */
    @Transactional(readOnly = true)
    public IssueNoteResponse getById(Integer id) {
        IssueNote issueNote = findById(id);
        return mapToResponse(issueNote);
    }

    /**
     * Issue note for a specific caller: the same response plus {@code canApprove} (RM approve/reject)
     * and {@code canIssue} (Stores issue/reject), computed by the central guard so the UI shows action
     * buttons exactly when the server would accept the action (instead of guessing from roles, which
     * is true for every ADMIN).
     */
    @Transactional(readOnly = true)
    public IssueNoteResponse getById(Integer id, com.nslindia.procurezone.security.UserPrincipal caller) {
        IssueNote issueNote = findById(id);
        IssueNoteResponse response = mapToResponse(issueNote);
        if (caller == null || caller.employeeNumber() == null) {
            return response;
        }
        boolean canApprove = approvalGuard.canActOn(issueNote, caller.employeeNumber(), caller.roles(),
                IssueNoteApprovalGuard.Stage.RM);
        boolean canIssue = approvalGuard.canActOn(issueNote, caller.employeeNumber(), caller.roles(),
                IssueNoteApprovalGuard.Stage.STORES);
        return response.withActions(canApprove, canIssue);
    }

    /**
     * Get issue note by number
     */
    @Transactional(readOnly = true)
    public IssueNoteResponse getByIssueNoteNumber(String issueNoteNumber) {
        IssueNote issueNote = issueNoteRepository.findByIssueNoteNumber(issueNoteNumber)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Issue Note not found with number: " + issueNoteNumber));
        return mapToResponse(issueNote);
    }

    /**
     * Get pending RM approval queue (for supervisors/reporting managers)
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getPendingRmApproval(int page, int size, Integer actorEmpNumber) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "issueDate"));
        // Package B: ONLY the caller's own direct reports' notes, and only for a SUPERVISOR. ADMIN /
        // SUPERADMIN / HOD-by-role add nothing: an ADMIN-only caller gets an empty queue (no more
        // company-wide list). Same predicate as the guard's RM stage (status 2 + approvedStatus 1).
        if (actorEmpNumber == null || !callerRoles().contains(IssueNoteApprovalGuard.ROLE_SUPERVISOR)) {
            return Page.empty(pageable);
        }
        List<Integer> directReports = employeeReportingRepository.findSubordinateNumbers(actorEmpNumber).stream()
                .filter(n -> n != null && !n.equals(actorEmpNumber)).distinct().collect(Collectors.toList());
        if (directReports.isEmpty()) {
            return Page.empty(pageable);
        }
        return issueNoteRepository.findPendingRmApprovalForCreators(directReports, pageable)
                .map(this::mapToSummaryResponse);
    }

    /**
     * Get pending manager approval queue
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getPendingApproval(int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "issueDate"));
        return issueNoteRepository.findPendingApproval(pageable)
                .map(this::mapToSummaryResponse);
    }

    /**
     * Get pending issue queue (for store keepers)
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getPendingIssue(int page, int size, Integer actorEmpNumber) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "issueDate"));
        // Package B: the Stores queue is for Stores users only (ISSUECONFIRM / PROCUREMENT) and never
        // lists a note the caller raised themselves. Same predicate as the guard's STORES stage.
        java.util.Set<String> roles = callerRoles();
        if (actorEmpNumber == null
                || !(roles.contains(IssueNoteApprovalGuard.ROLE_ISSUECONFIRM)
                        || roles.contains(IssueNoteApprovalGuard.ROLE_PROCUREMENT))) {
            return Page.empty(pageable);
        }
        return issueNoteRepository.findPendingIssue(actorEmpNumber, pageable)
                .map(this::mapToSummaryResponse);
    }

    /**
     * Get issue notes by department
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getByDepartment(Integer departmentId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "issueDate"));
        return issueNoteRepository.findByDepartmentId(departmentId, pageable)
                .map(this::mapToSummaryResponse);
    }

    /**
     * Get my issue notes (created by me)
     */
    @Transactional(readOnly = true)
    public Page<IssueNoteSummaryResponse> getByCreator(Integer empId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "issueDate"));
        return issueNoteRepository.findByCreatedBy(empId, pageable)
                .map(this::mapToSummaryResponse);
    }

    /**
     * Export issue notes (up to 50,000 rows) for file download, with the same filters as the list.
     * Routes through the role-scoped getAll() so the export contains EXACTLY what the caller would
     * see in the filtered list — same visibility scope, same filters. This closes a prior leak
     * where export hit unscoped repository queries and returned all issue notes regardless of role.
     */
    @Transactional(readOnly = true)
    public List<IssueNoteSummaryResponse> exportAll(
            String search, Integer approvedStatus, Integer storesByStatus, Integer departmentId) {
        return exportAll(search, approvedStatus, storesByStatus, departmentId, null, null, null);
    }

    /** Export with the report filters (status + issue-date range); same scope and filters as {@code getAll}. */
    @Transactional(readOnly = true)
    public List<IssueNoteSummaryResponse> exportAll(
            String search, Integer approvedStatus, Integer storesByStatus, Integer departmentId,
            Integer status, java.time.LocalDate fromDate, java.time.LocalDate toDate) {
        return getAll(0, EXPORT_MAX_ROWS, search, approvedStatus, storesByStatus, departmentId,
                status, fromDate, toDate).getContent();
    }

    /** Upper limit of rows in one export (also stated to users of the report). */
    public static final int EXPORT_MAX_ROWS = 50_000;

    /**
     * Get dashboard statistics
     */
    @Transactional(readOnly = true)
    public IssueNoteStatisticsResponse getStatistics() {
        Long totalCount = issueNoteRepository.count();
        Long createdCount = issueNoteRepository.countByStatus(1);
        Long pendingRmApprovalCount = issueNoteRepository.countByStatus(2);
        Long pendingApprovalCount = issueNoteRepository.countByStatus(3);
        Long approvedCount = issueNoteRepository.countByStatus(4);
        Long issuedCount = issueNoteRepository.countByStatus(8);
        Long rejectedCount = issueNoteRepository.countByStatus(5) + // Rejected by RM
                issueNoteRepository.countByStatus(6) + // Rejected by Manager
                issueNoteRepository.countByStatus(9); // Rejected by Stores

        BigDecimal totalIssuedValue = issueNoteRepository.getTotalIssuedValue();

        // Approximate current month value (could be more precise with a dedicated
        // query)
        BigDecimal currentMonthValue = BigDecimal.ZERO;

        return new IssueNoteStatisticsResponse(
                totalCount,
                createdCount,
                pendingRmApprovalCount,
                pendingApprovalCount,
                approvedCount,
                issuedCount,
                rejectedCount,
                totalIssuedValue != null ? totalIssuedValue : BigDecimal.ZERO,
                currentMonthValue);
    }

    // Helper methods

    private IssueNote findById(Integer id) {
        return issueNoteRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException(ERROR_NOT_FOUND + id));
    }

    /**
     * Normalized roles of the signed-in caller, from the security context (same source as every other
     * role check). Empty when there is no principal, which makes the guard deny: fail closed.
     */
    private static java.util.Set<String> callerRoles() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof com.nslindia.procurezone.security.UserPrincipal p
                && p.roles() != null) {
            return p.roles();
        }
        return java.util.Set.of();
    }

    private static org.springframework.web.server.ResponseStatusException forbidden(String message) {
        return new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, message);
    }

    /**
     * Generate the next issue note number by continuing the legacy 13-digit numeric sequence
     * (e.g. 1100202000988 → 1100202000989). Mirrors IndentService.generateLegacyNumericIndentNumber():
     *   1. take the most recent issue_note_no (ORDER BY issue_note_id DESC), parse as Long, +1;
     *   2. if that value is non-numeric (e.g. a stray "IN/2026/00001" from an earlier deployment),
     *      fall back to MAX of all purely numeric issue_note_no values, +1;
     *   3. if no numeric records exist at all, start from 1.
     */
    private String generateIssueNoteNumber() {
        java.util.List<String> latest =
                issueNoteRepository.findLatestIssueNoteNumbers(PageRequest.of(0, 1));
        if (!latest.isEmpty() && latest.get(0) != null) {
            try {
                return String.valueOf(Long.parseLong(latest.get(0).trim()) + 1);
            } catch (NumberFormatException e) {
                log.warn("Latest issue_note_no '{}' is non-numeric; falling back to MAX numeric scan",
                        latest.get(0));
            }
        }
        Long maxNumeric = issueNoteRepository.findMaxNumericIssueNoteNumber();
        if (maxNumeric != null && maxNumeric > 0) {
            return String.valueOf(maxNumeric + 1);
        }
        return "1";
    }

    /** Read-only preview of what the next issue note number will be (does not consume the number). */
    @Transactional(readOnly = true)
    public String previewNextIssueNoteNumber() {
        return generateIssueNoteNumber();
    }

    /** Null-safe repository name lookup helpers (IssueNote stores raw FK integers,
     *  unlike Indent which has entity relationships — so names resolve via repositories). */
    private String resolveEmployeeName(Integer empNumber) {
        if (empNumber == null) return null;
        return employeeRepository.findById(empNumber).map(Employee::getEmpName).orElse(null);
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
     * Newer line items store the chosen companyId, so we show just that one company's name. Legacy
     * rows (companyId == null, or a company id that no longer resolves) fall back to the multi-company
     * resolver so they don't display blank. companyRepository.findById is L1-cached within the
     * transaction, so repeated look-ups of the same company cost nothing extra.
     */
    private String resolveLineCompany(Integer lineCompanyId, Integer materialId, Map<Integer, String> cache) {
        if (lineCompanyId != null) {
            String name = companyRepository.findById(lineCompanyId).map(c -> c.getName()).orElse(null);
            if (name != null) {
                return name;
            }
        }
        return resolveCompaniesForMaterial(materialId, cache);
    }

    /**
     * Builds each line item's RM quantity-edit history (oldest first) from the issue-note audit
     * table, in a single query. Empty for lines that were never adjusted.
     */
    private Map<Integer, List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> buildIssueNoteQtyHistory(
            List<IssueNoteDetails> details) {
        Map<Integer, List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> byDetail = new HashMap<>();
        List<Integer> detailIds = details.stream()
                .map(IssueNoteDetails::getId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toList());
        if (detailIds.isEmpty()) return byDetail;

        for (IssueNoteDetailQtyAudit a : qtyAuditRepository.findByDetailIdInOrderByEditedAtAsc(detailIds)) {
            byDetail.computeIfAbsent(a.getDetailId(), k -> new java.util.ArrayList<>())
                    .add(new com.nslindia.procurezone.common.dto.QuantityEditDTO(
                            a.getStage(), a.getOldQuantity(), a.getNewQuantity(),
                            resolveEmployeeName(a.getEditedBy()), a.getEditedAt()));
        }
        return byDetail;
    }

    private IssueNoteResponse mapToResponse(IssueNote issueNote) {
        // Cache company-name lookups per distinct materialId so we do at most one query
        // per material across all line items of this issue note.
        Map<Integer, String> companiesByMaterial = new HashMap<>();
        // Per-line quantity-edit history, resolved from the audit table in one query.
        Map<Integer, List<com.nslindia.procurezone.common.dto.QuantityEditDTO>> historyByDetail =
                buildIssueNoteQtyHistory(issueNote.getDetails());
        List<IssueNoteResponse.IssueNoteDetailResponse> detailResponses = issueNote.getDetails().stream()
                .map(d -> {
                    var material = d.getMaterialId() != null
                            ? materialRepository.findById(d.getMaterialId()).orElse(null) : null;
                    // Effective = RM-adjusted if set, else the requester's original.
                    BigDecimal effective = d.getRmQuantity() != null ? d.getRmQuantity() : d.getQuantity();
                    return new IssueNoteResponse.IssueNoteDetailResponse(
                            d.getId(),
                            d.getMaterialId(),
                            material != null ? material.getCode() : null,
                            material != null ? material.getName() : null,
                            material != null ? material.getDescription() : null,
                            d.getQuantity(),
                            d.getRmQuantity(),
                            effective,
                            d.getRate(),
                            d.getAmount(),
                            d.getPurpose(),
                            d.getStatus(),
                            d.getCompanyId(),
                            resolveLineCompany(d.getCompanyId(), d.getMaterialId(), companiesByMaterial),
                            historyByDetail.getOrDefault(d.getId(), List.of()),
                            d.getMaterialId() == null ? null
                                    : companyPlantMaterialMapRepository.sumQuantityByMaterial(d.getMaterialId())
                                            .orElse(BigDecimal.ZERO));
                })
                .collect(Collectors.toList());

        BigDecimal totalAmount = issueNote.getDetails().stream()
                .map(d -> d.getAmount() != null ? d.getAmount() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        String companyName = issueNote.getCompanyId() != null
                ? companyRepository.findById(issueNote.getCompanyId()).map(c -> c.getName()).orElse(null) : null;
        String departmentName = issueNote.getDepartmentId() != null
                ? departmentRepository.findById(issueNote.getDepartmentId()).map(dpt -> dpt.getName()).orElse(null) : null;
        String sectionName = issueNote.getSectionId() != null
                ? sectionRepository.findById(issueNote.getSectionId()).map(s -> s.getName()).orElse(null) : null;
        String plantName = issueNote.getPlantId() != null
                ? plantRepository.findById(issueNote.getPlantId()).map(p -> p.getName()).orElse(null) : null;

        // RM approver: new-app notes write issue_note_rm_approvedby via rmApprove(); legacy notes
        // (flow was always User→RM→Stores, no manager stage) recorded the RM in issue_note_approvedby.
        // Coalesce so the RM Review stage shows the approver's name for both data eras.
        Integer rmApproverId = issueNote.getRmApprovedBy() != null
                ? issueNote.getRmApprovedBy() : issueNote.getApprovedBy();
        LocalDateTime rmApproverDate = issueNote.getRmApprovedByDate() != null
                ? issueNote.getRmApprovedByDate() : issueNote.getApprovedByDate();

        return new IssueNoteResponse(
                issueNote.getId(),
                issueNote.getIssueNoteNumber(),
                issueNote.getIssueDate(),
                issueNote.getCompanyId(),
                companyName,
                issueNote.getDepartmentId(),
                departmentName,
                issueNote.getSectionId(),
                sectionName,
                issueNote.getPlantId(),
                plantName,
                issueNote.getIssuedTo(),
                issueNote.getPurpose(),
                issueNote.getComments(),
                issueNote.getCreatedBy(),
                issueNote.getCreatedBy(),
                resolveEmployeeName(issueNote.getCreatedBy()),
                issueNote.getApprovedBy(),
                issueNote.getApprovedByDate(),
                issueNote.getStoresBy(),
                issueNote.getStoresByDate(),
                resolveEmployeeName(issueNote.getStoresBy()),
                rmApproverId,
                resolveEmployeeName(rmApproverId),
                rmApproverDate,
                issueNote.getStatus(),
                deriveIssueNoteDisplayStatus(issueNote.getApprovedStatus(), issueNote.getStoresByStatus()),
                deriveIssueNoteDisplayStatus(issueNote.getApprovedStatus(), issueNote.getStoresByStatus()),
                issueNote.getApprovedStatus(),
                issueNote.getStoresByStatus(),
                issueNote.getLastModifiedDate(),
                issueNote.getLastModifiedBy(),
                detailResponses,
                totalAmount,
                IssueNoteApprovalGuard.stageOf(issueNote).name(),
                false,   // caller-specific: set by getById(id, caller) only
                false);
    }

    private IssueNoteSummaryResponse mapToSummaryResponse(IssueNote issueNote) {
        var details = issueNote.getDetails();
        BigDecimal totalAmount = details.stream()
                .map(d -> d.getAmount() != null ? d.getAmount() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        // Compact per-line item summary for the list-page Items hover-preview. Batch-load this
        // note's material names once (one query) to avoid a per-line N+1; companies are
        // resolved via the shared Map-repo resolver, cached per distinct material.
        List<Integer> materialIds = details.stream()
                .map(d -> d.getMaterialId()).filter(id -> id != null).distinct().collect(Collectors.toList());
        Map<Integer, String> materialNameById = new HashMap<>();
        Map<Integer, String> materialDescById = new HashMap<>();
        if (!materialIds.isEmpty()) {
            materialRepository.findAllById(materialIds).forEach(m -> {
                materialNameById.put(m.getId(), m.getName());
                materialDescById.put(m.getId(), m.getDescription());
            });
        }
        Map<Integer, String> companiesByMaterial = new HashMap<>();
        List<IssueNoteSummaryResponse.ItemSummary> items = details.stream()
                .map(d -> new IssueNoteSummaryResponse.ItemSummary(
                        materialNameById.get(d.getMaterialId()),
                        materialDescById.get(d.getMaterialId()),
                        resolveLineCompany(d.getCompanyId(), d.getMaterialId(), companiesByMaterial),
                        d.getQuantity()))
                .collect(Collectors.toList());

        return new IssueNoteSummaryResponse(
                issueNote.getId(),
                issueNote.getIssueNoteNumber(),
                issueNote.getIssueDate(),
                issueNote.getDepartmentId(),
                issueNote.getIssuedTo(),
                issueNote.getCreatedBy(),
                resolveEmployeeName(issueNote.getCreatedBy()),
                issueNote.getStatus(),
                deriveIssueNoteDisplayStatus(issueNote.getApprovedStatus(), issueNote.getStoresByStatus()),
                issueNote.getApprovedStatus(),
                issueNote.getStoresByStatus(),
                totalAmount,
                details.size(),
                issueNote.getLastModifiedDate(),
                items);
    }

    private String buildAuditDetails(IssueNote issueNote, String action) {
        return buildAuditDetails(issueNote, action, null);
    }

    private String buildAuditDetails(IssueNote issueNote, String action, Map<String, Object> extraDetails) {
        Map<String, Object> details = new HashMap<>();
        details.put("issueNoteNumber", issueNote.getIssueNoteNumber());
        details.put("status", issueNote.getStatus());
        details.put("statusDescription", issueNote.getStatusDescription());
        details.put("companyId", issueNote.getCompanyId());
        details.put("departmentId", issueNote.getDepartmentId());
        details.put("plantId", issueNote.getPlantId());
        details.put("issuedTo", issueNote.getIssuedTo());
        details.put("action", action);
        details.put("lineItemCount", issueNote.getDetails().size());

        if (extraDetails != null) {
            details.putAll(extraDetails);
        }

        try {
            return new ObjectMapper().writeValueAsString(details);
        } catch (Exception e) {
            log.error("Failed to convert audit details to JSON", e);
            return details.toString();
        }
    }

    // =====================================================
    // B.2 FIX: ISSUE NOTE RETURN WORKFLOW
    // Allows returning issued materials back to stores
    // =====================================================

    /**
     * B.2 FIX: Return issued materials back to stores.
     * Records the return and updates status to RETURNED. It does NOT touch stock (SAP-only, Package B).
     */
    @Transactional
    public IssueNoteResponse returnIssuedMaterials(Integer id, ReturnIssueNoteRequest request, Integer userId) {
        log.info("Processing return for issue note {}", id);

        IssueNote issueNote = findById(id);

        // Central guard: only an ISSUED note can be returned, and only by a Stores user.
        approvalGuard.assertCanActOn(issueNote, userId, callerRoles(), IssueNoteApprovalGuard.Stage.ISSUED);

        // Package B: NO stock change here. Stock changes only through the SAP CSV import; the old
        // inventoryService.addStock(...) call created inventory rows from nothing (and needed a UOM per
        // line, which the issue note no longer carries). The return is recorded (status, comments, audit)
        // and Stores corrects the physical stock in SAP.

        // Update issue note status
        issueNote.setStatus(10); // Returned
        String existingComments = issueNote.getComments() != null ? issueNote.getComments() : "";
        issueNote.setComments(existingComments +
                "\n[RETURNED] " + LocalDateTime.now() +
                "\nReturn Reason: " + request.returnReason() +
                (request.remarks() != null ? "\nRemarks: " + request.remarks() : ""));
        issueNote.setLastModifiedDate(LocalDateTime.now());
        issueNote.setLastModifiedBy(userId);

        issueNote = issueNoteRepository.save(issueNote);

        // Audit log
        Map<String, Object> extraDetails = new HashMap<>();
        extraDetails.put("returnedBy", userId);
        extraDetails.put("returnReason", request.returnReason());
        extraDetails.put("returnRemarks", request.remarks());
        auditService.logEntityChange(
                "ISSUE_NOTE_RETURNED",
                ENTITY_TYPE,
                issueNote.getId(),
                userId,
                "User " + userId,
                buildAuditDetails(issueNote, "Materials returned to stores", extraDetails));

        log.info("Issue note {} materials returned successfully", issueNote.getIssueNoteNumber());
        // Mail-links feature: the raiser is told the materials were returned (there was no mail for this event).
        // Never blocks the return: sendIssueNoteNotification catches everything.
        java.util.Map<String, Object> returnedVars = new HashMap<>();
        returnedVars.put("returnedByName", personName(userId));
        returnedVars.put("returnReason", request.returnReason() != null ? request.returnReason() : "No reason provided");
        sendIssueNoteNotification(EVENT_RETURNED, issueNote, returnedVars);
        return mapToResponse(issueNote);
    }

    // Workflow email routing (mail-links feature). Two kinds of mail per event:
    //   NEXT ACTOR  (ISSUE_NOTE_ACTION_REQUIRED, or ISSUE_NOTE_AUTO_TO_STORES for a Supervisor's / HOD's own note):
    //       created -> creator's RM; created by Supervisor/HOD -> Stores; RM approved -> Stores. No CC to the raiser.
    //   RAISER      (ISSUE_NOTE_RAISER_UPDATE: "what happened, who holds it now"): created, RM approved, returned.
    //       RM-rejected / goods-issued / stores-rejected go to the raiser with their own existing templates.
    // The direct link is added by EmailService from the ISSUE_NOTE reference. A raiser without a valid
    // name@domain address gets no raiser mail (one INFO line); that never skips the next actor's mail.
    private static final String EVENT_RETURNED = "ISSUE_NOTE_RETURNED";   // routing key only: no template of this name

    private String personName(Integer empNumber) {
        if (empNumber == null) {
            return "N/A";
        }
        try {
            return employeeRepository.findById(empNumber)
                    .map(e -> e.getEmpName() != null && !e.getEmpName().isBlank() ? e.getEmpName() : "Employee " + empNumber)
                    .orElse("Employee " + empNumber);
        } catch (Exception e) {
            return "Employee " + empNumber;
        }
    }

    private String departmentNameOf(IssueNote issueNote) {
        try {
            String name = issueNote.getDepartmentId() != null
                    ? departmentRepository.findById(issueNote.getDepartmentId()).map(d -> d.getName()).orElse(null) : null;
            return name != null ? name : "N/A";
        } catch (Exception e) {
            return "N/A";
        }
    }

    private void sendIssueNoteNotification(String templateCode, IssueNote issueNote,
            java.util.Map<String, Object> extraVars) {
        try {
            Employee creator = employeeRepository.findById(issueNote.getCreatedBy()).orElse(null);
            if (creator == null) {
                log.warn("Cannot send {} - raiser {} not found for issue note {}", templateCode,
                        issueNote.getCreatedBy(), issueNote.getIssueNoteNumber());
                return;
            }
            java.util.Map<String, Object> vars = new HashMap<>(extraVars);
            vars.put("issueNoteNumber", issueNote.getIssueNoteNumber());
            vars.put("issueDate", issueNote.getIssueDate() != null
                    ? issueNote.getIssueDate().toLocalDate().toString() : "N/A");
            String deptName = departmentNameOf(issueNote);
            vars.put("department", deptName);
            String raisedBy = creator.getEmpName() != null && !creator.getEmpName().isBlank()
                    ? creator.getEmpName() : "Employee " + creator.getEmpNumber();
            String number = issueNote.getIssueNoteNumber();

            switch (templateCode) {
                case "ISSUE_NOTE_CREATED" -> {
                    if (Boolean.TRUE.equals(issueNote.getSupervisorBypass())) {
                        // Package B: a Supervisor's / HOD's own note skips approval and is already at the
                        // Stores stage, so tell Stores - never the creator's manager.
                        java.util.List<String> storesEmails = workflowRecipientResolver.procurementEmails();
                        if (storesEmails.isEmpty()) {
                            log.warn("No Stores recipients resolved for issue note {} - ISSUE_NOTE_CREATED not sent",
                                    number);
                        } else {
                            // Package C item 10: own template (ISSUE_NOTE_CREATED says "submitted for RM approval").
                            java.util.Map<String, Object> storesVars = new HashMap<>(vars);
                            storesVars.put("raisedBy", raisedBy);
                            emailService.sendEmailFromTemplate("ISSUE_NOTE_AUTO_TO_STORES", storesVars, storesEmails,
                                    null, null, "ISSUE_NOTE", String.valueOf(issueNote.getId()));
                        }
                        sendRaiserUpdate(issueNote, creator, "waiting for Stores", "Your issue note was submitted",
                                "You raised issue note " + number + ". No approval stage applies to you, so it is now "
                                        + "waiting for Stores to issue it.",
                                "Stores", storesEmails);
                        return;
                    }
                    // Route to the creator's RM (the approver). Skip (warn) if none resolves, rather than
                    // mail a "pending your approval" notice to the wrong person.
                    String rmEmail = workflowRecipientResolver.reportingManagerEmail(creator.getEmpNumber()).orElse(null);
                    String rmName = workflowRecipientResolver.reportingManager(creator.getEmpNumber())
                            .map(e -> e.getEmpName() != null && !e.getEmpName().isBlank() ? e.getEmpName()
                                    : "your Reporting Manager")
                            .orElse("your Reporting Manager");
                    if (rmEmail == null) {
                        log.warn("No RM recipient resolved for issue note {} — approval mail not sent", number);
                    } else {
                        sendActionRequired(issueNote, raisedBy, deptName, "raised by " + raisedBy + ", needs your approval",
                                "New issue note needs your approval",
                                raisedBy + " raised issue note " + number + ". It needs your approval as Reporting Manager.",
                                "Waiting for your approval (Reporting Manager)", java.util.List.of(rmEmail));
                    }
                    sendRaiserUpdate(issueNote, creator, "waiting for " + rmName,
                            "Your issue note was submitted",
                            "You raised issue note " + number + ". It is now waiting for " + rmName
                                    + " (Reporting Manager) to approve.",
                            rmName + " (Reporting Manager)", rmEmail == null ? java.util.List.of() : java.util.List.of(rmEmail));
                }
                case "ISSUE_NOTE_RM_APPROVED" -> {
                    // Next actor: Stores. The raiser is NOT CC'd any more: they get their own tracking mail.
                    java.util.List<String> procurementEmails = workflowRecipientResolver.procurementEmails();
                    String approver = String.valueOf(vars.getOrDefault("approverName", "Your Reporting Manager"));
                    if (procurementEmails.isEmpty()) {
                        log.warn("No Procurement recipients resolved for issue note {} — ISSUE_NOTE_RM_APPROVED not sent",
                                number);
                    } else {
                        sendActionRequired(issueNote, raisedBy, deptName, "raised by " + raisedBy + ", ready for Stores",
                                "Issue note approved by RM, ready for Stores",
                                raisedBy + " raised issue note " + number + ". " + approver
                                        + " (Reporting Manager) approved it. It is ready for you to issue, or to reject if "
                                        + "the stock is not available.",
                                "Waiting for Stores", procurementEmails);
                    }
                    sendRaiserUpdate(issueNote, creator, "approved by RM, waiting for Stores",
                            "Your issue note was approved by your Reporting Manager",
                            approver + " (Reporting Manager) approved issue note " + number
                                    + ". It is now waiting for Stores to issue it.",
                            "Stores", procurementEmails);
                }
                case EVENT_RETURNED -> sendRaiserUpdate(issueNote, creator, "materials returned to Stores",
                        "Materials were returned to Stores",
                        String.valueOf(vars.getOrDefault("returnedByName", "Stores")) + " recorded the return of the "
                                + "materials issued on issue note " + number + ". Reason: "
                                + vars.getOrDefault("returnReason", "No reason provided") + ".",
                        "Nobody: the issue note is closed (returned)", java.util.List.of());
                default -> {
                    // RM-rejected / goods-issued / stores-rejected: the raiser's own mail (existing templates).
                    if (!WorkflowMailRules.isValidEmail(creator.getEmail())) {
                        log.info("{} not sent to the raiser of issue note {} (employee {}): no valid name@domain email address",
                                templateCode, number, creator.getEmpNumber());
                        return;
                    }
                    emailService.sendEmailFromTemplate(templateCode, vars, creator.getEmail(), null, "ISSUE_NOTE",
                            String.valueOf(issueNote.getId()));
                }
            }
        } catch (Exception e) {
            log.error("Error sending {} for issue note {}: {}", templateCode,
                    issueNote.getIssueNoteNumber(), e.getMessage(), e);
        }
    }

    /** Next-actor mail ("<raiser> raised issue note X ..."), with the direct link added by EmailService. */
    private void sendActionRequired(IssueNote issueNote, String raisedBy, String deptName, String subjectSuffix,
            String headline, String message, String statusText, java.util.List<String> to) {
        java.util.Map<String, Object> v = new HashMap<>();
        v.put("issueNoteNumber", issueNote.getIssueNoteNumber());
        v.put("department", deptName);
        v.put("raisedBy", raisedBy);
        v.put("subjectSuffix", subjectSuffix);
        v.put("headline", headline);
        v.put("message", message);
        v.put("statusText", statusText);
        v.put("eventDate", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
        emailService.sendEmailFromTemplate("ISSUE_NOTE_ACTION_REQUIRED", v, to, null, null, "ISSUE_NOTE",
                String.valueOf(issueNote.getId()));
    }

    /**
     * Raiser tracking mail: what happened and who holds the note now. Skipped (one INFO line) when the raiser has
     * no valid email, and when the raiser is also one of the next actors (that mail already reaches them: ONE mail).
     * Never throws: a failure never blocks the business action.
     */
    private void sendRaiserUpdate(IssueNote issueNote, Employee creator, String subjectSuffix, String headline,
            String message, String holder, java.util.List<String> nextActors) {
        try {
            if (!WorkflowMailRules.isValidEmail(creator.getEmail())) {
                log.info("Tracking mail not sent to the raiser of issue note {} (employee {}): no valid name@domain email address",
                        issueNote.getIssueNoteNumber(), creator.getEmpNumber());
                return;
            }
            if (WorkflowMailRules.contains(nextActors, creator.getEmail())) {
                log.info("Tracking mail for issue note {} not sent separately: the raiser (employee {}) is also the next "
                        + "actor and already gets that mail", issueNote.getIssueNoteNumber(), creator.getEmpNumber());
                return;
            }
            java.util.Map<String, Object> v = new HashMap<>();
            v.put("issueNoteNumber", issueNote.getIssueNoteNumber());
            v.put("department", departmentNameOf(issueNote));
            v.put("raisedBy", creator.getEmpName() != null && !creator.getEmpName().isBlank()
                    ? creator.getEmpName() : "Employee " + creator.getEmpNumber());
            v.put("subjectSuffix", subjectSuffix);
            v.put("headline", headline);
            v.put("message", message);
            v.put("holder", holder);
            v.put("eventDate", LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
            emailService.sendEmailFromTemplate("ISSUE_NOTE_RAISER_UPDATE", v, creator.getEmail(), null, "ISSUE_NOTE",
                    String.valueOf(issueNote.getId()));
        } catch (Exception e) {
            log.error("Error sending tracking mail for issue note {}: {}", issueNote.getIssueNoteNumber(), e.getMessage(), e);
        }
    }
}
