package com.batteryx;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ExporterTest {
    @Test
    public void decimalsAreWrittenInFull() {
        assertEquals("1234.5678", Exporter.number(1234.5678)); // Cursor.getString gives "1234.57"
        assertEquals("0.0", Exporter.number(-0.0));
        assertEquals("1.0E-5", Exporter.number(0.00001));
        double sum = 0.1 + 0.2;
        assertEquals(sum, Double.parseDouble(Exporter.number(sum)), 0); // reads back as the same double
    }

    @Test
    public void csvQuotesCarriageReturn() {
        assertEquals("plain", Exporter.csv("plain"));
        assertEquals("\"a\rb\"", Exporter.csv("a\rb"));
        assertEquals("\"a\"\"b\"", Exporter.csv("a\"b"));
    }
}
