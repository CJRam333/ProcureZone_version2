package com.nslindia.procurezone.indent.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * DTO for full indent response with all details.
 */
public record IndentResponse(
        Integer id,
        String indentNumber,
        String indentYear,
        LocalDateTime indentDate,
        Integer companyId,
        String companyName,
        Integer departmentId,
        String departmentName,
        Integer sectionId,
        String sectionName,
        Integer plantId,
        String plantName,
        Integer employeeId,
        String employeeName,
        String comments,
        LocalDate deliveryDate,
        String poNumber,
        Integer createdById,
        String createdByName,
        Integer approvedById,
        String approvedByName,
        LocalDateTime approvedByDate,
        Integer finalApprovedById,
        String finalApprovedByName,
        LocalDateTime finalApprovedDate,
        Integer procurementById,
        String procurementByName,
        String remarks,
        String finalRemarks,
        Integer statusId,
        String statusName,
        Integer approvedStatusId,
        String approvedStatusName,
        Integer finalStatusId,
        String finalStatusName,
        Integer procurementStatusId,
        String procurementStatusName,
        LocalDateTime lastModifiedDate,
        Integer lastModifiedBy,
        String displayStatus,
        List<IndentDetailResponse> details,
        /** Derived approval stage: DRAFT, RM, HOD, PROCUREMENT, TERMINAL or UNKNOWN (server-side truth). */
        String workflowStage,
        /** True only when THE CALLER may approve this indent right now (always false on action responses). */
        boolean canApprove,
        /** True only when THE CALLER may reject this indent right now (always false on action responses). */
        boolean canReject) {

    /** Copy carrying the caller-specific action flags (computed by the central approval guard). */
    public IndentResponse withActions(boolean canApprove, boolean canReject) {
        return new IndentResponse(id, indentNumber, indentYear, indentDate, companyId, companyName,
                departmentId, departmentName, sectionId, sectionName, plantId, plantName,
                employeeId, employeeName, comments, deliveryDate, poNumber, createdById, createdByName,
                approvedById, approvedByName, approvedByDate, finalApprovedById, finalApprovedByName,
                finalApprovedDate, procurementById, procurementByName, remarks, finalRemarks,
                statusId, statusName, approvedStatusId, approvedStatusName, finalStatusId, finalStatusName,
                procurementStatusId, procurementStatusName, lastModifiedDate, lastModifiedBy,
                displayStatus, details, workflowStage, canApprove, canReject);
    }
}
