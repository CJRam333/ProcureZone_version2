-- PACKAGE A: READ-ONLY checks to run on UAT BEFORE deploying. SELECT only; nothing here changes data.
-- Each query lists rows that will be BLOCKED (with a clear message) by the new approval rules.

-- A1. Active users with NO active reporting manager (their indents cannot be routed to an RM).
--     Expected rows: top-of-chain HODs only. Anyone else here needs a manager assigned.
SELECT e.emp_number, e.emp_name, e.emp_email,
       (SELECT GROUP_CONCAT(rm.role_code ORDER BY rm.role_code)
          FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
         WHERE er.emp_number = e.emp_number AND er.emp_roles_status = 1) AS active_roles
  FROM tbl_emp_master e
 WHERE e.emp_status = 1
   AND NOT EXISTS (SELECT 1 FROM tbl_map_emp_reporting r
                    WHERE r.report_sub = e.emp_number AND r.report_status = 1)
 ORDER BY e.emp_name;

-- A2. Users with TWO OR MORE active reporting managers (rule: exactly one RM).
SELECT r.report_sub AS emp_number, e.emp_name, COUNT(*) AS active_rows,
       GROUP_CONCAT(r.report_sup ORDER BY r.report_sup) AS manager_emp_numbers
  FROM tbl_map_emp_reporting r
  JOIN tbl_emp_master e ON e.emp_number = r.report_sub
 WHERE r.report_status = 1
 GROUP BY r.report_sub, e.emp_name
HAVING COUNT(*) > 1
 ORDER BY active_rows DESC, e.emp_name;

-- A3. Self-reporting rows (nobody reports to themselves).
SELECT r.report_id, r.report_sub AS emp_number, e.emp_name, r.report_status
  FROM tbl_map_emp_reporting r
  JOIN tbl_emp_master e ON e.emp_number = r.report_sub
 WHERE r.report_status = 1 AND r.report_sub = r.report_sup;

-- A4. Managers who have active direct reports but do NOT hold the Supervisor role
--     (the RM stage now requires Supervisor). has_dept_head = 1 means they are HODs, who legitimately
--     need no Supervisor role UNLESS they are also someone's direct RM - review those rows.
SELECT m.emp_number, m.emp_name, COUNT(DISTINCT r.report_sub) AS direct_reports,
       EXISTS (SELECT 1 FROM tbl_map_emp_roles er2 JOIN tbl_roles_master rm2 ON rm2.role_id = er2.role_id
                WHERE er2.emp_number = m.emp_number AND er2.emp_roles_status = 1
                  AND rm2.role_code = 'Department Head') AS has_dept_head
  FROM tbl_map_emp_reporting r
  JOIN tbl_emp_master m ON m.emp_number = r.report_sup
 WHERE r.report_status = 1 AND m.emp_status = 1 AND r.report_sub <> r.report_sup
   AND NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                    WHERE er.emp_number = m.emp_number AND er.emp_roles_status = 1
                      AND rm.role_code = 'Supervisor')
 GROUP BY m.emp_number, m.emp_name
 ORDER BY direct_reports DESC;

-- A5. Plant-Manager-only users: hold Plant Manager and NO role that carries approval or routing
--     (Supervisor, Department Head, Procurement). They lose approval power; confirm nobody relied on it.
SELECT e.emp_number, e.emp_name, e.emp_email,
       (SELECT GROUP_CONCAT(rm.role_code ORDER BY rm.role_code)
          FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
         WHERE er.emp_number = e.emp_number AND er.emp_roles_status = 1) AS active_roles
  FROM tbl_emp_master e
 WHERE e.emp_status = 1
   AND EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                WHERE er.emp_number = e.emp_number AND er.emp_roles_status = 1
                  AND REPLACE(rm.role_code, ' ', '') = 'PlantManager')
   AND NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                    WHERE er.emp_number = e.emp_number AND er.emp_roles_status = 1
                      AND rm.role_code IN ('Supervisor', 'Department Head', 'Procurement'))
 ORDER BY e.emp_name;

