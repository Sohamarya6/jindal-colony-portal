package com.jindal.portal.servlet;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Tiny one-or-more page A4 PDF writer (Helvetica text, lines, filled boxes), enough for the complaint completion report. No library needed. */
final class SimplePdf {
    private static final int W = 595, H = 842, MARGIN = 40;
    private final List<StringBuilder> pages = new ArrayList<>();
    private StringBuilder cur;
    private double y;

    SimplePdf() { newPage(); }

    private void newPage() { cur = new StringBuilder(); pages.add(cur); y = H - MARGIN; }

    /** Moves down; starts a new page when the next block of height h would not fit. */
    void ensure(double h) { if (y - h < MARGIN) newPage(); }
    void gap(double h) { y -= h; }
    double y() { return y; }

    /** Latin-1 text only; anything else is shown as '?' so the file is always valid. */
    private static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char ch : (s == null ? "" : s).toCharArray()) {
            if (ch == '(' || ch == ')' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 32 || ch > 255) b.append(ch == '₹' ? "Rs." : "?");
            else b.append(ch);
        }
        return b.toString();
    }

    void text(double x, String s, int size, boolean bold, double r, double g, double b) {
        cur.append(String.format("BT %.2f %.2f %.2f rg /%s %d Tf %.1f %.1f Td (%s) Tj ET\n", r, g, b, bold ? "F2" : "F1", size, x, y, esc(s)));
    }
    /** Text on the current line, then moves down by the line height. */
    void line(double x, String s, int size, boolean bold) { ensure(size + 6); y -= size + 2; text(x, s, size, bold, 0.1, 0.1, 0.1); y -= 4; }
    void fill(double x, double top, double w, double h, double r, double g, double b) { cur.append(String.format("%.2f %.2f %.2f rg %.1f %.1f %.1f %.1f re f\n", r, g, b, x, top - h, w, h)); }
    void rule(double x1, double x2, double yy) { cur.append(String.format("0.7 0.7 0.7 RG %.1f %.1f m %.1f %.1f l S\n", x1, yy, x2, yy)); }

    /** One table row: cells at the given x offsets; the row is ruled underneath. */
    void row(double[] xs, String[] cells, int size, boolean bold, boolean[] right) {
        ensure(size + 10);
        y -= size + 4;
        for (int i = 0; i < cells.length; i++) {
            String s = cells[i] == null ? "" : cells[i];
            double x = xs[i];
            if (right != null && right[i]) x = xs[i + 1 < xs.length ? i + 1 : xs.length - 1] - 8 - s.length() * size * 0.5;
            text(x, s, size, bold, 0.1, 0.1, 0.1);
        }
        y -= 5;
        rule(MARGIN, W - MARGIN, y);
    }

    static int left() { return MARGIN; }
    static int right() { return W - MARGIN; }

    byte[] toBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        int n = pages.size();
        // objects: 1 catalog, 2 pages, 3 F1, 4 F2, then per page: page object + content stream
        write(out, "%PDF-1.4\n");
        offsets.add(out.size()); write(out, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < n; i++) kids.append(5 + i * 2).append(" 0 R ");
        offsets.add(out.size()); write(out, "2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + n + " >>\nendobj\n");
        offsets.add(out.size()); write(out, "3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>\nendobj\n");
        offsets.add(out.size()); write(out, "4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>\nendobj\n");
        for (int i = 0; i < n; i++) {
            byte[] content = pages.get(i).toString().getBytes(StandardCharsets.ISO_8859_1);
            offsets.add(out.size());
            write(out, (5 + i * 2) + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + W + " " + H + "] /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents " + (6 + i * 2) + " 0 R >>\nendobj\n");
            offsets.add(out.size());
            write(out, (6 + i * 2) + " 0 obj\n<< /Length " + content.length + " >>\nstream\n");
            out.write(content, 0, content.length);
            write(out, "\nendstream\nendobj\n");
        }
        int xref = out.size();
        write(out, "xref\n0 " + (offsets.size() + 1) + "\n0000000000 65535 f \n");
        for (int off : offsets) write(out, String.format("%010d 00000 n \n", off));
        write(out, "trailer\n<< /Size " + (offsets.size() + 1) + " /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n");
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, String s) { byte[] b = s.getBytes(StandardCharsets.ISO_8859_1); out.write(b, 0, b.length); }
}
