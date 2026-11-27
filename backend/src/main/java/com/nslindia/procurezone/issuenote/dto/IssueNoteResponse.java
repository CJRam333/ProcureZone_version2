package com.nslindia.procurezone.issuenote.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Response DTO for Issue Note with full details.
 * Enriched with resolved master-data names (employee, department, company,
 * section, plant, issued-by) so the frontend never has to work from raw IDs —
 * same standard as IndentResponse.
 *
 * @author NSL India
 * @version 1.0
 */
public record IssueNoteResponse(
        Integer id,
        String issueNoteNumber,
        LocalDateTime issueDate,
        Integer companyId,
        String companyName,
        Integer departmentId,
        String departmentName,
        Integer sectionId,
        String sectionName,
        Integer plantId,
        String plantName,
        String issuedTo,
        String purpose,
        String comments,
        Integer createdBy,
        Integer employeeNumber,
        String employeeName,
        Integer approvedBy,
        LocalDateTime approvedByDate,
        Integer storesBy,
        LocalDateTime storesByDate,
        String issuedByName,
        Integer rmApprovedBy,
        String rmApprovedByName,
        LocalDateTime rmApprovedByDate,
        Integer status,
        String statusDescription,
        String displayStatus,
        Integer approvedStatus,
        Integer storesByStatus,
        LocalDateTime lastModifiedDate,
        Integer lastModifiedBy,
        List<IssueNoteDetailResponse> details,
        BigDecimal totalAmount,
        /** Derived approval stage: DRAFT, RM, STORES, ISSUED, TERMINAL or UNKNOWN (server-side truth). */
        String workflowStage,
        /** True only when THE CALLER may RM-approve / RM-reject this note right now (GET by id only). */
        boolean canApprove,
        /** True only when THE CALLER may issue / stores-reject this note right now (GET by id only). */
        boolean canIssue) {

    /** Copy carrying the caller-specific action flags (computed by the central issue-note guard). */
    public IssueNoteResponse withActions(boolean canApprove, boolean canIssue) {
        return new IssueNoteResponse(id, issueNoteNumber, issueDate, companyId, companyName, departmentId,
                departmentName, sectionId, sectionName, plantId, plantName, issuedTo, purpose, comments,
                createdBy, employeeNumber, employeeName, approvedBy, approvedByDate, storesBy, storesByDate,
                issuedByName, rmApprovedBy, rmApprovedByName, rmApprovedByDate, status, statusDescription,
                displayStatus, approvedStatus, storesByStatus, lastModifiedDate, lastModifiedBy, details,
                totalAmount, workflowStage, canApprove, canIssue);
    }

    /**
     * Detail line item response — enriched with material codes/names (no UOM: Package B removed it).
     */
    public record IssueNoteDetailResponse(
            Integer id,
            Integer materialId,
            String materialCode,
            String materialName,
            // Material's description (tbl_material_master.material_desc) — the value the Items-card
            // "Description" column shows, distinct from materialCode and materialName.
            String materialDescription,
            BigDecimal quantity,
            BigDecimal rmQuantity,
            BigDecimal currentEffectiveQuantity,
            BigDecimal rate,
            BigDecimal amount,
            String purpose,
            Integer status,
            // The specific company id captured for this line at creation (null for legacy rows). Lets the
            // edit form round-trip the selection so it isn't lost on save.
            Integer companyId,
            String companies,
            java.util.List<com.nslindia.procurezone.common.dto.QuantityEditDTO> quantityHistory,
            // Current authoritative stock (aggregated tbl_map_company_plant_material.map_quantity_stores
            // across companies/plants) — raw SAP-fed figure for informational display only.
            BigDecimal storesBalance) {
    }
}
