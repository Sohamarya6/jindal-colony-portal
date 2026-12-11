package com.jindal.portal.servlet;

import com.jindal.portal.api.ApiServlet;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * News / notices ({@code news}). Every signed-in user reads active notices; Super Admin
 * can publish, edit and archive (soft delete via is_deleted = 1). Legacy descriptions
 * contain HTML, which is converted to plain text server-side before it reaches the browser.
 */
@WebServlet(name = "NewsServlet", urlPatterns = {"/api/news", "/api/news/*"})
public class NewsServlet extends ApiServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            List<Object> params = new ArrayList<>();
            String where = " FROM news WHERE COALESCE(is_deleted, 0) = 0";
            String q = param(request, "q");
            if (!q.isEmpty()) { where += " AND (news_title LIKE ? OR news_desc LIKE ?)"; params.add(like(q)); params.add(like(q)); }
            int total = count(c, "SELECT COUNT(*)" + where, params);
            int page = page(request), size = pageSize(request);
            params.add(size);
            params.add((page - 1) * size);
            List<Map<String, Object>> rows = rows(c, "SELECT news_pk_id AS id, news_title AS title, news_desc AS description, news_link AS link, "
                    + "news_post_date AS postedDate, news_publish_date AS publishDate, news_priority AS priority" + where
                    + " ORDER BY news_pk_id DESC LIMIT ? OFFSET ?", params);
            for (Map<String, Object> row : rows) row.put("description", plain((String) row.get("description")));
            Map<String, Object> out = paged(rows, total, page, size, "all");
            out.put("canManage", p.isAdmin());
            return out;
        });
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        respond(request, response, (c, p) -> {
            if (!p.isAdmin()) throw fail(403, "Super Admin access is required to manage news.");
            String action = param(request, "action");
            if ("archive".equals(action)) {
                if (update(c, "UPDATE news SET is_deleted = 1 WHERE news_pk_id = ? AND COALESCE(is_deleted, 0) = 0", intParam(request, "id", 0)) != 1) throw fail(404, "Notice was not found.");
                return map("success", true);
            }
            String title = text(request, "title", "Title", 255, true);
            String description = text(request, "description", "Description", 5000, true);
            String link = text(request, "link", "Link", 255, false);
            if (link != null && !link.matches("^https?://\\S+$")) throw fail(400, "The link must start with http:// or https://");
            String publishDate = param(request, "publishDate");
            if (!publishDate.isEmpty() && !publishDate.matches("\\d{4}-\\d{2}-\\d{2}")) throw fail(400, "Enter a valid publish date.");
            String publish = publishDate.isEmpty() ? null : publishDate.substring(8, 10) + "-" + publishDate.substring(5, 7) + "-" + publishDate.substring(0, 4);
            if ("edit".equals(action)) {
                if (update(c, "UPDATE news SET news_title = ?, news_desc = ?, news_link = ?, news_publish_date = ? WHERE news_pk_id = ? AND COALESCE(is_deleted, 0) = 0",
                        title, description, link, publish, intParam(request, "id", 0)) != 1) throw fail(404, "Notice was not found.");
                return map("success", true);
            }
            if (!"add".equals(action)) throw fail(400, "Unsupported action.");
            String posted = new SimpleDateFormat("dd-MM-yyyy").format(new Date());
            int id = insert(c, "INSERT INTO news (is_deleted, news_desc, news_link, news_post_date, news_publish_date, news_title) VALUES (0,?,?,?,?,?)",
                    description, link, posted, publish, title);
            return map("success", true, "id", id);
        });
    }

    /** Strips legacy HTML markup and decodes the handful of entities used by the old editor. */
    static String plain(String html) {
        if (html == null) return null;
        String text = html.replaceAll("(?is)<(script|style|title|head)[^>]*>.*?</\\1>", " ")
                .replaceAll("(?i)<br\\s*/?>|</p>|</div>|</li>", "\n")
                .replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ").replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
        return text.replaceAll("[ \\t]+", " ").replaceAll("\\s*\\n\\s*", "\n").trim();
    }
}
