package com.jindal.portal.api;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Reads the first worksheet of an .xlsx file as rows of text, with the JDK only (zip + StAX).
 * Cell text comes back exactly as stored: a date typed as a number arrives as its Excel serial (the caller converts it).
 * shortcut: first sheet only, no formulas evaluated (cached value is read), 5 MB / 20,000 rows cap; use Apache POI if more is ever needed.
 */
public final class XlsxReader {
    private static final int MAX_ROWS = 20000, MAX_COLS = 60;
    private XlsxReader() { }

    public static List<List<String>> read(InputStream in) throws IOException {
        byte[] sheet = null, strings = null;
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String n = e.getName();
                if (n.equals("xl/worksheets/sheet1.xml")) sheet = zip.readNBytes(20 * 1024 * 1024);
                else if (n.equals("xl/sharedStrings.xml")) strings = zip.readNBytes(20 * 1024 * 1024);
            }
        }
        if (sheet == null) throw new IOException("Not an .xlsx workbook (no first worksheet).");
        try {
            List<String> shared = strings == null ? new ArrayList<>() : sharedStrings(strings);
            return rows(sheet, shared);
        } catch (XMLStreamException e) {
            throw new IOException("The workbook could not be read: " + e.getMessage(), e);
        }
    }

    private static XMLStreamReader open(byte[] xml) throws XMLStreamException {
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);                 // no external entities
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return f.createXMLStreamReader(new ByteArrayInputStream(xml));
    }

    private static List<String> sharedStrings(byte[] xml) throws XMLStreamException {
        List<String> out = new ArrayList<>();
        XMLStreamReader r = open(xml);
        StringBuilder cur = null;
        boolean inT = false;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String n = r.getLocalName();
                if (n.equals("si")) cur = new StringBuilder();
                else if (n.equals("t") && cur != null) inT = true;
            } else if (ev == XMLStreamConstants.CHARACTERS && inT) cur.append(r.getText());
            else if (ev == XMLStreamConstants.END_ELEMENT) {
                String n = r.getLocalName();
                if (n.equals("t")) inT = false;
                else if (n.equals("si")) { out.add(cur.toString()); cur = null; }
            }
        }
        return out;
    }

    private static List<List<String>> rows(byte[] xml, List<String> shared) throws XMLStreamException, IOException {
        List<List<String>> out = new ArrayList<>();
        XMLStreamReader r = open(xml);
        List<String> row = null;
        String type = "", ref = "";
        StringBuilder val = null;
        boolean inV = false;
        while (r.hasNext()) {
            int ev = r.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                String n = r.getLocalName();
                if (n.equals("row")) {
                    if (out.size() >= MAX_ROWS) throw new IOException("The sheet has more than " + MAX_ROWS + " rows.");
                    row = new ArrayList<>();
                } else if (n.equals("c")) {
                    type = r.getAttributeValue(null, "t") == null ? "" : r.getAttributeValue(null, "t");
                    ref = r.getAttributeValue(null, "r") == null ? "" : r.getAttributeValue(null, "r");
                    val = new StringBuilder();
                } else if ((n.equals("v") || n.equals("t")) && val != null) inV = true;
            } else if (ev == XMLStreamConstants.CHARACTERS && inV) val.append(r.getText());
            else if (ev == XMLStreamConstants.END_ELEMENT) {
                String n = r.getLocalName();
                if (n.equals("v") || n.equals("t")) inV = false;
                else if (n.equals("c") && row != null) {
                    int col = column(ref, row.size());
                    if (col >= MAX_COLS) throw new IOException("The sheet has more than " + MAX_COLS + " columns.");
                    while (row.size() < col) row.add("");
                    String s = val.toString();
                    if (type.equals("s")) { int i = s.isEmpty() ? -1 : Integer.parseInt(s.trim()); s = i >= 0 && i < shared.size() ? shared.get(i) : ""; }
                    else if (type.equals("b")) s = "1".equals(s.trim()) ? "TRUE" : "FALSE";
                    row.add(s.trim());
                    val = null;
                } else if (n.equals("row")) { out.add(row); row = null; }
            }
        }
        return out;
    }

    /** "C5" -> 2; falls back to the next free column when a cell has no reference. */
    private static int column(String ref, int next) {
        int n = 0, i = 0;
        for (; i < ref.length() && Character.isLetter(ref.charAt(i)); i++) n = n * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
        return i == 0 ? next : n - 1;
    }
}
