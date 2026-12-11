package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.api.Scope;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * Secure view/download of documents already attached to requests
 * ({@code request_documents}, {@code complaint_documents}, {@code shift_req_documents}).
 * The caller must be able to see the parent request under the normal role scope.
 * Files are read from the optional {@code documents.basePath} setting in db.properties;
 * when that is not configured, document names are listed but downloads report the blocker.
 */
@WebServlet(name = "DocumentServlet", urlPatterns = "/api/documents/*")
public class DocumentServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    private static final class Kind {
        final String docTable, docPk, parentFk, parentTable, parentPk, hodColumn; final boolean complaint;
        Kind(String docTable, String docPk, String parentFk, String parentTable, String parentPk, String hodColumn, boolean complaint) {
            this.docTable = docTable; this.docPk = docPk; this.parentFk = parentFk; this.parentTable = parentTable;
            this.parentPk = parentPk; this.hodColumn = hodColumn; this.complaint = complaint;
        }
    }

    private static Kind kind(String type) {
        switch (type) {
            case "accommodation": return new Kind("request_documents", "req_doc_pk_id", "request_fk_id", "accom_request", "accom_req_pk_id", "hod_name", false);
            case "complaint": return new Kind("complaint_documents", "comp_doc_pk_id", "complaint_fk_id", "complaint", "complaint_pk_id", null, true);
            case "shift": return new Kind("shift_req_documents", "shift_req_doc_pk_id", "shift_request_fk_id", "shift_request", "shift_req_pk_id", "hod_name", false);
            default: return null;
        }
    }

    /** Document metadata for a parent request (caller has already authorized the parent). */
    static List<Map<String, Object>> list(Connection c, String type, int parentId) throws SQLException {
        Kind k = kind(type);
        List<Map<String, Object>> docs = rows(c, "SELECT " + k.docPk + " AS id, doc_name AS name, doc_path AS path FROM " + k.docTable
                + " WHERE " + k.parentFk + " = ? AND doc_path IS NOT NULL AND doc_path <> '' ORDER BY " + k.docPk, parentId);
        for (Map<String, Object> doc : docs) {
            Object path = doc.remove("path");
            if (doc.get("name") == null && path != null) doc.put("name", Paths.get(String.valueOf(path)).getFileName().toString());
            doc.put("url", "api/documents/" + type + "/" + doc.get("id"));
        }
        return docs;
    }

    /** True when the principal may see the parent record under any of their scopes. */
    static boolean visible(Connection c, Principal p, String type, int parentId) throws SQLException {
        Kind k = kind(type);
        if (k == null) return false;
        for (String view : Scope.views(p, k.complaint)) {
            Scope scope = Scope.resolve(p, view, "a", k.hodColumn, k.complaint);
            List<Object> params = new ArrayList<>(scope.params);
            params.add(0, parentId);
            if (count(c, "SELECT COUNT(*) FROM " + k.parentTable + " a WHERE a." + k.parentPk + " = ? AND a.isDeleted = 0" + scope.sql, params) > 0) return true;
        }
        return false;
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String[] parts = request.getPathInfo() == null ? new String[0] : request.getPathInfo().split("/");
        if (parts.length != 3 || kind(parts[1]) == null || !parts[2].matches("\\d{1,10}")) {
            error(response, 404, "Unknown document.");
            return;
        }
        String type = parts[1];
        int docId = Integer.parseInt(parts[2]);
        Kind k = kind(type);
        Path[] file = new Path[1];
        String[] name = new String[1];
        respond(request, response, (c, p) -> {
            Map<String, Object> doc = one(c, "SELECT " + k.parentFk + " AS parent, doc_name AS name, doc_path AS path FROM " + k.docTable + " WHERE " + k.docPk + " = ?", docId);
            if (doc == null || doc.get("parent") == null || !visible(c, p, type, ((Number) doc.get("parent")).intValue())) {
                throw fail(404, "Document was not found or is outside your access scope.");
            }
            String base = databaseConfig.property("documents.basePath");
            if (base == null) throw fail(503, "Document storage is not configured on this server (documents.basePath).");
            Path root = Paths.get(base).toAbsolutePath().normalize();
            Path target = root.resolve(String.valueOf(doc.get("path")).replace('\\', '/').replaceAll("^/+", "")).normalize();
            if (!target.startsWith(root) || !Files.isRegularFile(target)) throw fail(404, "The stored file is not present on this server.");
            file[0] = target;
            name[0] = doc.get("name") == null ? target.getFileName().toString() : String.valueOf(doc.get("name"));
            return null;
        });
        if (file[0] == null || response.isCommitted() && response.getStatus() != 200) return;
        if (response.getStatus() != 200) return;
        String mime = request.getServletContext().getMimeType(name[0]);
        boolean inline = mime != null && (mime.startsWith("image/") || mime.equals("application/pdf"));
        response.resetBuffer();
        response.setContentType(mime == null ? "application/octet-stream" : mime);
        response.setHeader("Content-Disposition", (inline ? "inline" : "attachment") + "; filename=\"" + name[0].replaceAll("[^A-Za-z0-9._ -]", "_") + "\"");
        response.setContentLengthLong(Files.size(file[0]));
        try (InputStream in = Files.newInputStream(file[0]); OutputStream out = response.getOutputStream()) {
            in.transferTo(out);
        }
    }
}
