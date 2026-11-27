package com.nslindia.procurezone.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import com.nslindia.procurezone.indent.Indent;
import com.nslindia.procurezone.indent.IndentRepository;
import com.nslindia.procurezone.issuenote.IssueNote;
import com.nslindia.procurezone.issuenote.IssueNoteRepository;

/**
 * R15: every filter on the Indent Report and the Issue Note Report reaches the database query, for the role-scoped
 * list queries as well as the global ones. One test per filter, run against the real JPQL and entity mappings.
 *
 * Before the fix: the creator-scoped indent query had no department filter (ignored for DEPTHEAD / SUPERVISOR /
 * USER); the issue-note queries had no status filter and no date range at all, and the creator-scoped one had no
 * department filter either.
 */
@DataJpaTest
@AutoConfigureTestDatabase
@TestPropertySource(properties = {
        "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false" })
class ReportFilterTest {

    private static final int ME = 100, REPORT = 101, STRANGER = 102;

    @Autowired
    private IndentRepository indentRepository;
    @Autowired
    private IssueNoteRepository issueNoteRepository;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void data() {
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        for (String t : new String[] { "tbl_indent_master", "tbl_issue_note", "tbl_indent_status", "tbl_emp_master" }) {
            jdbc.update("DELETE FROM " + t);
        }
        for (int s = 1; s <= 4; s++) {
            insert("tbl_indent_status", Map.of("indent_status_id", s, "indent_status_name", "S" + s));
        }
        for (int e : new int[] { ME, REPORT, STRANGER }) {
            insert("tbl_emp_master", Map.of("emp_number", e, "emp_email", "e" + e + "@x.test", "emp_name", "Emp" + e));
        }

        // indents: (id, number, raiser, dept, date, status s)
        indent(1, "IND-1", ME, 1, "2026-11-10T09:00:00", 2);
        indent(2, "IND-2", ME, 2, "2026-11-10T17:30:00", 2);       // late on the 10th: inside toDate = 10th
        indent(3, "IND-3", REPORT, 1, "2026-11-12T09:00:00", 3);
        indent(4, "IND-4", REPORT, 2, "2026-11-20T09:00:00", 2);
        indent(5, "IND-5", STRANGER, 1, "2026-11-10T09:00:00", 2); // outside the caller's scope

        // issue notes: (id, number, creator, dept, date, status)
        note(1, "IN-1", ME, 1, "2026-11-10T09:00:00", 2);
        note(2, "IN-2", ME, 2, "2026-11-10T17:30:00", 3);
        note(3, "IN-3", REPORT, 1, "2026-11-12T09:00:00", 8);
        note(4, "IN-4", REPORT, 2, "2026-11-20T09:00:00", 5);
        note(5, "IN-5", STRANGER, 1, "2026-11-10T09:00:00", 8);   // outside the caller's scope
    }

    // =========================================================== Indent Report

    private List<String> indents(Integer dept, String from, String to, Integer status, String search) {
        return indentRepository.filterIndentsForCreators(List.of(ME, REPORT), search, status, dept, null, null,
                        from == null ? null : LocalDate.parse(from).atStartOfDay(),
                        to == null ? null : LocalDate.parse(to).atTime(23, 59, 59), null, null, null, PageRequest.of(0, 50))
                .map(Indent::getIndentNumber).getContent().stream().sorted().toList();
    }

    @Test
    void indentReport_noFilters_returnsOnlyTheScopedPeople() {
        assertEquals(List.of("IND-1", "IND-2", "IND-3", "IND-4"), indents(null, null, null, null, null));
    }

    @Test
    void indentReport_departmentFilterWorksForScopedRoles() {
        assertEquals(List.of("IND-1", "IND-3"), indents(1, null, null, null, null));
        assertEquals(List.of("IND-2", "IND-4"), indents(2, null, null, null, null));
    }

    @Test
    void indentReport_fromDateIsInclusive() {
        assertEquals(List.of("IND-3", "IND-4"), indents(null, "2026-11-12", null, null, null));
    }

    @Test
    void indentReport_toDateIncludesTheWholeDay() {
        assertEquals(List.of("IND-1", "IND-2"), indents(null, null, "2026-11-10", null, null));
    }

    @Test
    void indentReport_dateRangeAndDepartmentTogether() {
        assertEquals(List.of("IND-1"), indents(1, "2026-11-10", "2026-11-10", null, null));
    }

    @Test
    void indentReport_statusAndSearchFiltersStillWork() {
        assertEquals(List.of("IND-3"), indents(null, null, null, 3, null));
        assertEquals(List.of("IND-4"), indents(null, null, null, null, "ind-4"));
    }

    @Test
    void indentReport_globalQueryAppliesTheSameFilters() {
        List<String> admin = indentRepository.filterIndents(null, null, 1, null, null,
                        LocalDate.parse("2026-11-10").atStartOfDay(), LocalDate.parse("2026-11-10").atTime(23, 59, 59),
                        null, null, null, PageRequest.of(0, 50))
                .map(Indent::getIndentNumber).getContent().stream().sorted().toList();
        assertEquals(List.of("IND-1", "IND-5"), admin);
    }

