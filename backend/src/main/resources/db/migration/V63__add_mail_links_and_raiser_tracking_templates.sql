-- V63: Direct links and raiser tracking mails (mail-links feature).
--
-- DATA ONLY and IDEMPOTENT. No column, no constraint, no key. Safe to run twice:
--   * each INSERT is guarded by NOT EXISTS on the template code (a second run inserts nothing);
--   * the one UPDATE only adds the ${linkBlock} placeholder to a template that does not have it yet
--     (guarded by NOT LIKE), so a second run changes nothing and any other edit made to a template body
--     in the database is kept: only the closing "Best regards" paragraph gets the placeholder in front of it.
--
-- ${linkBlock} is filled in by EmailService (button + the full link as visible text) from the document
-- reference every indent / issue-note mail carries, and is an EMPTY string when APP_BASE_URL is not set.
--
-- New templates (the old wording could not serve both the raiser and the next actor: for example
-- INDENT_L1_APPROVED is sent to the Department Head but reads "Dear <creator>, your indent ..."):
--   INDENT_ACTION_REQUIRED       next actor (RM / Department Head / Procurement): "<raiser> raised indent X ..."
--   INDENT_RAISER_UPDATE         the raiser: what happened and who holds the indent now
--   ISSUE_NOTE_ACTION_REQUIRED   next actor (RM / Stores)
--   ISSUE_NOTE_RAISER_UPDATE     the raiser

-- ---------------------------------------------------------------------------------------------------
-- INDENT_ACTION_REQUIRED
-- ---------------------------------------------------------------------------------------------------
INSERT INTO tbl_email_template (
    template_code, template_name, template_subject, template_body,
    template_type, template_category, template_description,
    template_placeholders, is_html, template_status, template_lmd, template_lmu
)
SELECT
 'INDENT_ACTION_REQUIRED',
 'Indent - Action Required (next approver)',
 'Indent ${indentNumber}: ${subjectSuffix}',
 '<html><body style="font-family:Arial,sans-serif;color:#333;line-height:1.6">
<div style="max-width:600px;margin:0 auto;padding:20px;border:1px solid #ddd;border-radius:5px">
<h2 style="color:#2563eb">${headline}</h2>
<p>${message}</p>
<table style="width:100%;border-collapse:collapse;margin:20px 0">
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Indent No:</strong></td><td style="padding:10px;border:1px solid #ddd">${indentNumber}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Department:</strong></td><td style="padding:10px;border:1px solid #ddd">${department}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Raised By:</strong></td><td style="padding:10px;border:1px solid #ddd">${raisedBy}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Status:</strong></td><td style="padding:10px;border:1px solid #ddd">${statusText}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Date:</strong></td><td style="padding:10px;border:1px solid #ddd">${eventDate}</td></tr>
</table>
${linkBlock}
<p style="margin-top:30px">Best regards,<br/>ProcureZone System</p>
</div></body></html>',
 'NOTIFICATION', 'APPROVAL_WORKFLOW',
 'Sent to the next actor (RM, Department Head or Procurement) when an indent reaches them; names the raiser and links to the indent',
 '["indentNumber","department","raisedBy","subjectSuffix","headline","message","statusText","eventDate","linkBlock"]',
 1, 1, CURDATE(), 1
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tbl_email_template WHERE template_code = 'INDENT_ACTION_REQUIRED'
);

-- ---------------------------------------------------------------------------------------------------
-- INDENT_RAISER_UPDATE
-- ---------------------------------------------------------------------------------------------------
INSERT INTO tbl_email_template (
    template_code, template_name, template_subject, template_body,
    template_type, template_category, template_description,
    template_placeholders, is_html, template_status, template_lmd, template_lmu
)
SELECT
 'INDENT_RAISER_UPDATE',
 'Indent - Update to Raiser',
 'Indent ${indentNumber}: ${subjectSuffix}',
 '<html><body style="font-family:Arial,sans-serif;color:#333;line-height:1.6">
<div style="max-width:600px;margin:0 auto;padding:20px;border:1px solid #ddd;border-radius:5px">
<h2 style="color:#2563eb">${headline}</h2>
<p>Dear ${raisedBy},</p>
<p>${message}</p>
<table style="width:100%;border-collapse:collapse;margin:20px 0">
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Indent No:</strong></td><td style="padding:10px;border:1px solid #ddd">${indentNumber}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Department:</strong></td><td style="padding:10px;border:1px solid #ddd">${department}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Now With:</strong></td><td style="padding:10px;border:1px solid #ddd">${holder}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Date:</strong></td><td style="padding:10px;border:1px solid #ddd">${eventDate}</td></tr>
</table>
${linkBlock}
<p>This is an automatic update on an indent you raised.</p>
<p style="margin-top:30px">Best regards,<br/>ProcureZone System</p>
</div></body></html>',
 'NOTIFICATION', 'APPROVAL_WORKFLOW',
 'Sent to the person who raised an indent on every workflow event: what happened and who holds it now',
 '["indentNumber","department","raisedBy","subjectSuffix","headline","message","holder","eventDate","linkBlock"]',
 1, 1, CURDATE(), 1
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tbl_email_template WHERE template_code = 'INDENT_RAISER_UPDATE'
);

