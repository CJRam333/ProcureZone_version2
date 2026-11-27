package com.nslindia.procurezone.masterdata.dto;

import java.math.BigDecimal;

public record MaterialDropdownResponse(
        Integer materialId,
        String materialCode,
        String materialName,
        String materialDescription,
        Integer companyId,
        String companyName,
        Integer plantId,
        String plantName,
        BigDecimal stockQuantity) {

    /**
     * Picker row: one per material + company, so there is no single plant to report (stock is the sum over
     * the company's plants). plantId / plantName are null; nothing downstream sends or stores a plant from the
     * picker (the indent and issue-note requests carry only materialId and companyId).
     */
    public MaterialDropdownResponse(
            Integer materialId, String materialCode, String materialName, String materialDescription,
            Integer companyId, String companyName, BigDecimal stockQuantity) {
        this(materialId, materialCode, materialName, materialDescription, companyId, companyName,
                null, null, stockQuantity);
    }

    public String displayLabel() {
        String desc = (materialDescription != null && !materialDescription.isBlank())
                ? " (" + materialDescription + ")" : "";
        BigDecimal qty = stockQuantity != null ? stockQuantity : BigDecimal.ZERO;
        return String.format("[%s] — %s%s | Company: %s | Stock: %s",
                materialCode, materialName, desc, companyName,
                qty.stripTrailingZeros().toPlainString());
    }
}
