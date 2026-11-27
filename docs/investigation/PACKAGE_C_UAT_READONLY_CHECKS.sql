-- PACKAGE C: READ-ONLY checks to run on UAT (before AND after deploying). SELECT only; nothing here changes data.
-- Employee numbers only; no names, emails or hashes are returned.

-- C1. Employees whose emp_email CLAIMS to be an email (has '@') but is not name@dotted-domain. The new save-time
--     rule would refuse to CHANGE such a value to another malformed one; existing rows are never rewritten.
SELECT emp_number, emp_status, LENGTH(emp_email) AS email_length
  FROM tbl_emp_master
 WHERE emp_email LIKE '%@%'
   AND emp_email NOT REGEXP '^[^@ ]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+$'
 ORDER BY emp_number;

-- C2. Active Department Heads who ALSO report to someone. The rule is "an HOD is the top of the chain": the
--     reporting validator will refuse to give such a person a manager, and a re-save of the manager is not blocked
--     only because an unchanged manager is skipped. Review these rows.
SELECT r.report_sub AS hod_emp_number, r.report_sup AS their_manager_emp_number
  FROM tbl_map_emp_reporting r
 WHERE r.report_status = 1 AND r.report_sub <> r.report_sup
   AND EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                WHERE er.emp_number = r.report_sub AND er.emp_roles_status = 1 AND rm.role_code = 'Department Head')
 ORDER BY r.report_sub;

-- C3. RMs (they manage active people and are not Department Heads) whose manager is missing, is not a Department
--     Head, or who have two managers. The validator refuses to add people under, or move, such an RM until fixed.
SELECT m.emp_number AS rm_emp_number,
       (SELECT COUNT(*) FROM tbl_map_emp_reporting x WHERE x.report_sub = m.emp_number AND x.report_status = 1) AS active_managers,
       (SELECT COUNT(*) FROM tbl_map_emp_reporting y WHERE y.report_sup = m.emp_number AND y.report_status = 1) AS direct_reports
  FROM tbl_emp_master m
 WHERE m.emp_status = 1
   AND EXISTS (SELECT 1 FROM tbl_map_emp_reporting y WHERE y.report_sup = m.emp_number AND y.report_status = 1 AND y.report_sub <> y.report_sup)
   AND NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
                    WHERE er.emp_number = m.emp_number AND er.emp_roles_status = 1 AND rm.role_code = 'Department Head')
   AND (SELECT COUNT(*) FROM tbl_map_emp_reporting x WHERE x.report_sub = m.emp_number AND x.report_status = 1) <> 1
 ORDER BY m.emp_number;

-- C4. Plant Manager is ghosted: holders and what ELSE they hold. 'only_plant_manager' = no other active role, so
--     they have no access left at all (they keep the role row; nothing was deleted).
SELECT er.emp_number,
       (SELECT COUNT(*) FROM tbl_map_emp_roles o WHERE o.emp_number = er.emp_number AND o.emp_roles_status = 1
           AND o.role_id <> er.role_id) AS other_active_roles,
       (SELECT COUNT(*) FROM tbl_map_emp_roles o WHERE o.emp_number = er.emp_number AND o.emp_roles_status = 1
           AND o.role_id <> er.role_id) = 0 AS only_plant_manager
  FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
  JOIN tbl_emp_master e ON e.emp_number = er.emp_number AND e.emp_status = 1
 WHERE er.emp_roles_status = 1 AND REPLACE(rm.role_code, ' ', '') = 'PlantManager'
 ORDER BY only_plant_manager DESC, er.emp_number;

-- C5. Indents rejected by the OLD code: status 4 with approved_status 4 ("Final Approved"). They are not rewritten;
--     they now display "Rejected" instead of "RM Approved". Cleanup needs a decision per row (RM or HOD reject).
SELECT indent_id, indent_no, indent_status, indent_approved_status, indent_final_status, indent_procurement_status
  FROM tbl_indent_master WHERE indent_status = 4 AND indent_approved_status = 4 ORDER BY indent_id;

-- C6. Reject-state shape after deploy (should be the only shapes): RM reject (4,2,1,1), HOD reject (4,3,2,2),
--     Procurement reject (4,3,4,2). Run after go-live to confirm new rejects use these values.
SELECT indent_status, indent_approved_status, indent_final_status, indent_procurement_status, COUNT(*) AS indents
  FROM tbl_indent_master
 WHERE indent_status = 4 OR indent_approved_status = 2 OR indent_final_status = 2 OR indent_procurement_status = 2
 GROUP BY 1, 2, 3, 4 ORDER BY indents DESC;

-- C7. Indents currently ON HOLD (status 7): hold / resume are ghosted, so nobody can resume these through the app.
SELECT indent_id, indent_no, indent_approved_status, indent_final_status, indent_procurement_status
  FROM tbl_indent_master WHERE indent_status = 7 ORDER BY indent_id;

-- C8. Indents at legacy status 5: the only ones POST /indents/{id}/complete can still act on (5 -> 8).
SELECT COUNT(*) AS indents_at_status_5 FROM tbl_indent_master WHERE indent_status = 5;

-- C9. Stock writers outside SAP. tbl_inventory_balance / tbl_inventory_transaction are the ledger that GRN final
--     approval (addStock) and POST /inventory/adjustment still write; both should be 0 / unchanged in UAT.
SELECT (SELECT COUNT(*) FROM tbl_inventory_balance) AS inventory_balance_rows,
       (SELECT COUNT(*) FROM tbl_inventory_transaction) AS inventory_transaction_rows;

-- C10. Mail traceability AFTER go-live: indent / issue-note mails written since deploy without a document reference
--      (should be 0). Before deploy every row is expected to be unreferenced.
SELECT log_template_code, COUNT(*) AS mails_without_reference
  FROM tbl_email_log
 WHERE (log_template_code LIKE 'INDENT%' OR log_template_code LIKE 'ISSUE_NOTE%')
   AND (log_reference_type IS NULL OR log_reference_id IS NULL)
 GROUP BY log_template_code ORDER BY mails_without_reference DESC;

-- C11. The new Stores template exists after deploy (V62): expect exactly 1 row.
SELECT template_code, template_status FROM tbl_email_template WHERE template_code = 'ISSUE_NOTE_AUTO_TO_STORES';

-- C12. DECISION INPUT for the pending Stores-role fix (item 9): active holders of the misspelled 'IissueConfirm' role
--      and what else each already holds. 'gains_dashboard_grn' = holds none of the roles that already open the
--      dashboard / GRN list, i.e. would gain that access when the spelling is mapped to ISSUECONFIRM.
SELECT er.emp_number,
       NOT EXISTS (SELECT 1 FROM tbl_map_emp_roles o JOIN tbl_roles_master r ON r.role_id = o.role_id
                    WHERE o.emp_number = er.emp_number AND o.emp_roles_status = 1
                      AND r.role_code IN ('Super Admin','Admin','User','Supervisor','Department Head','Procurement',
                                          'FloorIncharge','GoodsIncharge','GRNIncharge','ReceiptConfirm','QualityManager')) AS gains_dashboard_grn
  FROM tbl_map_emp_roles er JOIN tbl_roles_master rm ON rm.role_id = er.role_id
  JOIN tbl_emp_master e ON e.emp_number = er.emp_number AND e.emp_status = 1
 WHERE er.emp_roles_status = 1 AND rm.role_code = 'IissueConfirm'
 ORDER BY gains_dashboard_grn DESC, er.emp_number;
