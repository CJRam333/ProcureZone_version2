package com.nslindia.procurezone.notification.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * DTO for email sending requests
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmailRequest {

    private List<String> to;
    private List<String> cc;
    private List<String> bcc;
    private String subject;
    private String body;
    private String templateCode;
    // Package C: the document this mail is about (written to tbl_email_log.log_reference_type / _id)
    private String referenceType;
    private String referenceId;
    private Map<String, Object> templateVariables;
    private List<EmailAttachment> attachments;
    private boolean isHtml;

    @Builder.Default
    private boolean logEmail = true;

    /**
     * Mail-health alert / canary mail (internal address): bypasses the recipient redirect, never raises a fault
     * alert itself (loop guard) and logs its own failure quietly. Always false for workflow mail.
     */
    @Builder.Default
    private boolean internal = false;

    /**
     * Add a TO recipient
     */
    public void addToRecipient(String email) {
        if (to == null) {
            to = new ArrayList<>();
        }
        to.add(email);
    }

    /**
     * Add a CC recipient
     */
    public void addCcRecipient(String email) {
        if (cc == null) {
            cc = new ArrayList<>();
        }
        cc.add(email);
    }

    /**
     * Add an attachment
     */
    public void addAttachment(EmailAttachment attachment) {
        if (attachments == null) {
            attachments = new ArrayList<>();
        }
        attachments.add(attachment);
    }
}