-- ---------------------------------------------------------------------------------------------------
-- ISSUE_NOTE_ACTION_REQUIRED
-- ---------------------------------------------------------------------------------------------------
INSERT INTO tbl_email_template (
    template_code, template_name, template_subject, template_body,
    template_type, template_category, template_description,
    template_placeholders, is_html, template_status, template_lmd, template_lmu
)
SELECT
 'ISSUE_NOTE_ACTION_REQUIRED',
 'Issue Note - Action Required (next approver)',
 'Issue Note ${issueNoteNumber}: ${subjectSuffix}',
 '<html><body style="font-family:Arial,sans-serif;color:#333;line-height:1.6">
<div style="max-width:600px;margin:0 auto;padding:20px;border:1px solid #ddd;border-radius:5px">
<h2 style="color:#2563eb">${headline}</h2>
<p>${message}</p>
<table style="width:100%;border-collapse:collapse;margin:20px 0">
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Issue Note No:</strong></td><td style="padding:10px;border:1px solid #ddd">${issueNoteNumber}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Department:</strong></td><td style="padding:10px;border:1px solid #ddd">${department}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Raised By:</strong></td><td style="padding:10px;border:1px solid #ddd">${raisedBy}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Status:</strong></td><td style="padding:10px;border:1px solid #ddd">${statusText}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Date:</strong></td><td style="padding:10px;border:1px solid #ddd">${eventDate}</td></tr>
</table>
${linkBlock}
<p style="margin-top:30px">Best regards,<br/>ProcureZone System</p>
</div></body></html>',
 'NOTIFICATION', 'APPROVAL_WORKFLOW',
 'Sent to the next actor (RM or Stores) when an issue note reaches them; names the raiser and links to the issue note',
 '["issueNoteNumber","department","raisedBy","subjectSuffix","headline","message","statusText","eventDate","linkBlock"]',
 1, 1, CURDATE(), 1
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tbl_email_template WHERE template_code = 'ISSUE_NOTE_ACTION_REQUIRED'
);

-- ---------------------------------------------------------------------------------------------------
-- ISSUE_NOTE_RAISER_UPDATE
-- ---------------------------------------------------------------------------------------------------
INSERT INTO tbl_email_template (
    template_code, template_name, template_subject, template_body,
    template_type, template_category, template_description,
    template_placeholders, is_html, template_status, template_lmd, template_lmu
)
SELECT
 'ISSUE_NOTE_RAISER_UPDATE',
 'Issue Note - Update to Raiser',
 'Issue Note ${issueNoteNumber}: ${subjectSuffix}',
 '<html><body style="font-family:Arial,sans-serif;color:#333;line-height:1.6">
<div style="max-width:600px;margin:0 auto;padding:20px;border:1px solid #ddd;border-radius:5px">
<h2 style="color:#2563eb">${headline}</h2>
<p>Dear ${raisedBy},</p>
<p>${message}</p>
<table style="width:100%;border-collapse:collapse;margin:20px 0">
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Issue Note No:</strong></td><td style="padding:10px;border:1px solid #ddd">${issueNoteNumber}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Department:</strong></td><td style="padding:10px;border:1px solid #ddd">${department}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Now With:</strong></td><td style="padding:10px;border:1px solid #ddd">${holder}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Date:</strong></td><td style="padding:10px;border:1px solid #ddd">${eventDate}</td></tr>
</table>
${linkBlock}
<p>This is an automatic update on an issue note you raised.</p>
<p style="margin-top:30px">Best regards,<br/>ProcureZone System</p>
</div></body></html>',
 'NOTIFICATION', 'APPROVAL_WORKFLOW',
 'Sent to the person who raised an issue note on every workflow event: what happened and who holds it now',
 '["issueNoteNumber","department","raisedBy","subjectSuffix","headline","message","holder","eventDate","linkBlock"]',
 1, 1, CURDATE(), 1
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tbl_email_template WHERE template_code = 'ISSUE_NOTE_RAISER_UPDATE'
);

-- ---------------------------------------------------------------------------------------------------
-- Add the link to the existing templates that are still sent as they are (raiser-bound mails and the
-- Supervisor/HOD-note mail to Stores). Only the placeholder is inserted, in front of the closing paragraph.
-- ---------------------------------------------------------------------------------------------------
UPDATE tbl_email_template
   SET template_body = REPLACE(template_body,
                               '<p style="margin-top:30px">Best regards',
                               '${linkBlock}<p style="margin-top:30px">Best regards')
 WHERE template_code IN ('INDENT_L1_REJECTED', 'INDENT_L2_REJECTED', 'INDENT_CANCELLED',
                         'INDENT_PROCUREMENT_STATUS_CHANGED',
                         'ISSUE_NOTE_RM_REJECTED', 'ISSUE_NOTE_ISSUED', 'ISSUE_NOTE_STORES_REJECTED',
                         'ISSUE_NOTE_AUTO_TO_STORES')
   AND template_body LIKE '%<p style="margin-top:30px">Best regards%'
   AND template_body NOT LIKE '%${linkBlock}%';
