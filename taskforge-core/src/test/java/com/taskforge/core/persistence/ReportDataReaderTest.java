package com.taskforge.core.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class ReportDataReaderTest {

    @Test
    void neutralisesFormulaInjectionPrefixes() {
        assertEquals("'=1+1", ReportDataReader.escape("=1+1"));
        assertEquals("'+1", ReportDataReader.escape("+1"));
        assertEquals("'-1", ReportDataReader.escape("-1"));
        assertEquals("'@SUM(A1)", ReportDataReader.escape("@SUM(A1)"));
        assertEquals("'\tfoo", ReportDataReader.escape("\tfoo"));
        assertEquals("\"'\rfoo\"", ReportDataReader.escape("\rfoo"));
        assertEquals("\"'=SUM(A1,B1)\"", ReportDataReader.escape("=SUM(A1,B1)"));
    }

    @Test
    void escapesCommasQuotesAndNewlines() {
        assertEquals("\"a,b\"", ReportDataReader.escape("a,b"));
        assertEquals("\"a\"\"b\"", ReportDataReader.escape("a\"b"));
        assertEquals("\"line1\nline2\"", ReportDataReader.escape("line1\nline2"));
        assertEquals("\"line1\r\nline2\"", ReportDataReader.escape("line1\r\nline2"));
        assertEquals("plain", ReportDataReader.escape("plain"));
        assertEquals("", ReportDataReader.escape(""));
        assertEquals("", ReportDataReader.escape(null));
    }

    @Test
    void encodesRowsDeterministically() {
        List<String> fields = List.of("a,b", "=cmd", "quote\"here", "line1\nline2");

        String first = ReportDataReader.encodeRow(fields);
        String second = ReportDataReader.encodeRow(fields);

        assertEquals(first, second);
        assertEquals(
                "\"a,b\",'=cmd,\"quote\"\"here\",\"line1\nline2\"\n",
                first);
    }
}
