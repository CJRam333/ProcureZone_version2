package com.nslindia.procurezone.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.nslindia.procurezone.indent.IndentController;
import com.nslindia.procurezone.indent.IndentFormMetaService;
import com.nslindia.procurezone.indent.IndentService;
import com.nslindia.procurezone.indent.dto.IndentListResponse;
import com.nslindia.procurezone.issuenote.IssueNoteController;
import com.nslindia.procurezone.issuenote.IssueNoteService;
import com.nslindia.procurezone.issuenote.dto.IssueNoteSummaryResponse;
import com.nslindia.procurezone.masterdata.Department;
import com.nslindia.procurezone.masterdata.repository.DepartmentRepository;

/**
 * R16: the Indent Report and Issue Note Report download exactly the filtered result. The export endpoints pass every
 * report filter to the same role-scoped service call as the list, produce UTF-8-with-BOM CSV or a real .xlsx, and
 * the Issue Note file shows department names rather than ids.
 */
class ReportExportTest {

    IssueNoteService issueNoteService = mock(IssueNoteService.class);
    DepartmentRepository departmentRepository = mock(DepartmentRepository.class);
    IndentService indentService = mock(IndentService.class);
    MockMvc notes;
    MockMvc indents;

    @BeforeEach
    void setUp() {
        notes = MockMvcBuilders.standaloneSetup(
                new IssueNoteController(issueNoteService, mock(IndentFormMetaService.class), departmentRepository)).build();

        Department d = mock(Department.class);
        when(d.getId()).thenReturn(7);
        when(d.getName()).thenReturn("Quality Assurance");
        when(departmentRepository.findAllById(any())).thenReturn(List.of(d));

        IssueNoteSummaryResponse a = new IssueNoteSummaryResponse(1, "IN-1", LocalDateTime.of(2026, 11, 10, 9, 0), 7,
                "Ravi, \"R\"", 100, "Emp", 8, "Goods Issued", 3, 1, new BigDecimal("12.50"), 2, null, List.of());
        IssueNoteSummaryResponse b = new IssueNoteSummaryResponse(2, "IN-2", LocalDateTime.of(2026, 11, 11, 9, 0), 99,
                "Sita", 100, "Emp", 8, "Goods Issued", 3, 1, null, 1, null, List.of());
        when(issueNoteService.exportAll(any(), any(), any(), any(), any(), any(), any())).thenReturn(List.of(a, b));
    }

    @Test
    void issueNoteCsv_isUtf8WithBom_andShowsDepartmentNames() throws Exception {
        MvcResult r = notes.perform(get("/api/v1/issue-notes/export").param("format", "csv")).andReturn();
        byte[] body = r.getResponse().getContentAsByteArray();
        assertEquals((byte) 0xEF, body[0]);
        assertEquals((byte) 0xBB, body[1]);
        assertEquals((byte) 0xBF, body[2]);
        String text = new String(body, 3, body.length - 3, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("Issue Note No.,Date,Department,"), text);
        assertTrue(text.contains("\"Quality Assurance\""), "department name, not id: " + text);
        assertTrue(text.contains("\"Department 99\""), "an unresolved department is named in words: " + text);
        assertTrue(text.contains("\"Ravi, \"\"R\"\"\""), "commas and quotes are escaped: " + text);
        assertTrue(r.getResponse().getContentType().startsWith("text/csv"));
        assertTrue(r.getResponse().getHeader("Content-Disposition").contains(".csv"));
    }

    @Test
    void issueNoteXlsx_isARealWorkbookWithDepartmentNames() throws Exception {
        MvcResult r = notes.perform(get("/api/v1/issue-notes/export").param("format", "xlsx")).andReturn();
        assertTrue(r.getResponse().getContentType().contains("spreadsheetml"));
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(r.getResponse().getContentAsByteArray()))) {
            Sheet s = wb.getSheetAt(0);
            assertEquals("Department", s.getRow(0).getCell(2).getStringCellValue());
            assertEquals("Quality Assurance", s.getRow(1).getCell(2).getStringCellValue());
            assertEquals(3, s.getPhysicalNumberOfRows(), "header + the two filtered rows");
        }
    }

    @Test
    void issueNoteExport_passesEveryReportFilterToTheSameScopedService() throws Exception {
        notes.perform(get("/api/v1/issue-notes/export")
                .param("format", "csv").param("status", "8").param("departmentId", "7")
                .param("fromDate", "2026-11-01").param("toDate", "2026-11-30")).andReturn();
        verify(issueNoteService).exportAll(isNull(), isNull(), isNull(), eq(7), eq(8),
                eq(LocalDate.of(2026, 11, 1)), eq(LocalDate.of(2026, 11, 30)));
    }

    @Test
    void issueNoteList_passesTheSameFilters() throws Exception {
        when(issueNoteService.getAll(eq(0), eq(20), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
        notes.perform(get("/api/v1/issue-notes").param("status", "5").param("departmentId", "7")
                .param("fromDate", "2026-11-01").param("toDate", "2026-11-30")).andReturn();
        verify(issueNoteService).getAll(eq(0), eq(20), isNull(), isNull(), isNull(), eq(7), eq(5),
                eq(LocalDate.of(2026, 11, 1)), eq(LocalDate.of(2026, 11, 30)));
    }

    @Test
    void indentCsv_isUtf8WithBom_andUsesTheFilteredScopedRows() throws Exception {
        indents = MockMvcBuilders.standaloneSetup(newIndentController()).build();
        IndentListResponse row = mock(IndentListResponse.class);
        when(row.indentNumber()).thenReturn("IND-1");
        when(row.indentDate()).thenReturn(LocalDateTime.of(2026, 11, 10, 9, 0));
        when(row.departmentName()).thenReturn("Quality Assurance");
        when(row.displayStatus()).thenReturn("Pending RM Approval");
        when(indentService.exportIndents(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(row));

        MvcResult r = indents.perform(get("/api/v1/indents/export").param("format", "csv")
                .param("departmentId", "7").param("fromDate", "2026-11-01").param("toDate", "2026-11-30")).andReturn();
        byte[] body = r.getResponse().getContentAsByteArray();
        assertEquals((byte) 0xEF, body[0]);
        String text = new String(body, 3, body.length - 3, StandardCharsets.UTF_8);
        assertTrue(text.contains("\"IND-1\""), text);
        verify(indentService).exportIndents(isNull(), isNull(), eq(7), isNull(), isNull(),
                eq(LocalDate.of(2026, 11, 1).atStartOfDay()), eq(LocalDate.of(2026, 11, 30).atTime(23, 59, 59)),
                isNull(), isNull(), isNull());
    }

    private IndentController newIndentController() {
        // IndentController's constructor takes only the service in this project; reflection keeps the test
        // independent of any other collaborator that might be added later.
        try {
            var ctor = IndentController.class.getDeclaredConstructors()[0];
            Object[] args = new Object[ctor.getParameterCount()];
            for (int i = 0; i < args.length; i++) {
                Class<?> t = ctor.getParameterTypes()[i];
                args[i] = t.isAssignableFrom(IndentService.class) ? indentService : mock(t);
            }
            return (IndentController) ctor.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