    // =========================================================== Issue Note Report

    private List<String> notes(Integer dept, String from, String to, Integer status, String search) {
        return issueNoteRepository.filterIssueNotesForCreators(List.of(ME, REPORT), search, null, null, dept, status,
                        from == null ? null : LocalDate.parse(from).atStartOfDay(),
                        to == null ? null : LocalDate.parse(to).atTime(23, 59, 59), PageRequest.of(0, 50))
                .map(IssueNote::getIssueNoteNumber).getContent().stream().sorted().toList();
    }

    @Test
    void issueNoteReport_noFilters_returnsOnlyTheScopedPeople() {
        assertEquals(List.of("IN-1", "IN-2", "IN-3", "IN-4"), notes(null, null, null, null, null));
    }

    @Test
    void issueNoteReport_departmentFilterWorksForScopedRoles() {
        assertEquals(List.of("IN-1", "IN-3"), notes(1, null, null, null, null));
    }

    @Test
    void issueNoteReport_statusFilterReachesTheQuery() {
        assertEquals(List.of("IN-3"), notes(null, null, null, 8, null));
        assertEquals(List.of("IN-4"), notes(null, null, null, 5, null));
        assertEquals(List.of("IN-1"), notes(null, null, null, 2, null));
    }

    @Test
    void issueNoteReport_fromDateIsInclusive() {
        assertEquals(List.of("IN-3", "IN-4"), notes(null, "2026-11-12", null, null, null));
    }

    @Test
    void issueNoteReport_toDateIncludesTheWholeDay() {
        assertEquals(List.of("IN-1", "IN-2"), notes(null, null, "2026-11-10", null, null));
    }

    @Test
    void issueNoteReport_allFiltersTogether() {
        assertEquals(List.of("IN-3"), notes(1, "2026-11-11", "2026-11-15", 8, "in-3"));
        assertTrue(notes(1, "2026-11-11", "2026-11-15", 5, null).isEmpty());
    }

    @Test
    void issueNoteReport_globalQueryAppliesTheSameFilters() {
        List<String> admin = issueNoteRepository.filterIssueNotes(null, null, null, 1, 8,
                        LocalDate.parse("2026-11-01").atStartOfDay(), LocalDate.parse("2026-11-30").atTime(23, 59, 59),
                        PageRequest.of(0, 50))
                .map(IssueNote::getIssueNoteNumber).getContent().stream().sorted().toList();
        assertEquals(List.of("IN-3", "IN-5"), admin);
    }

    // =========================================================== helpers

    private void indent(int id, String number, int raiser, int dept, String date, int status) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("indent_id", id);
        v.put("indent_no", number);
        v.put("indent_date", Timestamp.valueOf(LocalDateTime.parse(date)));
        v.put("indent_dept", dept);
        v.put("indent_emp", raiser);
        v.put("indent_createdby", raiser);
        v.put("indent_status", status);
        v.put("indent_approved_status", 1);
        v.put("indent_final_status", 1);
        v.put("indent_procurement_status", 1);
        insert("tbl_indent_master", v);
    }

    private void note(int id, String number, int creator, int dept, String date, int status) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("issue_note_id", id);
        v.put("issue_note_no", number);
        v.put("issue_note_date", Timestamp.valueOf(LocalDateTime.parse(date)));
        v.put("issue_note_dept", dept);
        v.put("issue_note_createdby", creator);
        v.put("issue_note_status", status);
        v.put("issue_note_lmd", "2026-11-01 10:00:00");
        v.put("issue_note_lmu", creator);
        insert("tbl_issue_note", v);
    }

    /**
     * Inserts one row: the given values, plus a harmless default for every other NOT NULL column (read from the
     * schema Hibernate built), so the tests state only what they care about.
     */
    private void insert(String table, Map<String, Object> values) {
        List<Map<String, Object>> cols = jdbc.queryForList(
                "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = ?",
                table.toUpperCase());
        List<String> names = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (Map<String, Object> c : cols) {
            String name = ((String) c.get("COLUMN_NAME")).toLowerCase();
            Object given = values.get(name);
            if (given != null) {
                names.add(name);
                args.add(given);
            } else if ("NO".equals(c.get("IS_NULLABLE"))) {
                names.add(name);
                args.add(defaultFor((String) c.get("DATA_TYPE")));
            }
        }
        String sql = "INSERT INTO " + table + " (" + String.join(",", names) + ") VALUES ("
                + "?,".repeat(names.size() - 1) + "?)";
        jdbc.update(sql, args.toArray());
    }

    private static Object defaultFor(String dataType) {
        String t = dataType.toUpperCase();
        if (t.contains("CHAR") || t.contains("CLOB") || t.contains("TEXT")) return "x";
        if (t.equals("DATE")) return java.sql.Date.valueOf(LocalDate.of(2026, 11, 1));
        if (t.startsWith("TIMESTAMP")) return Timestamp.valueOf(LocalDateTime.of(2026, 11, 1, 10, 0));
        if (t.equals("BOOLEAN")) return Boolean.FALSE;
        return 0;
    }
}
