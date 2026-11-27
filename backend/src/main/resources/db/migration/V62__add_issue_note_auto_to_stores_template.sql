-- V62: Add the ISSUE_NOTE_AUTO_TO_STORES email template (Package C item 10).
--
-- DATA ONLY and IDEMPOTENT: a single INSERT guarded by NOT EXISTS. It adds no constraint, no key and no
-- column, changes no existing row, and is safe to run twice (the second run inserts nothing).
--
-- Why: a Supervisor's or an HOD's OWN issue note needs no approval and is created straight at Stores. It used
-- to reuse ISSUE_NOTE_CREATED, whose text says "Submitted for RM Approval / requires your approval", which
-- reads wrongly for a Stores user. This template says what actually happened.

INSERT INTO tbl_email_template (
    template_code, template_name, template_subject, template_body,
    template_type, template_category, template_description,
    template_placeholders, is_html, template_status, template_lmd, template_lmu
)
SELECT
 'ISSUE_NOTE_AUTO_TO_STORES',
 'Issue Note Auto-Routed to Stores',
 'Issue Note Ready for Issue (No Approval Needed) - ${issueNoteNumber}',
 '<html><body style="font-family:Arial,sans-serif;color:#333;line-height:1.6">
<div style="max-width:600px;margin:0 auto;padding:20px;border:1px solid #ddd;border-radius:5px">
<h2 style="color:#2563eb">Issue Note Ready for Stores</h2>
<p>An issue note raised by a Supervisor or Department Head needs no approval and is ready for you to issue:</p>
<table style="width:100%;border-collapse:collapse;margin:20px 0">
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Issue Note No:</strong></td><td style="padding:10px;border:1px solid #ddd">${issueNoteNumber}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Department:</strong></td><td style="padding:10px;border:1px solid #ddd">${department}</td></tr>
<tr style="background:#f8f9fa"><td style="padding:10px;border:1px solid #ddd"><strong>Raised By:</strong></td><td style="padding:10px;border:1px solid #ddd">${raisedBy}</td></tr>
<tr><td style="padding:10px;border:1px solid #ddd"><strong>Issue Date:</strong></td><td style="padding:10px;border:1px solid #ddd">${issueDate}</td></tr>
</table>
<p>Please log in to ProcureZone to issue it, or reject it if the stock is not available.</p>
<p style="margin-top:30px">Best regards,<br/>ProcureZone System</p>
</div></body></html>',
 'NOTIFICATION', 'APPROVAL_WORKFLOW',
 'Sent to Stores when a Supervisor or HOD raises their own issue note (no approval stage; already at Stores)',
 '["issueNoteNumber","department","raisedBy","issueDate"]',
 1, 1, CURDATE(), 1
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tbl_email_template WHERE template_code = 'ISSUE_NOTE_AUTO_TO_STORES'
);
