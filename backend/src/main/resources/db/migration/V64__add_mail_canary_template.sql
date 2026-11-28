-- V64: Daily mail canary template (mail-health feature).
--
-- DATA ONLY and IDEMPOTENT. No column, no constraint, no index. The INSERT is guarded by NOT EXISTS on the
-- template code, so a second run inserts nothing and an edit made to the template in the database is kept.
--
-- MAIL_CANARY is sent once a day to the alert address (MAIL_ALERT_TO) so a silent mail outage is noticed:
-- yesterday's SENT and FAILED counts by template and the redirect state, all filled in by MailHealthAlertService.
-- The alert mails themselves are built in code and need no template.

INSERT INTO tbl_email_template (
    template_code, template_name, template_subject, template_body,
    template_type, template_category, template_description,
    template_placeholders, is_html, template_status, template_lmd, template_lmu
)
SELECT
 'MAIL_CANARY',
 'Daily mail canary',
 'ProcureZone mail canary ${date}',
 '<html><body style="font-family:Arial,sans-serif;color:#333"><div style="max-width:640px;margin:0 auto;padding:20px">
<h2 style="color:#2c3e50">ProcureZone mail canary ${date}</h2>
<p>This mail confirms that ProcureZone can send mail. If it does not arrive, mail is down.</p>
<p><strong>Recipient redirect:</strong> ${redirectState}</p>
<p><strong>Yesterday (${yesterday}), mail rows by template:</strong></p>
${countsTable}
<p style="margin-top:30px;color:#777">Generated ${generatedAt} (server time).</p>
</div></body></html>',
 'NOTIFICATION', 'SYSTEM_ALERT',
 'Daily canary to the alert address: yesterday SENT / FAILED counts by template and the redirect state',
 '["date","yesterday","redirectState","countsTable","generatedAt"]',
 1, 1, CURDATE(), 1
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM tbl_email_template WHERE template_code = 'MAIL_CANARY'
);
