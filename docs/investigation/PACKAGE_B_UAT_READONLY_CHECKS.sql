-- PACKAGE B: READ-ONLY checks to run on UAT BEFORE deploying. SELECT only; nothing here changes data.
-- Lists the issue notes and users that the new issue-note rules would block or re-route.
-- Issue-note columns: issue_note_status (S), issue_note_approved_status (A), issue_note_storesby_status (stores).

-- B1. IN-FLIGHT notes waiting at the RM stage (S=2, A=1) whose raiser does NOT have exactly ONE active manager.
--     The RM stage needs exactly one valid manager; these notes cannot be approved (clear "Reporting-data error").
SELECT n.issue_note_id, n.issue_note_no, n.issue_note_createdby AS raiser_no,
       (SELECT COUNT(*) FROM tbl_map_emp_reporting r
         WHERE r.report_sub = n.issue_note_createdby AND r.report_status = 1) AS active_managers
  FROM tbl_issue_note n
 WHERE n.issue_note_status = 2 AND n.issue_note_approved_status = 1
   AND (SELECT COUNT(*) FROM tbl_map_emp_reporting r
         WHERE r.report_sub = n.issue_note_createdby AND r.report_status = 1) <> 1
 ORDER BY n.issue_note_id;

-- B2. IN-FLIGHT notes at the RM stage whose raiser's only manager does NOT hold the Supervisor role
--     (the RM must hold Supervisor; these notes cannot be approved until the role is added).
SELECT n.issue_note_id, n.issue_note_no, n.issue_note_createdby AS raiser_no, r.report_sup AS rm_no
  FROM tbl_issue_note n
  JOIN tbl_map_emp_reporting r ON r.report_sub = n.issue_note_createdby AND r.report_status = 1
 WHERE n.issue_note_status = 2 AND n.issue_note_approved_status = 1
   AND NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                    WHERE er.emp_number = r.report_sup AND er.emp_roles_status = 1 AND rm.role_code = 'Supervisor')
 ORDER BY n.issue_note_id;

-- B3. Supervisor- or HOD-raised notes that are STILL waiting at the RM stage. New rule: their own notes go
--     straight to Stores. Existing in-flight ones keep waiting for their manager's RM approval (not moved).
SELECT n.issue_note_id, n.issue_note_no, n.issue_note_createdby AS raiser_no
  FROM tbl_issue_note n
 WHERE n.issue_note_status = 2 AND n.issue_note_approved_status = 1
   AND EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                WHERE er.emp_number = n.issue_note_createdby AND er.emp_roles_status = 1
                  AND rm.role_code IN ('Supervisor', 'Department Head'))
 ORDER BY n.issue_note_id;

-- B4. Notes in a state with NO stage under the new rules (legacy "manager approved" = 4, "manager rejected" = 6,
--     "pending store issue" = 7 and similar). They cannot be acted on; counts by status.
SELECT n.issue_note_status, n.issue_note_approved_status, n.issue_note_storesby_status, COUNT(*) AS notes
  FROM tbl_issue_note n
 WHERE n.issue_note_status IN (4, 6, 7)
 GROUP BY 1, 2, 3 ORDER BY notes DESC;

-- B5. Who can act as STORES. The role code 'IissueConfirm' (double i) normalizes to IISSUECONFIRM, NOT ISSUECONFIRM,
--     so in practice Stores users act through the Procurement role. Counts of ACTIVE holders:
SELECT rm.role_code, COUNT(DISTINCT er.emp_number) AS active_holders
  FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
 WHERE er.emp_roles_status = 1 AND rm.role_code IN ('Procurement', 'IissueConfirm', 'IssueConfirm')
 GROUP BY rm.role_code;

-- B6. ADMIN-only users who raised issue notes (Admin no longer raises; confirm nobody depended on it).
SELECT n.issue_note_createdby AS emp_number, COUNT(*) AS notes_raised
  FROM tbl_issue_note n
 WHERE EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                WHERE er.emp_number = n.issue_note_createdby AND er.emp_roles_status = 1
                  AND rm.role_code IN ('Admin', 'Super Admin'))
   AND NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                    WHERE er.emp_number = n.issue_note_createdby AND er.emp_roles_status = 1
                      AND rm.role_code IN ('User', 'Supervisor', 'Department Head'))
 GROUP BY n.issue_note_createdby ORDER BY notes_raised DESC;

-- B7. Notes where the approver recorded on the note is the raiser (self-approved). These are LEGACY rows; the new
--     guard makes new ones impossible. Information for the business: how much history was self-approved.
SELECT n.issue_note_id, n.issue_note_no, n.issue_note_createdby AS raiser_no
  FROM tbl_issue_note n
 WHERE n.issue_note_rm_approvedby = n.issue_note_createdby OR n.issue_note_approvedby = n.issue_note_createdby
 ORDER BY n.issue_note_id;

-- B8. UOM on issue-note lines (information only: the UOM is no longer collected; the column stays nullable).
SELECT COUNT(*) AS total_lines, SUM(issue_note_details_umo IS NULL) AS lines_without_uom,
       ROUND(100 * SUM(issue_note_details_umo IS NULL) / COUNT(*), 1) AS pct_without_uom
  FROM tbl_issue_note_details;
