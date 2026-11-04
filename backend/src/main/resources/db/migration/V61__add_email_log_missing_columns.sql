-- =====================================================
-- Migration   : V61__add_email_log_missing_columns
-- Description : Add the two tbl_email_log columns the EmailLog entity has always mapped but that
--               NO migration ever created: log_template_code and log_triggered_by.
--
-- Why: EmailService writes the PENDING audit row BEFORE sending. Hibernate's INSERT lists every
-- mapped column, so on a V20/V21-built table it failed with "Unknown column 'log_template_code'"
-- (V49 fixed only the first missing column, log_created_date). The send was never reached, so
-- EVERY workflow email silently did nothing. Datatypes match the entity / generated INSERT:
--   log_template_code  -> @Column(length = 50)  String  -> VARCHAR(50)  NULL
--   log_triggered_by   -> @Column (no length)   String  -> VARCHAR(255) NULL  (Hibernate default)
--
-- Idempotent (safe if a column was already hot-fixed by hand on some environment). Unlike V38 this
-- deliberately has NO "CONTINUE HANDLER FOR SQLEXCEPTION": a real DDL failure must fail the
-- migration loudly instead of silently leaving the table broken (which is how this bug hid).
-- =====================================================

DROP PROCEDURE IF EXISTS AddEmailLogTemplateCodeColumn;
DELIMITER //
CREATE PROCEDURE AddEmailLogTemplateCodeColumn()
BEGIN
    IF NOT EXISTS(SELECT 1 FROM information_schema.COLUMNS
                  WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'tbl_email_log'
                  AND COLUMN_NAME = 'log_template_code') THEN
        ALTER TABLE `tbl_email_log` ADD COLUMN `log_template_code` VARCHAR(50) NULL;
    END IF;
END //
DELIMITER ;
CALL AddEmailLogTemplateCodeColumn();
DROP PROCEDURE AddEmailLogTemplateCodeColumn;

DROP PROCEDURE IF EXISTS AddEmailLogTriggeredByColumn;
DELIMITER //
CREATE PROCEDURE AddEmailLogTriggeredByColumn()
BEGIN
    IF NOT EXISTS(SELECT 1 FROM information_schema.COLUMNS
                  WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'tbl_email_log'
                  AND COLUMN_NAME = 'log_triggered_by') THEN
        ALTER TABLE `tbl_email_log` ADD COLUMN `log_triggered_by` VARCHAR(255) NULL;
    END IF;
END //
DELIMITER ;
CALL AddEmailLogTriggeredByColumn();
DROP PROCEDURE AddEmailLogTriggeredByColumn;
