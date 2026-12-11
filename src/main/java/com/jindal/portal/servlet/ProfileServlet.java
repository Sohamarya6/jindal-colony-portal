package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import com.jindal.portal.security.Principal;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import javax.servlet.ServletException;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.Part;

/**
 * Self-service profile (every signed-in employee, only their own row).
 * <ul>
 *   <li>{@code POST /api/profile} (multipart): {@code mobile}, {@code email}, optional {@code photo}. Name, employee code and
 *       designation are admin-only and are never read here. A blank field leaves the stored value unchanged.</li>
 *   <li>{@code GET /api/profile/photo}: the caller's own photo.</li>
 * </ul>
 * The photo is a JPG or PNG of at most 2 MB (type taken from the file's first bytes, not from its name or declared type). It is
 * stored under {@code documents.basePath/YYYYMM/} (the original application's layout) and only the relative path goes into {@code user.image_path}, the column the
 * original application maps for the user image.
 */
@WebServlet(name = "ProfileServlet", urlPatterns = {"/api/profile", "/api/profile/*"})
@MultipartConfig(maxFileSize = 2 * 1024 * 1024, maxRequestSize = 3 * 1024 * 1024, fileSizeThreshold = 256 * 1024)
public class ProfileServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;
    static final int MAX_PHOTO = 2 * 1024 * 1024;

    /** "jpg" or "png" from the first bytes of the file (never from its name or declared type), else null. */
    static String imageExt(byte[] b) {
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "jpg";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
        return null;
    }

    /** The stored photo file of a profile, or null when no base path is configured, nothing is stored, or the file is not on this server. */
    static Path photoFile(com.jindal.portal.security.DatabaseConfig config, Object imagePath) {
        String base = config.property("documents.basePath");
        if (base == null || imagePath == null || String.valueOf(imagePath).trim().isEmpty()) return null;
        Path root = Paths.get(base).toAbsolutePath().normalize();
        Path target = root.resolve(String.valueOf(imagePath).replace('\\', '/').replaceAll("^/+", "")).normalize();
        return target.startsWith(root) && Files.isRegularFile(target) ? target : null;
    }
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            String mobile, email;
            byte[] photo = null;
            try {
                mobile = param(request, "mobile");
                email = param(request, "email");
                Part part = request.getContentType() != null && request.getContentType().toLowerCase().startsWith("multipart/") ? request.getPart("photo") : null;
                if (part != null && part.getSize() > 0) {
                    if (part.getSize() > MAX_PHOTO) throw fail(400, "The photo must be 2 MB or smaller.");
                    try (InputStream in = part.getInputStream()) { photo = in.readNBytes(MAX_PHOTO + 1); }
                    if (photo.length > MAX_PHOTO) throw fail(400, "The photo must be 2 MB or smaller.");
                }
            } catch (IllegalStateException e) {
                throw fail(400, "The photo must be 2 MB or smaller.");
            } catch (ServletException e) {
                throw fail(400, "The profile form could not be read.");
            }
            if (!mobile.isEmpty() && !mobile.matches("[0-9+\\- ]{6,20}")) throw fail(400, "Enter a valid mobile number (digits, +, - and spaces, 6-20 characters).");
            if (!email.isEmpty() && (email.length() > 255 || !email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$"))) throw fail(400, "Enter a valid email address.");
            String ext = null;
            if (photo != null) {
                ext = imageExt(photo);
                if (ext == null) throw fail(400, "The photo must be a JPG or PNG image.");
            }
            if (mobile.isEmpty() && email.isEmpty() && photo == null) throw fail(400, "Nothing to save: enter a mobile number, an email address or choose a photo.");
            if (p.userId() < 1) throw fail(404, "Your employee profile was not found.");

            String relative = null;
            Path target = null;
            if (photo != null) {
                String base = databaseConfig.property("documents.basePath");
                if (base == null) throw fail(503, "Photo storage is not configured on this server (documents.basePath), so the photo cannot be saved. Your other details were not changed.");
                Path root = Paths.get(base).toAbsolutePath().normalize();
                // Same convention as the original application (FileUpload.java): <base>/<YYYYMM>/<file>, the relative path is what the database keeps.
                relative = new java.text.SimpleDateFormat("yyyyMM").format(new java.util.Date()) + "/" + p.employeeCode().replaceAll("[^A-Za-z0-9_-]", "_") + "-" + System.currentTimeMillis() + "." + ext;
                target = root.resolve(relative).normalize();
                if (!target.startsWith(root)) throw fail(400, "Invalid photo path.");
                Files.createDirectories(target.getParent());
                Files.write(target, photo);
            }
            int changed;
            try {
                changed = update(c, "UPDATE user SET mobile = COALESCE(?, mobile), email = COALESCE(?, email), image_path = COALESCE(?, image_path), modify_by = ?, modify_date = NOW() "
                        + "WHERE user_pk_id = ? AND is_deleted = 0", mobile.isEmpty() ? null : mobile, email.isEmpty() ? null : email, relative, p.employeeCode(), p.userId());
            } catch (SQLException e) {
                if (target != null) Files.deleteIfExists(target);
                throw e;
            }
            if (changed != 1) { if (target != null) Files.deleteIfExists(target); throw fail(404, "Your employee profile was not found."); }
            return map("success", true, "photo", relative != null);
        });
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!"/photo".equals(request.getPathInfo())) { error(response, 404, "Unknown profile endpoint."); return; }
        Path[] file = new Path[1];
        respond(request, response, (c, p) -> {
            Map<String, Object> row = one(c, "SELECT image_path AS path FROM user WHERE user_pk_id = ? AND is_deleted = 0", p.userId());
            Path target = row == null ? null : photoFile(databaseConfig, row.get("path"));
            if (target == null) throw fail(404, "No photo.");
            file[0] = target;
            return null;
        });
        if (file[0] == null || response.getStatus() != 200) return;
        String name = file[0].getFileName().toString().toLowerCase();
        response.resetBuffer();
        response.setContentType(name.endsWith(".png") ? "image/png" : "image/jpeg");
        response.setHeader("Cache-Control", "private, max-age=300");
        response.setContentLengthLong(Files.size(file[0]));
        try (InputStream in = Files.newInputStream(file[0]); OutputStream out = response.getOutputStream()) { in.transferTo(out); }
    }
}