-- A6. Supervisors with NO HOD: no active manager at all, or a manager who does not hold Department Head.
--     A Supervisor-raised indent waits for "the Supervisor's own manager = HOD"; these rows would be stuck.
SELECT s.emp_number, s.emp_name,
       CASE WHEN r.report_id IS NULL THEN 'no active manager'
            ELSE CONCAT('manager ', mg.emp_name, ' (', mg.emp_number, ') is not a Department Head') END AS problem
  FROM tbl_emp_master s
  LEFT JOIN tbl_map_emp_reporting r ON r.report_sub = s.emp_number AND r.report_status = 1
  LEFT JOIN tbl_emp_master mg ON mg.emp_number = r.report_sup
 WHERE s.emp_status = 1
   AND EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                WHERE er.emp_number = s.emp_number AND er.emp_roles_status = 1 AND rm.role_code = 'Supervisor')
   AND (r.report_id IS NULL
        OR NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                        WHERE er.emp_number = r.report_sup AND er.emp_roles_status = 1
                          AND rm.role_code = 'Department Head'))
 ORDER BY s.emp_name;

-- A7. Users whose RM chain has an EXTRA LAYER (user -> RM -> X -> HOD): the HOD is now strictly "the RM's
--     manager", so if that manager is not a Department Head, or the RM has no manager, nobody can act at the
--     HOD stage for these users' indents.
SELECT u.emp_number AS user_no, u.emp_name AS user_name, rm.emp_number AS rm_no, rm.emp_name AS rm_name,
       CASE WHEN r2.report_id IS NULL THEN 'RM has no manager (no HOD)'
            ELSE CONCAT('RM''s manager ', mg.emp_name, ' (', mg.emp_number, ') is not a Department Head') END AS problem
  FROM tbl_map_emp_reporting r1
  JOIN tbl_emp_master u  ON u.emp_number  = r1.report_sub AND u.emp_status = 1
  JOIN tbl_emp_master rm ON rm.emp_number = r1.report_sup
  LEFT JOIN tbl_map_emp_reporting r2 ON r2.report_sub = r1.report_sup AND r2.report_status = 1
  LEFT JOIN tbl_emp_master mg ON mg.emp_number = r2.report_sup
 WHERE r1.report_status = 1 AND r1.report_sub <> r1.report_sup
   AND (r2.report_id IS NULL
        OR NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rr ON rr.role_id = er.role_id
                        WHERE er.emp_number = r2.report_sup AND er.emp_roles_status = 1
                          AND rr.role_code = 'Department Head'))
 ORDER BY rm.emp_name, u.emp_name;

-- A8. IN-FLIGHT indents that the new rules cannot route today (the practical blast radius).
--     RM stage: raiser without exactly one active manager.  HOD stage: no recorded RM-stage approver, or that
--     approver does not have exactly one active manager. (indent_status IN (2,3): submitted / smart-route.)
SELECT i.indent_id, i.indent_no, 'RM stage' AS stage, i.indent_emp AS raiser_no,
       (SELECT COUNT(*) FROM tbl_map_emp_reporting r
         WHERE r.report_sub = i.indent_emp AND r.report_status = 1) AS active_managers_of_subject
  FROM tbl_indent_master i
 WHERE i.indent_status = 2 AND i.indent_approved_status = 1
   AND (SELECT COUNT(*) FROM tbl_map_emp_reporting r
         WHERE r.report_sub = i.indent_emp AND r.report_status = 1) <> 1
UNION ALL
SELECT i.indent_id, i.indent_no, 'HOD stage', i.indent_approvedby,
       (SELECT COUNT(*) FROM tbl_map_emp_reporting r
         WHERE r.report_sub = i.indent_approvedby AND r.report_status = 1)
  FROM tbl_indent_master i
 WHERE i.indent_status IN (2, 3) AND i.indent_approved_status = 3 AND i.indent_final_status = 1
   AND (i.indent_approvedby IS NULL
        OR (SELECT COUNT(*) FROM tbl_map_emp_reporting r
             WHERE r.report_sub = i.indent_approvedby AND r.report_status = 1) <> 1)
 ORDER BY 3, 1;
