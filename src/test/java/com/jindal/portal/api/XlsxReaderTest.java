package com.jindal.portal.api;

import static org.junit.Assert.assertEquals;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** The shipped Excel templates must read back with the exact headers the import expects. */
public class XlsxReaderTest {
    private static List<List<String>> read(String file) throws IOException {
        try (FileInputStream in = new FileInputStream("src/main/webapp/WEB-INF/templates/" + file)) { return XlsxReader.read(in); }
    }

    @Test
    public void accommodationTemplateHeaders() throws IOException {
        List<List<String>> t = read("Accommodation_Import_Template.xlsx");
        assertEquals(Arrays.asList("Employee ID", "Employee Code", "Employee Name", "Accommodation Type", "Sub Accommodation", "Tower", "Floor", "Flat Name",
                "Booking Date", "Vacant Date", "Status"), t.get(0));
        // the shipped template is blank: no example row to import by mistake
        for (List<String> row : t.subList(1, t.size())) assertEquals("", String.join("", row));
    }

    @Test
    public void structureTemplateHeaders() throws IOException {
        assertEquals(Arrays.asList("Accommodation Type", "Sub Accommodation", "Tower", "Floor", "Flat Name", "Description", "Rent", "Built-up Area",
                "Year of Construction", "Civil In-charge"), read("Structure_Import_Template.xlsx").get(0));
    }

    @Test
    public void assetsTemplateHeaders() throws IOException {
        List<List<String>> t = read("Assets_Import_Template.xlsx");
        assertEquals(Arrays.asList("Asset Code", "Asset Name", "Description", "Category", "Unit Type", "Flat Name", "Quantity"), t.get(0));
    }
}
