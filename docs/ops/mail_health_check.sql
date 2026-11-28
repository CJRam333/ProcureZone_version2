-- ProcureZone mail health check. READ-ONLY: SELECT statements only, safe to run on UAT or production at any time.
-- Run the five sections in order (mysql, MySQL Workbench or any client). Column names were checked against the schema
-- as it is after migration V64 (tbl_email_log needs V61 for log_reference_type / log_reference_id).
-- No names and no email addresses are selected: people are identified by employee number only.

-- ---------------------------------------------------------------------------------------------------
-- 1. Mail counts by template and status, last 7 days
--    SENT should dominate; any FAILED / PENDING line needs a look at section 2.
-- ---------------------------------------------------------------------------------------------------
SELECT log_template_code AS template,
       log_status        AS status,
       COUNT(*)          AS mails,
       MIN(log_sent_date) AS first_at,
       MAX(log_sent_date) AS last_at
FROM tbl_email_log
WHERE log_sent_date >= DATE_SUB(NOW(), INTERVAL 7 DAY)
GROUP BY log_template_code, log_status
ORDER BY log_template_code, log_status;

-- ---------------------------------------------------------------------------------------------------
-- 2. Every row that is not SENT (all time, newest first)
--    log_error_message is the reason ("no valid recipient" = an address was not an email address;
--    "blocked by redirect policy" = MAIL_REDIRECT_ENABLED is on and MAIL_REDIRECT_TO is empty).
--    log_retry_count 3 means the retry job has given up on it. log_to is deliberately not selected.
-- ---------------------------------------------------------------------------------------------------
SELECT log_id,
       log_sent_date,
       log_template_code      AS template,
       log_reference_type     AS ref_type,
       log_reference_id       AS ref_id,
       log_status             AS status,
       log_retry_count        AS retries,
       log_triggered_by       AS triggered_by,
       LEFT(REPLACE(REPLACE(log_error_message, CHAR(10), ' '), CHAR(13), ' '), 200) AS error
FROM tbl_email_log
WHERE log_status <> 'SENT'
ORDER BY log_id DESC;

-- ---------------------------------------------------------------------------------------------------
-- 3a. Indent workflow events (last 7 days) with no mail row for that indent logged at or after the event
--     (log_reference_type = 'INDENT' and log_reference_id = the indent id). A line here is an action that
--     produced no mail at all, FAILED rows included (those show up in section 2 instead).
-- ---------------------------------------------------------------------------------------------------
SELECT w.workflow_id,
       w.indent_id,
       i.indent_no,
       w.action,
       w.action_date
FROM tbl_approval_workflow w
JOIN tbl_indent_master i ON i.indent_id = w.indent_id
WHERE w.action_date >= DATE_SUB(NOW(), INTERVAL 7 DAY)
  AND NOT EXISTS (
        SELECT 1
        FROM tbl_email_log l
        WHERE l.log_reference_type = 'INDENT'
          AND l.log_reference_id = CAST(w.indent_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci
          AND l.log_sent_date >= DATE_SUB(w.action_date, INTERVAL 5 MINUTE)
  )
ORDER BY w.action_date DESC;

-- 3b. Indents raised in the last 7 days beyond draft (indent_status > 1) with no mail row of any kind.
SELECT i.indent_id, i.indent_no, i.indent_status, i.indent_date
FROM tbl_indent_master i
WHERE i.indent_date >= DATE_SUB(NOW(), INTERVAL 7 DAY)
  AND i.indent_status > 1
  AND NOT EXISTS (
        SELECT 1
        FROM tbl_email_log l
        WHERE l.log_reference_type = 'INDENT'
          AND l.log_reference_id = CAST(i.indent_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci
  )
ORDER BY i.indent_date DESC;

-- 3c. Issue notes from the last 7 days beyond draft (issue_note_status > 1) with no mail row of any kind.
SELECT n.issue_note_id, n.issue_note_no, n.issue_note_status, n.issue_note_date
FROM tbl_issue_note n
WHERE n.issue_note_date >= DATE_SUB(NOW(), INTERVAL 7 DAY)
  AND n.issue_note_status > 1
  AND NOT EXISTS (
        SELECT 1
        FROM tbl_email_log l
        WHERE l.log_reference_type = 'ISSUE_NOTE'
          AND l.log_reference_id = CAST(n.issue_note_id AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci
  )
ORDER BY n.issue_note_date DESC;

-- ---------------------------------------------------------------------------------------------------
-- 4. Active workflow users (role User, Supervisor, Department Head or Procurement) whose login/email
--    value is not a valid name@domain.tld address. They are skipped as mail recipients (one alert each).
--    problem: EMPTY, USERNAME (no '@': a local-password login such as the one behind the UAT failure)
--    or MALFORMED. The pattern is the one EmailService uses.
-- ---------------------------------------------------------------------------------------------------
SELECT e.emp_number,
       r.role_name AS role,
       CASE
         WHEN e.emp_email IS NULL OR TRIM(e.emp_email) = '' THEN 'EMPTY'
         WHEN e.emp_email NOT LIKE '%@%'                    THEN 'USERNAME'
         ELSE 'MALFORMED'
       END AS problem
FROM tbl_emp_master e
JOIN tbl_map_emp_roles m ON m.emp_number = e.emp_number AND m.emp_roles_status = 1
JOIN tbl_roles_master r  ON r.role_id = m.role_id
WHERE e.emp_status = 1
  AND r.role_name IN ('User', 'Supervisor', 'Department Head', 'Procurement')
  AND (e.emp_email IS NULL
       OR TRIM(e.emp_email) = ''
       OR NOT (e.emp_email REGEXP '^[^@[:space:]]+@([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?[.])+[A-Za-z]{2,}$'))
ORDER BY r.role_name, e.emp_number;
