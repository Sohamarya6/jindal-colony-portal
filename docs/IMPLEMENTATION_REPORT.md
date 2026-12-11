# Jindal Colony Management Portal: Implementation Report

**Date:** 3 November 2026
**Project:** `D:\Downloads\jindal-portal 2\jindal-portal` (context path `/jindal-portal`)
**Database:** `cmpdb_anguldb` (live, MySQL 8.0.46)
**Target server:** Apache Tomcat 9.0.123, `C:\Program Files\apache-tomcat-9.0.123`, port 8080

Companion documents: `DATABASE_MAPPING.md` (schema, dictionary, scope rules) · `tests/results-*.md` (API suite) · `tests/browser-results-*.md` (browser check) · `deploy-tomcat9.ps1`.

---

## 1. What was found

| Item | Finding | How it was used |
|---|---|---|
| `jindal-portal 2\jindal-portal` | The running application: old servlets (`DashboardDataServlet`, `ModuleDataServlet`, `AdminDashboardServlet`, …), the **real** `db.properties`, and Mac-era `backups\`. | **Target project.** Backed up, then upgraded in place. |
| `jindal-portal-modernized-src.zip` | Earlier modernization: 18 Java classes, one JSP shell, `core.js`/`pages.js`, self-hosted Font Awesome. Built and tested only on a Mac sandbox against a copy of the dump. Its `db.properties` holds **sandbox** credentials. It contains **no** `deploy-tomcat9.ps1`, only `deploy-tomcat9.sh`. | Starting point. Audited, verified against the live DB, fixed and completed. |
| `cmp-Angul-New` | **Not** build-only, as the brief assumed. It is the original Spring 4/Hibernate application with full source (204 Java files, 41 JSPs, `.git`, `target/cmp.war`). | Business-rule reference: allotment Book/Vacate, `is_allocated` and `user_status` meaning, upload folder, duplicate-request rule. |
| `colony_angul15102026.sql` | 47-table MariaDB dump. | Read only (engine comparison). Not imported. |
| `dashboard_preview.html` | Visual reference. | Design source for every page (navy sidebar, orange active nav, search pill, gradient KPI cards). |
| `drive-download-*.zip` (10 files, about 20 GB) | App Inventor tutorial videos; no portal documents. | Not used. |

**Environment (verified):**

| Component | Location / version |
|---|---|
| JDK | `JAVA_HOME = C:\Program Files\Eclipse Adoptium\jdk-11.0.32.101-hotspot`. `java` on PATH is JDK 27, so the deploy script forces JDK 11. |
| Maven | 3.10.0 at `C:\Program Files\apache-maven-3.10.0` |
| MySQL | Service `MySQL80`, bin folder `C:\Program Files\MySQL\MySQL Server 8.0\bin` |
| Tomcat 9 | Zip install, **not a Windows service**, never started before this work. Ports 8080 (HTTP) and 8005 (shutdown). Under Program Files, so deployment needs an **Administrator** PowerShell. |
| Tomcat 11 | A stopped `Tomcat11` service also exists, and its `conf\server.xml` is missing. It was left alone; starting it would clash with 8080. |

## 2. Architecture

```
Browser ─► AuthorizationFilter (/*)
             • identity = session empCode only; roles reloaded from user_roles/role on EVERY request
             • 401 JSON for /api/*, redirect to login.jsp for pages; 403 for wrong role
             • CSRF: every non-GET /api/* call must send X-Portal-Request: 1
   ├─► LoginServlet  /login  (newest live user row; BCrypt or legacy plain password; session regenerated)
   ├─► portal.jsp    one shell: role-filtered sidebar, page guard (HTTP 403 on forbidden ?page=), core.js + pages.js
   └─► JSON APIs (ApiServlet base: PreparedStatement only, whitelisted sorting, server paging, Scope = all/team/category/mine)
```

The scope rules are in `DATABASE_MAPPING.md` §4. Opening a record outside your scope returns **404**; using a function your role lacks returns **403**.

## 3. Table → module → API

The full map is in `DATABASE_MAPPING.md` §3. The new part is **`AllotmentServlet` (`/api/allotments`)**:
- `GET /placements` lists vacant flats with their complete hierarchy.
- `POST action=book` performs status 5 → 8.
- `POST action=vacate` performs status 8 → 10 (Temporary) or 8 → 11 (Permanent).

## 4. Bugs found in the modernized code and fixed

| # | Bug | Effect before the fix | Fix |
|---|---|---|---|
| 1 | **Current allotment read as `is_allocated = 1`.** The original app uses `0` = in force and `1` = vacated (`DATABASE_MAPPING.md` §1). | Employees with a quarter could not raise complaints or shifting requests. Profile, dashboard, inventory occupant and search showed vacated quarters as current. | Every query changed to `COALESCE(is_allocated,0)=0`: Complaint, Shift, User, Dashboard, Search, Register and Report servlets. The API keeps `allocated=1` meaning "current". |
| 2 | **Active Users counted `user_status = 1`** (deactivated accounts). | The KPI showed 101 instead of 10,328, and Manage User labels were inverted. | `user_status = 0` = Active. KPI and labels fixed; the deviation from the brief is documented. |
| 3 | **Occupancy report ran for minutes** (correlated subqueries per flat on unindexed varchar maps). | `/api/reports/summary` timed out after more than 120 s. | Rewritten with grouped derived tables; now runs in 68 ms in SQL and about 160 ms for the whole endpoint. |
| 4 | **Login picked an arbitrary row** when an `emp_code` is duplicated (138 codes are). It also used separate credential loading, and its BCrypt check threw on `$2b$`/`$2y$` hashes. | A deleted duplicate row could decide the login. | Login now uses the newest live row (same rule as the principal), the shared `DatabaseConfig`, a normalised BCrypt prefix and length limits. Passwords are never modified. |
| 5 | Helpdesk category scope was checked **before** the complaint `UPDATE` but not inside it. | A small check-then-act gap. | The scope is repeated in the `WHERE` of assign, progress and resolve. |
| 6 | The complaint (InnoDB) insert and the `complaintsubcatmap` (MyISAM) insert were assumed to be one transaction. | MyISAM ignores rollback, so an orphan map row was possible. | Explicit compensation: the map row is deleted if the complaint transaction fails. |
| 7 | Engineer fields over 255 characters were silently stored as NULL; `engineer_contact` is varchar(45) but allowed 255. | Silent data loss or SQL errors. | 400 with a clear message; per-column limits and contact validation. |
| 8 | The email update ignored the update count. | False "success". | A 0-row update returns 404. |
| 9 | Duplicate-request rule only blocked statuses 1 and 2. | An employee with a Final Approved or allotted request could open another one. | Statuses 1, 2, 5, 8 and 10 block a new request (the original app blocked anything other than 11). Shifting now requires a current quarter (as in the original) and blocks 1, 2 and 5. |
| 10 | Request modals on phones were 356 px wide. | Not full-screen below 640 px. | The browser's built-in `<dialog>` max-width and margin are overridden. |
| 11 | `DbTestServlet` loaded credentials itself and printed stack traces. | Duplicate configuration path. | Uses `DatabaseConfig`; logs SQLState only. |

Verified correct as delivered, and kept:
- PreparedStatement-only SQL with no injection paths.
- Whitelisted sort columns.
- Status labels joined from `common_constant`.
- `complaint.remark` as the complaint text.
- Priorities 17/18/19.
- `CONVERT(... USING latin1)` joins.
- Display names built from first and last name.
- CSRF header requirement.
- Role reload on every request.
- Document path-traversal guard.

## 5. Files

**Removed** (superseded; the earlier modernization replaced them; deleted from the real project, backup kept):

| Removed file | Reason |
|---|---|
| `DashboardDataServlet`, `DashboardQueueServlet`, `PersonalDashboardServlet`, `AdminDashboardServlet` | Hard-coded and wrong labels (5 "Under Review", 8 "Approved", 11 "Rejected"), raw foreign-key ids, duplicated logic. Replaced by `DashboardServlet`. |
| `ModuleDataServlet` | Generic module dump. Replaced by `RegisterServlet`, `ReportServlet` and `SearchServlet`. |
| `AccommodationRequestDetailsServlet` | Merged into `AccommodationRequestServlet` (scoped detail). |
| `AdminUserEmailServlet` | Merged into `UserServlet` (`update-email`). |
| `assets/portal.js`, `modules.js`, `request-dashboard.js`, `portal.css` | Replaced by `assets/js/core.js`, `pages.js` and `assets/css/portal.css`. |

**Added in this work:**
- `servlet/AllotmentServlet.java`
- `deploy-tomcat9.ps1`
- `tests/api-tests.ps1`
- `tests/browser-check.ps1`
- `DATABASE_MAPPING.md`
- this report

**Changed in this work** (on top of the modernized source):
- Java (`security/` and `servlet/`): `DatabaseConfig` (optional `-Djindal.db.config` override, used only by the test instance), `LoginServlet`, `DbTestServlet`, `AccommodationRequestServlet`, `ShiftRequestServlet`, `ComplaintServlet`, `DashboardServlet`, `UserServlet`, `EngineerServlet`, `RegisterServlet`, `ReportServlet`, `SearchServlet`.
- Web: `portal.jsp`, `login.jsp` (asset versions), `assets/js/pages.js` (Allot-quarter and Vacate modals, Vacated tabs, user status labels), `assets/css/portal.css` (phone modals).

**Carried over from the modernized source** (audited, unchanged): `api/ApiServlet`, `api/Json`, `api/Scope`, `security/Principal`, `security/RoleRepository`, `security/PortalRole`, `filter/AuthorizationFilter`, `DocumentServlet`, `NewsServlet`, `LogoutServlet`, `AdminRoleServlet`, `accessDenied.jsp`, `dashboard.jsp` and `newRequest.jsp` (redirects), `logout.jsp`, `web.xml`, `assets/js/core.js`, `assets/vendor/fontawesome`.

**`db.properties`:** your real credentials were kept unchanged. One commented line was added for `documents.basePath`.

**`pom.xml`:** only change is the removal of the `webResources` block that packaged the preview HTML (sample data) into the WAR. No dependency was changed.

**Not packaged, left as is:** the project-root `WEB-INF\` folder (stale copy) and the `.sql` dumps in the project root.

## 6. Book / Vacate (implemented from the original rules)

| | Rule (source: `AccommodationServiceImpl`, `AccommodationDAOImpl`, `accommodation.jsp`) |
|---|---|
| Who | Super Admin only (403 for everyone else); CSRF header required. No e-mail is sent. |
| Book | The request must be **5 Final Approved**, otherwise 409. The admin picks a vacant flat (`isBooked = 0` and no in-force allotment) with one complete **sub accommodation → tower → floor → flat** path; a mismatched path returns 400. Inserts `accommodation_allotment` with `booked_by` = admin `user_pk_id`, the chosen `booking_date`, the hierarchy ids and `emp_code`; `is_allocated = 0`; `user_fk_id` NULL, as in all 1,468 existing rows. Sets the request's `flat_fk_id` and status **8**, and `flat.isBooked = 1`. For accommodation requests it refuses an employee who already holds a quarter; a shifting request books the new quarter, and the old one is vacated separately, as in the original. |
| Vacate | Temporary → request status **10**; Permanent → status **11**. The allotment gets `is_allocated = 1` and `vacant_date`, and the flat is released (`isBooked = 0`) unless another in-force allotment still exists on it (33 flats have that in existing data). The linked request is found server-side (same employee, status 8, same flat). None found or more than one → 409 and nothing is written. |
| Concurrency | InnoDB transaction holding `SELECT … FOR UPDATE` on the flat or allotment row. The MyISAM request status change is a guarded single statement (`WHERE status = expected`) executed last; if it matches no row, everything rolls back and 409 is returned. If the final commit fails, the request row is reverted explicitly. **Tested:** two simultaneous bookings of one flat produce exactly one 200 and one 409, with exactly one allotment row. |
| UI | "Allot quarter" in Final Approved accommodation and shifting request details (searchable vacant-flat picker plus booking date). "Vacate" on the Allotment register's *Currently allotted* tab (Temporary/Permanent plus date). New "Vacated" tabs. |

## 7. Pages delivered

Every page uses one shell and one design:
- Login (helplines and admin contact kept; no fake password reset)
- Dashboards for Super Admin, HOD, Employee and Helpdesk (live KPIs only; no quarter-count cards)
- Accommodation Requests (status tabs, search, sort, paging, detail modal, HOD and Admin review, Allot quarter, new request)
- Accommodation Allotment (register plus Vacate)
- Manage Accommodation (inventory, occupant, assets, history)
- Manage User (email edit, role assign/revoke)
- Manage Engineer (add, edit, deactivate)
- Helpdesk lookup
- Complaints and New Complaint
- Maintenance / Service (assign, progress, resolve)
- Shifting Requests
- News (publish, edit, archive)
- Reports (live aggregates plus CSV with a date range)
- Asset Details, My Profile, Access denied

Legacy `dashboard.jsp` and `newRequest.jsp` redirect into the portal.

## 8. Testing

**No test record was written to production.** Every write test ran on a disposable copy, `cmpdb_anguldb_test`, rebuilt from the pre-test backup, through a separate Tomcat instance (`.tools\tomcat-test-base`, port 8090) running the **same WAR**. Temporary passwords were set for the four test accounts **in the copy only**.

**API suite `tests/api-tests.ps1`: 312 passed, 0 failed** (`tests/results-20261103-004600.md`, final WAR `2C1963A6…`).

| Area | Result |
|---|---|
| 401 without a session (API JSON / page redirect); wrong password; empty fields; login for 4 roles | Pass |
| Menu per role exactly matches the allowed modules; every allowed page 200; every forbidden `?page=` → **403** (56 page checks) | Pass |
| GET authorization matrix: 17 endpoints × 4 roles (68 checks); POST without CSRF header → 403 | Pass |
| **Every dashboard KPI = SQL COUNT** for Admin (7), HOD (5), Employee (4) and Helpdesk (3), checked before and after the workflows | Pass |
| Paging, sorting (whitelist), search; employee / HOD / helpdesk scoped totals = SQL | Pass |
| Another employee's REQ / CMP → 404; HOD out-of-team → 404; helpdesk unmapped category → 404 / 403 | Pass |
| Accommodation: submit (spoofed emp code ignored, HOD email stored) → duplicate 409 → over-length 400 → Admin before HOD 409 → helpdesk / employee HOD-approve 403 → HOD approve → second approve 409 → Admin final approve → Final Approved; line breaks preserved | Pass |
| **Book**: wrong path 400, bad date 400, wrong status 409, **parallel race: one winner**, re-book 409, DB row values exact, flat booked, profile shows the quarter | Pass |
| Complaint: priority 2 → 400, wrong subcategory → 400, submit (status 7, priority 18, flat from allotment, `complaintsubcatmap` row) → HOD read-only → helpdesk assign (status 9 + `engineer_history`) → progress 24 → Admin resolve (3 / 23 / today / closed_by) → second resolve 409 | Pass |
| Shifting: submit → duplicate 409 → **HOD reject** → Admin approve 409 → employee 403 → resubmit → approve → final → Book new quarter (status 8) | Pass |
| **Vacate**: employee 403, bad status 400, Temporary → 10 + flat released, twice → 409, still blocks a new request, Permanent → 11 (shifting and accommodation) | Pass |
| Users: HOD 403, invalid email 400, update and restore email, assign role → takes effect on the next request in the **same session**, duplicate 409, revoke → access gone, self-revoke Super Admin 409 | Pass |
| News add / edit / archive, javascript: link rejected, HTML stripped; Engineer add / edit / deactivate, contact > 45 rejected | Pass |
| Reports = SQL for a date range; CSV row counts = SQL (Admin, and Helpdesk limited to categories); helpdesk accommodation export 403 | Pass |
| Documents: download bytes match (temporary basePath on the test instance, placeholder file at a real `doc_path`), absent file 404, other employee 404, four traversal / bad paths rejected | Pass |
| Search scope; logout → 401 | Pass |

**Browser `tests/browser-check.ps1` (headless Chrome via DevTools): 88 passed, 0 failed** (`tests/browser-results-20261103-004459.md`).
- Every page for every role at **1440 px and 390 px**, plus login: no JS exceptions, no console errors, no failed requests, **no horizontal overflow at 390 px**.
- Detail modal opens with all sections (Employee information, Accommodation information, Documents, Declaration; complaint sections for helpdesk) and is full-screen on the phone.
- Screenshots are in `tests/screenshots/`.

**Response times** (copy, same data volume): most endpoints are under 250 ms. Slowest: vacant-flat picker 2.2 s; full complaint register (15.8k rows) 1.8 s; asset register 1.0 s.

**Live database unchanged:**
- 48-table row counts before and after are identical (`backups/rowcounts-before-20261102-221051.tsv`).
- No temporary password exists in the live DB.
- Table creation times are unchanged.

## 9. Build and deployment

- `mvn clean package` → **BUILD SUCCESS** (JDK 11). Maven prints one warning that `mysql-connector-java` has been relocated to `mysql-connector-j`; this is harmless and the dependency was left unchanged.
- **WAR:** `target\jindal-portal.war`, SHA-256 **`2C1963A62E22DBE98ADD02165365081ABC4B5E79B2EA5281DA8304ECB0BE8D60`**
- **Backups:**
  - live DB dump `backups\cmpdb_anguldb-20261102-221051.sql` (14.8 MB, complete)
  - project before upgrade `backups\project-before-modernization-20261102-221051.zip`
  - each deploy `backups\deploy-<timestamp>\`
- **`deploy-tomcat9.ps1`** (verified on this PC against a running and a stopped instance):
  1. Checks Tomcat 9, JDK 11 and write access (tells you to run elevated).
  2. Runs `mvn clean package`.
  3. Backs up the current deployment.
  4. Stops Tomcat (service if one exists, otherwise `shutdown.bat`) and waits for the port to free.
  5. Deletes only the WAR, the exploded app and its `work` folder.
  6. Copies the WAR and checks SHA-256.
  7. Starts Tomcat (hidden window, JAVA_HOME = JDK 11).
  8. Polls `login.jsp` for 200.
  9. Reports SEVERE / Exception lines written by this start.
  10. Prints rollback steps.

  Parameters: `-CatalinaHome`, `-CatalinaBase`, `-Port`, `-JavaHome`, `-SkipBuild`, `-WhatIf`.

- **Production deploy (port 8080, live DB):** pending your elevated run; see §12.

## 10. Remaining blockers / decisions

1. **Document files are not on this PC.** The original server stored them under `/mnt/disks/jsplcolony-app/apache-tomcat-9.0.115/UploadFileAngul`. Copy that folder here and set `documents.basePath` in `db.properties`. Until then, documents are listed and a download returns a clear "not present" message. New uploads are not enabled.
2. ~~HODs without email~~ **Resolved in task 2.** The original matched HODs on their login id (`user.user_id`), not their email. With that rule 8 of the 11 live HODs have a team (`DATABASE_MAPPING.md` §4). Three HODs (`10000108`, `011102463`, `0011102463`) have no team members at all.
3. **No reviewer audit columns:** HOD and Admin decisions are not attributed (no reviewer or time columns). A history table would need your approval (schema change).
4. **No verified password-reset flow:** the login page points to admin@jindalcc.com.
5. **MyISAM tables** (`accom_request`, `complaintsubcatmap`, `news`, …): multi-table writes use guarded updates plus compensation instead of true atomic transactions. Converting them to InnoDB would remove this residual risk; it is a schema change left for your decision.
6. **Data quality**, reported and not repaired:
   - 33 flats have more than one in-force allotment.
   - 40 vacant flats lack a complete hierarchy path and cannot be booked.
   - 2 flats are not mapped to any floor.
   - 138 duplicated employee codes.
   - Rows 2446–2449 and table `accom_request_backup_20261030_094149` were created on 30 Oct / 2 Nov outside this work.
7. **`user_status` is not enforced at login.** The original enforcement could not be verified, so deactivated users can still sign in, as before.
8. ~~Old data skipped the HOD stage~~ **Resolved in task 2.** The original Super Admin dropdown offers "Approved By HAC" (5) and "Rejected By HAC" (6) on Pending By HOD (1) rows too, which explains the live data going 1 → 5. The portal now follows the source (§11).
9. **The `Tomcat11` service is misconfigured** (`server.xml` missing). Leave it stopped, or remove it.

## 11. Task 2: admin-raised requests, review actions, Allotment screen (3 November 2026)

Backups: `backups\project-before-task2-20261103-100006.zip`. No live data or schema was changed; all write tests ran on `cmpdb_anguldb_test` through the port-8090 test Tomcat.

### 11.1 What the original source says

| Question | Answer (cmp-Angul-New) |
|---|---|
| The 4 action codes | Option values in `admin-dashboard.jsp` 185–190 (JSP rows), 819 (accommodation, JS), 849 (shifting, JS) and `approver-dashboard.jsp` 108–115, 1205, 1244: **Revised Approval By HOD = 2, Revised Rejection By HOD = 4, Approved By HAC = 5, Rejected By HAC = 6**. All exist in live `common_constant` (labels: Approved By HOD, Rejected By HOD, Final Approved, Reject By Admin). **No INSERT is needed.** |
| Table / column | `PUT /app/update-request/{reqId}/{status}` → `AccomRequestController.updateRequest` → `AccomRequestDAOImpl.updateRequest` writes `accom_request.status`. `/app/update-shift-request/{reqId}/{status}` writes `shift_request.status`. The same options appear on shifting rows, so they are applied to shifting requests too. |
| Allowed from | The dropdown is rendered only on rows with status **1 or 2**, and never on the signed-in user's own request. |
| Who | `HomeController` sends ROLE_SUPERADMIN to `admin-dashboard` (all 4 options) and ROLE_HOD_APPROVER to `approver-dashboard` (only options 2 and 4, rows where `hodName == HOD user.username`). **The HAC actions are Super Admin only.** |
| Server checks in the original | None: the endpoint wrote whatever status it was sent. |
| Admin raising a request for an employee | **No such feature exists.** The request forms (`request-detail.jsp`, `approver-dashboard.jsp`) always use the signed-in user (`newUser`); `request-view.jsp` is read-only. The original form posted `reqBy = newUser.username` (= `user.user_id`), `empCode`, `hodName = newUser.hodEmail` (= `user.hod_emailId`), status 1 set by `AccomRequestServiceImpl.accomRequest`; `user_fk_id` and `first_name` were never set. |
| HOD team key | `uName = user.username` = column **`user_id`**, not `user.email` (`DATABASE_MAPPING.md` §1 #9). |

### 11.2 Decisions taken from the source (no data/schema change)

1. **HOD scope uses `user.user_id`.** Previously `user.email` was used, which left 10 HODs without a team; now 8 of 11 live HODs have one. HOD `10002055` is unchanged (its `user_id` equals its email).
2. **Review rules** (`api/RequestReview.java`, used by both request servlets):

   | Action | Code | From status | Who |
   |---|---:|---|---|
   | Revised Approval By HOD | 2 | 1 | Team HOD or Super Admin |
   | Revised Rejection By HOD | 4 | 1, 2 | Team HOD or Super Admin |
   | Approved By HAC | 5 | 1, 2 | Super Admin only |
   | Rejected By HAC | 6 | 1, 2 | Super Admin only |

   - Your own request → 403. Out of team → 404. Wrong role → 403. Wrong status → 409.
   - One `UPDATE … WHERE status = <current>`; 409 if the row changed meanwhile.
   - The CSRF header is required.
   - The earlier action names (`hod-approve`, `hod-reject`, `final-approve`, `final-reject`) are kept as aliases of the same rules.
3. **Super Admin "Raise request for employee".** New `submit-for` action and `form?employee=CODE`. Values are stored exactly as the original form would for that employee (`DATABASE_MAPPING.md` §8), with the same duplicate rule. Employee submissions now also store `req_by` = login id and leave `user_fk_id` / `first_name` NULL, as the original did. Shifting submissions store `shift_req_by` = login id.
4. **Allotment screen** (new menu item "Allotment Screen", Super Admin only):
   - Searchable cascade Accommodation Type → Sub Accom → Tower → Floor.
   - Flat List: flat (avatar), area, year, Occupied/Vacant from the in-force allotment rule, a warning when `flat.isBooked` disagrees or more than one allotment is in force, and Allocated to "emp_code (Name)".
   - **Allot** on vacant flats: searchable Final Approved accommodation or shifting requests, then the existing `book`.
   - **Vacate** (Temporary 10 / Permanent 11) on occupied flats: the existing `vacate`.

### 11.3 Differences between the original allotment screen and the portal (Book/Vacate logic NOT changed)

| # | Original | Portal (unchanged since task 1) |
|---|---|---|
| 1 | "Requested Users" excluded **every** employee holding an in-force allotment, including shifting requesters. Such a request could only be allotted after the old quarter was vacated. | A Final Approved **shifting** request can be allotted its new quarter while the employee still holds the old one, which is then vacated separately. Accommodation requests still require no in-force allotment. |
| 2 | Vacate updated the request found by employee + status 8, regardless of flat. | Vacate requires employee + status 8 **+ the same flat**; if none or several match, 409 and nothing is written. |
| 3 | No vacancy check, no status guard, no locking. | Flat locked, `isBooked = 0` and no in-force allotment required, request guarded at 5 (one winner in a parallel test). |
| 4 | Occupied/Vacant from `flat.isBooked` only; flats without assets were hidden. | In-force allotment decides, `isBooked` cross-checked with a warning; all flats on the floor are listed. |

To make the portal behave exactly like the original on #1, the Allot list and the `book` rule would need to exclude shifting requesters who hold a quarter. Not changed; tell me if you want it.

### 11.4 Testing (test copy, port 8090, final WAR)

- **API suite `tests/api-tests.ps1`: 401 passed, 0 failed** (`tests/results-20261103-110728.md`). New and changed sections:
  - Super Admin raises REQ for 10002089:
    - Stored values match the original form; spoofed fields are ignored.
    - It appears in HOD 10002055's queue and dashboard and in the Super Admin queue.
    - The employee sees it.
    - Duplicates are blocked.
    - Non-admin → 403.
  - Each of the 4 actions:
    - As employee → 403; as helpdesk → 403; as out-of-team HOD 10001665 → 404; HOD on HAC → 403.
    - From a wrong status → 409; repeat → 409; own request → 403; no CSRF → 403.
    - As HOD (2, then 4 from 2); as Super Admin (2, 5, and 6 from 1).
    - Labels come from `common_constant`.
  - Shifting: the same actions, including row action sets.
  - Allotment screen:
    - Every cascade level equals SQL.
    - 3 floors: Occupied/Vacant, Allocated to and warnings equal SQL.
    - Candidate list equals SQL and is searchable.
    - Allot → request 8 and flat booked; Vacate → 11 and flat free.
  - HOD team checks now use the login-id rule.
- **Browser `tests/browser-check.ps1` (headless Chrome, 1440 px and 390 px): 96 passed, 0 failed** (`tests/browser-results-20261103-110910.md`).
  - All pages including the Allotment Screen, with no console errors and no horizontal overflow.
  - The Action dropdown shows the 4 options to the Super Admin and the 2 HOD options to the HOD on Pending By HOD rows. `tests/seed-hod-pending.ps1` seeds one team request on the test copy first.
  - The allotment cascade loads a floor's flats.
- **WAR:** `target\jindal-portal.war`, SHA-256 **`4CB18EB132989B380ABDDBBBA1F8A65FD69FD655BFBEB4EF5C08FD1A1F62E643`**.

### 11.5 Files (task 2)

- **New:** `api/RequestReview.java`, `tests/seed-hod-pending.ps1`.
- **Changed:**
  - Java: `security/Principal.java` (HOD key = `user_id`), `api/Scope.java`, `servlet/AccommodationRequestServlet.java` (`submit-for`, form for employee, review, original column values), `servlet/ShiftRequestServlet.java` (review, `shift_req_by`), `servlet/AllotmentServlet.java` (hierarchy / flats / candidates), `DashboardServlet`, `UserServlet`, `SearchServlet`.
  - Web: `portal.jsp` (Allotment Screen menu, HOD banner text), `assets/js/core.js` (dropdowns in rows), `assets/js/pages.js` (Action dropdown in rows and modals, raise-for-employee, Allotment Screen), `assets/css/portal.css`.
  - Tests and docs: `tests/api-tests.ps1`, `tests/browser-check.ps1`, `DATABASE_MAPPING.md` (§1 #9–11, §3, §4, §7–9), this report.

## 12. Production deployment checklist (your steps)

1. Open **PowerShell as Administrator**, then:
   `cd "D:\Downloads\jindal-portal 2\jindal-portal"; powershell -ExecutionPolicy Bypass -File .\deploy-tomcat9.ps1 -SkipBuild`
   (`-SkipBuild` deploys exactly the tested WAR; after task 2 that is `4CB18EB1…`, see §11.)
2. Expect `DEPLOYMENT OK`, a matching SHA-256 and `HTTP 200`. Paste the output back.
3. Sign in at `http://localhost:8080/jindal-portal/` as each role and compare the dashboard cards with the expected live values in the deployment notes.

## 13. Brand colours and font (3 November 2026, visual-only change)

**Scope.** Colours and font only. No Java, SQL, API, layout, page or feature changed. Files touched: `assets/css/portal.css` (rewritten colours), `assets/js/pages.js` (class names and 2 inline chart colours), `login.jsp` (2 inline colours moved to classes), cache-busting `?v=` on the three JSPs, new `assets/vendor/poppins/`, and `tests/browser-check.ps1` (`-ShotDir` option and 3 more screenshots). Backup of the old CSS, JS and JSPs: `backups\before-brand-colours-20261103-201613\`.

### 13.1 Palette (official values, unchanged)

| Variable | HEX | Role |
|---|---|---|
| `--saffron` | #F47920 | Main accent: active menu, CTA, key KPI |
| `--white` | #FFFFFF | Panels, cards, top bar |
| `--spring` | #4FB848 | Success, approved, solved |
| `--grey` | #636466 | Body / secondary text, neutral UI |
| `--twilight` | #446183 | Sidebar, primary buttons, links, table headers |
| `--burgundy` | #7C4548 | Rejected, danger, logout, error |
| `--moss` | #8FA35D | Secondary KPI / chart colour |
| `--peach` | #D78E5E | Warning tint, secondary KPI |
| `--oyster` | #9C8C6F | Neutral / inactive |

All colours live in one `:root` block at the top of `portal.css`; every other rule uses the variables only. The same block holds:
- **Darker shades** (brand colour x factor, for text on light backgrounds and gradient ends): `--saffron-dark` #924913, `--twilight-dark` #31465E (sidebar gradient end), `--twilight-deep` #223042 (login art, shadows), `--spring-dark` #31722D, `--burgundy-dark` #613638, `--peach-dark` #764E34, `--oyster-dark` #564D3D, `--ink` #262627 (Grey x 0.38), `--text` #474849 (Grey x 0.72).
- **Tints** (brand colour mixed with white, each with a comment naming its source colour): `--bg` #F4F4F5 (Grey 7%), `--grey-t4/t15/t25/t55`, `--saffron-t10/t15/t25`, `--twilight-t8/t12/t25`, `--spring-t10/t25`, `--burgundy-t8/t25`, `--peach-t15/t30`, `--oyster-t15/t30`.
- **RGB triplets** (`--white-rgb`, `--saffron-rgb`, `--twilight-rgb`, `--shadow-rgb` = Twilight deep) for translucent overlays and shadows.

**Font.** Poppins 400 / 500 / 600 / 700 (latin and latin-ext), from the `@fontsource/poppins` 5.2.5 package, self-hosted in `assets/vendor/poppins/` with its licence (SIL OFL). No CDN. Fallback stack `'Poppins', 'Segoe UI', Arial, sans-serif`. The files were fetched once at build time; the running portal makes no external request. Weight 800 (KPI numbers) became 700 because 800 is not shipped.

### 13.2 UI mapping

| Element | Colour used |
|---|---|
| Sidebar | Twilight, gradient only to Twilight dark (#31465E) |
| Sidebar text / section labels / role line | White at 80% opacity (lower opacity fails 4.5:1) |
| Sidebar active item | Saffron left border, Saffron-dark text and icon on Saffron 15% tint |
| Sidebar count badge | Saffron with Ink text; logout button Burgundy with a faint white outline |
| Avatar | Saffron circle, Ink initial |
| Top bar | White, Grey-15% bottom border; search label pill Twilight / White |
| Page background | #F4F4F5 (Grey 7%) |
| Panels, cards, modals | White, Grey-15% borders |
| Headings, links, tab underline, table-header text | Twilight |
| Primary button | Twilight / White; hover Twilight dark |
| Accent button (Sign in, New request) | Saffron / **Ink** |
| Success / Approve button | Spring Green / **Ink** |
| Danger / Reject / Logout | Burgundy / White (solid; it was an outline button before) |
| Ghost button | White, Grey-25% border, Twilight text |
| Focus ring | Twilight (White inside the sidebar) |
| Toasts | Twilight = success, Burgundy = error, White text and icon |
| News ticker | Twilight pill, Saffron dots |
| Callouts | info Twilight tint, warning Peach tint, error Burgundy tint |

**KPI cards** (solid; chosen by what the card counts, in `kpiColour()` in `pages.js`, so the Super Admin, HOD, Employee and Helpdesk dashboards share one set):

| Card (label contains) | Fill | Text |
|---|---|---|
| Accommodation (pending, awaiting review, my requests) | Saffron | Ink |
| Shifting | Twilight | White |
| Complaints (open / pending) | Burgundy | White |
| Engineer Assigned | Grey | White |
| Approved / Solved | Spring Green | Ink |
| Active Users / Team Members | Moss Green | Ink |
| Engineers / Mapped Categories | Dark Peach | Ink |

**Status badges** (`core.js` `tone()` unchanged; colours in CSS):

| Type | Codes | Badge |
|---|---|---|
| Pending | 1, 7 | Saffron 10% tint, Saffron-dark text |
| In progress | 2, 9 | Twilight 12% tint, Twilight text |
| Approved / Solved / Alloted | 3, 5, 8, 23 | Spring 10% tint, Spring-dark text |
| Rejected | 4, 6, 28 | Burgundy 8% tint, Burgundy text |
| Neutral | 10, 11 | Oyster 15% tint, Oyster-dark text |
| Vacant flat, Vacated allotment, Deactivated user (flags, not request codes) | n/a | **Grey** tint, Grey text (class `tone-vacant`) |
| Mismatch warning ("Check") | n/a | Peach 15% tint, Peach-dark text |

Status-overview bars use the same colours. Reports chart: Twilight = raised, Spring Green = solved. Allotment screen: Occupied = Spring Green, Vacant = Grey, mismatch = Dark Peach. Login: art overlay Twilight fading to Twilight deep, "WELCOME TO" and "Portal" Saffron, Sign in Saffron, Fire Help Burgundy, Health Centre Spring-dark (see 13.4).

### 13.3 Contrast (WCAG AA, calculated)

Normal text needs 4.5:1, large or bold 18.66 px+ text and icons 3:1. Every pair used is listed; **59 of 59 pass**.

| # | Pair (text on background) | Text | Background | Ratio | Needs | Result |
|---:|---|---|---|---:|---:|---|
| 1 | Sidebar item text (White 80%) on Twilight | #DADFE6 | #446183 | 4.78:1 | 4.5 | Pass |
| 2 | Sidebar item text (White 80%) on gradient end | #D6DADF | #31465E | 6.90:1 | 4.5 | Pass |
| 3 | Sidebar section label (White 80%) on Twilight | #DADFE6 | #446183 | 4.78:1 | 4.5 | Pass |
| 4 | Sidebar profile name White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |
| 5 | Sidebar active: Saffron-dark text on Saffron 15% tint | #924913 | #FDEBDE | 5.69:1 | 4.5 | Pass |
| 6 | Sidebar badge: Ink on Saffron | #262627 | #F47920 | 5.47:1 | 4.5 | Pass |
| 7 | Avatar initial: Ink on Saffron | #262627 | #F47920 | 5.47:1 | 3 | Pass |
| 8 | Logout: White on Burgundy | #FFFFFF | #7C4548 | 7.50:1 | 4.5 | Pass |
| 9 | Search label pill: White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |
| 10 | Top bar text: Grey on White | #636466 | #FFFFFF | 5.92:1 | 4.5 | Pass |
| 11 | Search input text: Ink on Grey 7% tint | #262627 | #F4F4F5 | 13.76:1 | 4.5 | Pass |
| 12 | Placeholder: Grey on Grey 7% tint | #636466 | #F4F4F5 | 5.39:1 | 4.5 | Pass |
| 13 | Page title / headings: Twilight on page bg | #446183 | #F4F4F5 | 5.82:1 | 3 | Pass |
| 14 | Heading: Twilight on White | #446183 | #FFFFFF | 6.40:1 | 4.5 | Pass |
| 15 | Body text on White | #474849 | #FFFFFF | 9.17:1 | 4.5 | Pass |
| 16 | Body text on page background | #474849 | #F4F4F5 | 8.34:1 | 4.5 | Pass |
| 17 | Secondary text: Grey on White | #636466 | #FFFFFF | 5.92:1 | 4.5 | Pass |
| 18 | Secondary text: Grey on page background | #636466 | #F4F4F5 | 5.39:1 | 4.5 | Pass |
| 19 | Link: Twilight on White | #446183 | #FFFFFF | 6.40:1 | 4.5 | Pass |
| 20 | Table header: Twilight on Twilight 8% tint | #446183 | #F0F2F5 | 5.70:1 | 4.5 | Pass |
| 21 | Primary button: White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |
| 22 | Accent button: Ink on Saffron | #262627 | #F47920 | 5.47:1 | 4.5 | Pass |
| 23 | Success button: Ink on Spring Green | #262627 | #4FB848 | 5.96:1 | 4.5 | Pass |
| 24 | Danger button: White on Burgundy | #FFFFFF | #7C4548 | 7.50:1 | 4.5 | Pass |
| 25 | Danger hover: White on Burgundy dark | #FFFFFF | #613638 | 10.03:1 | 4.5 | Pass |
| 26 | Ghost button: Twilight on White | #446183 | #FFFFFF | 6.40:1 | 4.5 | Pass |
| 27 | Tab inactive: Grey on White | #636466 | #FFFFFF | 5.92:1 | 4.5 | Pass |
| 28 | News label: White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |
| 29 | Ticker text on White | #474849 | #FFFFFF | 9.17:1 | 4.5 | Pass |
| 30 | KPI Saffron: Ink on Saffron | #262627 | #F47920 | 5.47:1 | 4.5 | Pass |
| 31 | KPI Twilight: White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |
| 32 | KPI Burgundy: White on Burgundy | #FFFFFF | #7C4548 | 7.50:1 | 4.5 | Pass |
| 33 | KPI Grey: White on Grey | #FFFFFF | #636466 | 5.92:1 | 4.5 | Pass |
| 34 | KPI Spring Green: Ink on Spring Green | #262627 | #4FB848 | 5.96:1 | 4.5 | Pass |
| 35 | KPI Moss Green: Ink on Moss Green | #262627 | #8FA35D | 5.45:1 | 4.5 | Pass |
| 36 | KPI Dark Peach: Ink on Dark Peach | #262627 | #D78E5E | 5.70:1 | 4.5 | Pass |
| 37 | Badge Pending: Saffron-dark on Saffron 10% tint | #924913 | #FEF2E9 | 5.99:1 | 4.5 | Pass |
| 38 | Badge In progress: Twilight on Twilight 12% tint | #446183 | #E9ECF0 | 5.40:1 | 4.5 | Pass |
| 39 | Badge Approved: Spring-dark on Spring 10% tint | #31722D | #EDF8ED | 5.38:1 | 4.5 | Pass |
| 40 | Badge Rejected: Burgundy on Burgundy 8% tint | #7C4548 | #F5F0F0 | 6.64:1 | 4.5 | Pass |
| 41 | Badge Neutral/Vacant: Oyster-dark on Oyster 15% tint | #564D3D | #F0EEE9 | 7.17:1 | 4.5 | Pass |
| 42 | Badge Warning: Peach-dark on Peach 15% tint | #764E34 | #F9EEE7 | 6.33:1 | 4.5 | Pass |
| 43 | Callout info: Twilight-dark on Twilight 8% tint | #31465E | #F0F2F5 | 8.64:1 | 4.5 | Pass |
| 44 | Callout warn: Peach-dark on Peach 15% tint | #764E34 | #F9EEE7 | 6.33:1 | 4.5 | Pass |
| 45 | Callout error: Burgundy on Burgundy 8% tint | #7C4548 | #F5F0F0 | 6.64:1 | 4.5 | Pass |
| 46 | Action panel title: Saffron-dark on Saffron 10% tint | #924913 | #FEF2E9 | 5.99:1 | 4.5 | Pass |
| 47 | Saffron icon: Saffron-dark on White | #924913 | #FFFFFF | 6.59:1 | 3 | Pass |
| 48 | Toast success: White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |
| 49 | Toast error: White on Burgundy | #FFFFFF | #7C4548 | 7.50:1 | 4.5 | Pass |
| 50 | Login "WELCOME TO": Saffron on Twilight deep | #F47920 | #223042 | 4.84:1 | 4.5 | Pass |
| 51 | Login "Portal": Saffron on Twilight deep | #F47920 | #223042 | 4.84:1 | 3 | Pass |
| 52 | Login heading: White on Twilight deep | #FFFFFF | #223042 | 13.38:1 | 4.5 | Pass |
| 53 | Login brand word: Saffron-dark on White | #924913 | #FFFFFF | 6.59:1 | 3 | Pass |
| 54 | Fire Help number: Burgundy on White | #7C4548 | #FFFFFF | 7.50:1 | 4.5 | Pass |
| 55 | Health Centre number: Spring-dark on White | #31722D | #FFFFFF | 5.87:1 | 4.5 | Pass |
| 56 | Chip: Text on Grey 7% tint | #474849 | #F4F4F5 | 8.34:1 | 4.5 | Pass |
| 57 | Occupied chip: Spring-dark on Spring 10% tint | #31722D | #EDF8ED | 5.38:1 | 4.5 | Pass |
| 58 | Vacant chip: Oyster-dark on Oyster 15% tint | #564D3D | #F0EEE9 | 7.17:1 | 4.5 | Pass |
| 59 | Flat avatar: White on Twilight | #FFFFFF | #446183 | 6.40:1 | 4.5 | Pass |


Combinations from the brief that **fail**, and what replaced them: White on Saffron 2.76, White on Spring Green 2.54, White on Moss 2.78, White on Dark Peach 2.65 (all replaced by Ink text); White on Oyster 3.28; Saffron on Twilight 2.32 (so the active menu item uses a Saffron tint with Saffron-dark text, not Saffron on blue); Saffron or Spring Green text on White 2.76 / 2.54 (replaced by Saffron-dark / Spring-dark). Input borders (Grey 55%) are about 2.3:1 against White; this is a non-text boundary and was not part of the text requirement.

### 13.4 Differences from the brief (please confirm)

1. **Text on Saffron, Spring Green, Moss and Dark Peach is Ink (dark Grey #262627), not White.** Required by the 4.5:1 rule; this affects the Saffron and Spring Green buttons, the avatar and four KPI cards.
2. **Health Centre number uses Spring-dark (#31722D)**, because Spring Green on White is 2.54:1. Same reason Saffron text on white uses Saffron-dark.
3. **Neutral badges use Oyster-dark text, not dark Grey.** The brief's own avoid-list forbids Grey + Oyster Green.
4. **Vacant / Vacated / Deactivated use Grey**, not Oyster, because they sit in the same column as Spring Green "Occupied / Current / Active" and Spring + Oyster is on the avoid-list. Oyster is kept for request statuses 10 and 11 as specified.
5. **Sidebar section labels are White 80%**, not "low opacity", because 72% only reaches 4.26:1.
6. **Poppins is wider than Segoe UI.** No page overflows (browser check: 0 px horizontal overflow on every page at 1440 and 390 px).

### 13.5 Pairings to avoid: result

I applied the avoid-list to text-on-background, to badges, buttons, bars and chips, and to solid fills that touch. Headings in Twilight and body text in Grey on the same white page were treated as ordinary typography (the brief assigns both).
- **Text on background:** no avoid pair. Dark text on Twilight, Burgundy or Grey is never used; those fills carry White only.
- **Badges, chips, bars, buttons:** no avoid pair after change 4 above.
- **Exceptions that remain, all inherited from the brief's colour assignments, not confirmed clean:**
  - **KPI row, Super Admin:** Burgundy | Grey (Open Complaints | Engineer Assigned) and Spring | Moss (Final Approved | Active Users) sit side by side, 14 px apart.
  - **KPI row, Helpdesk:** Burgundy | Grey and Spring | Dark Peach (Solved This Month | Mapped Categories).
  - **HOD and Employee rows:** no avoid pair.
  - **Request register status column:** "Alloted" (Spring) and "Permanent Vacant" (Oyster) can stack in one column, because the brief maps codes 8 and 10/11 to those colours.
  - To remove the KPI exceptions, reorder the cards in `DashboardServlet` (a Java change, not made) or accept the 14 px gap.

### 13.6 Checks run

- **Old colours:** searched `assets/css`, `assets/js` and every `*.jsp` (Font Awesome vendor CSS excluded) for the 19 old values (#1a1a2e, #16213e, #0f3460, #f7971e, #ffd200, #1a73e8, #0056b3, #e74c3c, #2ecc71, #00b4d8, #11998e, #38ef7d, #27ae60, #c0392b, #a93226, #0077b6, #2c3e50, #f39c12, #9ec5fe): **0 matches**.
- **Hard-coded colours:** any `#hex` in the JS and JSP files: **0**. Any `rgb()` / `rgba()` not built from a variable in the CSS, JS or JSP: **0**. `style=` colours: removed (`login.jsp` x2, `pages.js` chart legend x2).
- **Hex values in portal.css:** only inside the `:root` block (37 colours: 9 brand + shades + tints); a script confirmed every value is defined there.
- **Font Awesome vendor CSS** (third-party, not edited) contains two fallback values, #eee and #fff, inside its `.fa-border` and `.fa-inverse` utility classes; the portal uses neither class (searched all JS and JSP), and icons take the colour of the surrounding text.
- **Tests on the final WAR, port 8090, copy rebuilt first:** `tests\api-tests.ps1` **401 passed, 0 failed** (`tests\results-20261103-205911.md`); `tests\browser-check.ps1` **96 passed, 0 failed** (`tests\browser-results-20261103-210116.md`).
- **Production database:** read-only row-count comparison with the pre-modernization snapshot: 47 of 48 tables identical; `accommodation_allotment` 1468 to 1469 (a booking dated 03/11/2026 by user id 49). No tool or test of mine writes to `cmpdb_anguldb` (the test Tomcat reads `cmpdb_anguldb_test`), so this looks like real use of the production portal; please confirm.

### 13.7 Screenshots

`tests\screenshots\brand\before\` (old look, 28 files) and `tests\screenshots\brand\after\` (new look, 28 files), same names, each at `-desktop` (1440 px) and `-phone` (390 px): `login`, `admin-dashboard`, `hod-dashboard`, `emp-dashboard`, `hd-dashboard`, `admin-accommodation-modal`, `admin-complaints`, `admin-allot-screen`, `admin-reports`, plus the review-dropdown shots.

### 13.8 Deliverable

- WAR: `target\jindal-portal.war`, SHA-256 **3F1F840D72045CBB427F1C4889C88BFA1CCCC2D6367B2DA1C287D8B1D2BDA1FB**.
- Deploy: `powershell -ExecutionPolicy Bypass -File .\deploy-tomcat9.ps1 -SkipBuild` in an Administrator PowerShell. Browsers will load the new CSS/JS at once (`?v=20261103f`); a hard refresh is not needed.
- Rollback: restore `backups\before-brand-colours-20261103-201613\` over `css`, `js` and the JSPs, or redeploy the previous WAR from the `backups\deploy-*` folder the script creates.

## 14. UI fixes round 4 (4 November 2026)

Backup before any change: `backups\before-ui-fixes-20261104-104237\` (whole `src`, `tests`, report, `pom.xml`, deploy script and the previous WAR). **No schema change and no data change on the live database `cmpdb_anguldb`.** The live DB was only read (one `mysqldump --single-transaction` to rebuild the test copy; live `accom_request` count unchanged at 1597). All write tests ran on `cmpdb_anguldb_test` through the port-8090 test Tomcat, rebuilt from a fresh dump before the final run.

### 14.1 What changed

| # | Change | Files |
|---|---|---|
| 1 | **Allotment Screen**: the four search boxes (Accommodation Type, Sub Accom, Tower, Floor) are removed; only the four dropdowns remain. Cascade (Type > Sub Accom > Tower > Floor > flats) and Allot / Vacate code are untouched. | `pages.js`, `portal.css` |
| 2 | **Edit actions** added (table 14.2): Manage User (new), Accommodation Requests (new), Shifting Requests (new), Manage Accommodation (new), Asset Details (new). Manage Engineer and News / Notices already had Edit. | `UserServlet`, `AccommodationRequestServlet`, `ShiftRequestServlet`, `RegisterServlet`, `pages.js` |
| 3 | **Status colours** from the brand variables only (14.3). Pending changed from Saffron tint to Dark Peach tint; KPI cards, bars, report charts and the confirm buttons follow the same mapping. | `portal.css`, `core.js`, `pages.js`, `ReportServlet` (adds `statusCode` to the two status charts) |
| 4 | **Request actions**: Task 2 *was* deployed (the WAR on 8080 equals the Task-2/brand WAR, 3F1F840D...). The Action column showed "—" in your screenshot because none of the first ten rows was Pending By HOD / Approved By HOD; Final Approved, Alloted, Vacant and Rejected rows have no review action by design. Real problems found and fixed: the dropdown and the View column were **clipped off the right edge at 1440 px** (table wider than its card; fixed, the browser check now fails if the table scrolls sideways), and a request outside the HOD's team returned 404 instead of 403. | `RequestReview`, `portal.css`, `pages.js` |
| 5 | **HOD visibility**: tabs are now All, Pending By HOD, Approved By HOD, **Rejected By HOD**, **Approved By HAC (Final Approved)**, **Rejected By HAC**, Alloted, Vacated (Accommodation and Shifting). A request raised by the Super Admin is stored with the employee's own HOD, so it already appeared in the HOD queue; this is now covered by tests. | `pages.js` |
| 6 | **Allotment visibility**: the request detail returns an `allotment` object (flat, tower, floor, sub accommodation, booking / vacate date, allotment status, request status). It is available through the same scope as the request: owner, HOD of the team, Super Admin; a HOD outside the team gets 404. | `AccommodationRequestServlet`, `pages.js` |

### 14.2 Edit table: page | editable fields | who can edit

| Page | Editable fields | Who can edit | Notes |
|---|---|---|---|
| Manage User | Name, Designation, Department, Mobile, HOD login id, Status (Active / Deactivated) | **Super Admin only** (403 for HOD, Employee, Helpdesk) | `emp_code` and login id (`user_id`) are never written. Email and roles keep their own actions. One `UPDATE`. Cannot deactivate yourself (409); employee cannot be their own HOD; HOD login id must be an active employee; `hod_name` follows the HOD; `designation_fk_id` / `department_fk_id` follow the text only when it changed and a master row of that exact name exists. |
| Manage Accommodation (quarter) | Description, Rent, Built-up area, Year of construction, Civil in-charge | Super Admin | Name, tower, floor, `isBooked` and allotments untouched. |
| Manage Engineer | Name, Department, Designation, Location, Company, Email, Contact | Super Admin | existing (Task 1) |
| News / Notices | Title, Notice text, Link, Publish date | Super Admin | existing |
| Asset Details | Asset name, Description, Unit type | Super Admin | Asset code and flat mappings untouched. |
| Accommodation Requests | Marital status, Children, Contact number, Joining type, Requested type, Reason, Current address, Permanent address, Nearby information (the employee form's fields) | Super Admin; HOD of the employee's team; only while **Pending By HOD**; never on one's own request | Same validation as submit. Duplicate rule: no other open request (1, 2, 5, 8, 10) for the employee, else 409. `UPDATE ... WHERE status = 1`; 409 if the status moved on. |
| Shifting Requests | Requested type, Nearby / preferred location, Reason | Same as above | Same rules (other open shifting request = 1, 2, 5). |
| Helpdesk | none | n/a | It is a search screen (no stored record). |
| Complaints, Maintenance / Service | none added | n/a | A complaint is the employee's statement; corrections are made through the existing assign / progress / resolve actions. Say so if you want an Edit for the description. |

Server-side validation on every field: required, length (255 or the stated limit), format (name, title, mobile, year, rent, area) and enum (status 0 / 1). All writes use `PreparedStatement` and need the `X-Portal-Request` header (403 without it).

### 14.3 Status colour mapping (CSS variables only, no hex in JS)

| Meaning | Codes | Badge / bar / KPI |
|---|---|---|
| Rejected | 4, 6, 28 (label "Rejected ...") | Burgundy #7C4548 text on Burgundy 8% tint; bar Burgundy; KPI Burgundy; Reject button Burgundy |
| Approved / Final Approved / Solved / Alloted / Completed | 3, 5, 8, 23 | Spring-dark text on Spring 10% tint; bar Spring Green; KPI Spring Green; **Approve button Spring Green** |
| Pending | 1, 7 | Peach-dark text on Dark Peach 15% tint; bar Dark Peach; KPI Dark Peach (also Open / Awaiting) |
| In progress | 2, 9 | Twilight text on Twilight 12% tint; bar Twilight; KPI Twilight (Engineer Assigned) |
| Vacant / neutral | 10, 11 | Oyster-dark text on Oyster 15% tint; bar Oyster |
| Complaints | 7 / 9 / 3 / 28 | Open / Pending = Dark Peach, Engineer assigned = Twilight, Solved = Spring Green, Rejected = Burgundy |
| Reports | n/a | Status bars use the badge tone; complaints chart: Open = Dark Peach, Solved = Spring Green |

KPI cards: Rejected = Burgundy, Solved / Approved = Spring Green, Engineer Assigned = Twilight, Pending / Open / Awaiting = Dark Peach, Users / Members = Moss, other counts (all-requests, Engineers, Mapped Categories) = Saffron. Detail modals use the same badge. "Vacant flat / Vacated / Deactivated" flags stay Grey (not request codes; see 13.4 #4).

**Brand note for you:** the palette has no bright red. Burgundy #7C4548 is the brand red and is used for every rejected / danger state. No bright red was added.

### 14.4 Contrast (WCAG AA, calculated from the CSS values)

| # | Pair | Text | Background | Ratio | Needs | Result |
|---:|---|---|---|---:|---:|---|
| 1 | Badge Pending: Peach-dark on Peach 15% | #764E34 | #F9EEE7 | 6.33 | 4.5 | Pass |
| 2 | Badge In progress: Twilight on Twilight 12% | #446183 | #E9ECF0 | 5.40 | 4.5 | Pass |
| 3 | Badge Approved / Solved / Alloted: Spring-dark on Spring 10% | #31722D | #EDF8ED | 5.38 | 4.5 | Pass |
| 4 | Badge Rejected: Burgundy on Burgundy 8% | #7C4548 | #F5F0F0 | 6.64 | 4.5 | Pass |
| 5 | Badge Vacant / neutral: Oyster-dark on Oyster 15% | #564D3D | #F0EEE9 | 7.17 | 4.5 | Pass |
| 6 | Flag Vacant / Deactivated: Grey on Grey 7% | #636466 | #F4F4F5 | 5.39 | 4.5 | Pass |
| 7 | KPI Pending / Open: Ink on Dark Peach | #262627 | #D78E5E | 5.70 | 4.5 | Pass |
| 8 | KPI Approved / Solved: Ink on Spring Green | #262627 | #4FB848 | 5.96 | 4.5 | Pass |
| 9 | KPI Rejected: White on Burgundy | #FFFFFF | #7C4548 | 7.50 | 4.5 | Pass |
| 10 | KPI In progress: White on Twilight | #FFFFFF | #446183 | 6.40 | 4.5 | Pass |
| 11 | KPI other counts: Ink on Saffron | #262627 | #F47920 | 5.47 | 4.5 | Pass |
| 12 | KPI people counts: Ink on Moss | #262627 | #8FA35D | 5.45 | 4.5 | Pass |
| 13 | Approve button: Ink on Spring Green | #262627 | #4FB848 | 5.96 | 4.5 | Pass |
| 14 | Reject button: White on Burgundy | #FFFFFF | #7C4548 | 7.50 | 4.5 | Pass |
| 15 | Reject hover: White on Burgundy dark | #FFFFFF | #613638 | 10.03 | 4.5 | Pass |
| 16 | Edit button: Twilight on White | #446183 | #FFFFFF | 6.40 | 4.5 | Pass |
| 17 | Edit hover: Twilight on Twilight 8% | #446183 | #F0F2F5 | 5.70 | 4.5 | Pass |
| 18 | Callout warning: Peach-dark on Peach 15% | #764E34 | #F9EEE7 | 6.33 | 4.5 | Pass |
| 19 | Callout / form error: Burgundy on Burgundy 8% | #7C4548 | #F5F0F0 | 6.64 | 4.5 | Pass |
| 20 | Chart labels: Text on White | #474849 | #FFFFFF | 9.17 | 4.5 | Pass |
| 21 | Bar Dark Peach fill vs White (non-text) | #D78E5E | #FFFFFF | 2.65 | 3 | Fail alone; **outline Peach-dark vs White 7.22 / vs bar track 5.89: Pass** |
| 22 | Bar Spring Green fill vs White (non-text) | #4FB848 | #FFFFFF | 2.54 | 3 | Fail alone; **outline Spring-dark vs White 5.87 / vs track 4.79: Pass** |
| 23 | Bar Burgundy vs White | #7C4548 | #FFFFFF | 7.50 | 3 | Pass |
| 24 | Bar Twilight vs White | #446183 | #FFFFFF | 6.40 | 3 | Pass |
| 25 | Bar Oyster vs White | #9C8C6F | #FFFFFF | 3.28 | 3 | Pass |

Result: **all 20 text pairs pass; all 5 bar colours pass once the 1 px dark outline (added to the Dark Peach, Spring Green and Oyster bars and to the report chart segments) is counted.** Every bar also carries a text label and a number, so colour is never the only carrier. The brief's avoid-list (Section 13.5) is unchanged; the one new neighbour is Dark Peach next to Spring Green in the Super Admin KPI row.

### 14.5 Review action codes and their source

Source: `cmp-Angul-New`, `admin-dashboard.jsp` lines 187-190 / 819 / 849 and `approver-dashboard.jsp` lines 113-114 / 1205 / 1244 (the `<option value>` is written verbatim by `PUT /app/update-request/{reqId}/{status}`):

| Option | Code | `common_constant` (live, verified) | Offered from | Who |
|---|---:|---|---|---|
| Revised Approval By HOD | 2 | 2 Approved By HOD | Pending By HOD (1) | HOD of the team, Super Admin |
| Revised Rejection By HOD | 4 | 4 Rejected By HOD | 1, 2 | HOD of the team, Super Admin |
| Approved By HAC | 5 | 5 Final Approved | 1, 2 | Super Admin only |
| Rejected By HAC | 6 | 6 **Reject By Admin** | 1, 2 | Super Admin only |

All four codes exist in the live `common_constant`: **no INSERT is needed.** Code 6 is stored as "Reject By Admin"; the portal displays it as "Rejected By HAC" (client-side label, no data change; see question 1). A Pending By HOD row shows exactly these four options to the Super Admin and the first two to the HOD; the detail modal shows the same list. Each change is one `UPDATE ... WHERE status = <expected>`.

### 14.6 Role rules

| Action | Super Admin | HOD (own team) | HOD (other team) | Employee / Helpdesk |
|---|---|---|---|---|
| Review 2 / 4 | yes | yes | **403** | 403 |
| Review 5 / 6 (HAC) | yes | 403 | 403 | 403 |
| Review own request | 403 | 403 | n/a | n/a |
| Status changed meanwhile | **409** | **409** | n/a | n/a |
| Request does not exist | 404 | 404 | 404 | 404 |
| Edit request (Pending By HOD) | yes | yes | **403** | 403 |
| Edit request not Pending By HOD / another open request exists | 409 | 409 | n/a | n/a |
| Edit employee, quarter, asset | yes | 403 | 403 | 403 |
| See request + allotment | all | team only | **404** | own request only |

"Team" is resolved through the HOD's login id (`user.user_id`) against the request's `hod_name` or the employee profile's `hod_emailId`, as in the original application.

### 14.7 Tests (test copy, port 8090, final WAR)

- `mvn clean package` **BUILD SUCCESS**.
- `tests\api-tests.ps1`: **474 passed, 0 failed** (`tests\results-20261104-153759.md`). Was 401; 73 new checks: allotment visibility (owner, HOD team, Super Admin, HOD outside = 404), the seven HOD tabs against SQL counts, Edit request (403 / 400 / 404 / 409 / duplicate rule / stored values), review scope (403 outside team, 409 on a changed status), shifting edit, Manage User edit (all validations, emp_code and login id unchanged, HOD name follows, self-deactivation 409, restored), quarter edit, asset edit. Two older expectations changed from 404 to 403 for out-of-team *actions* (as you asked: "403 if role or scope is wrong").
- `tests\browser-check.ps1`: **112 passed, 0 failed** (`tests\browser-results-20261104-153953.md`) at **1440 px and 390 px**: no console errors or failed requests, 0 px horizontal page overflow, the register table fits its card on desktop (Action, Edit and View fully visible), Edit and tab labels present for Super Admin and HOD, Edit modals open for requests, users, quarters and assets (employee code read-only, no login-id field), computed badge colours equal the brand variables.
- **No search box remains on the Allotment Screen:** a search of `src\main` for `cascade-filter`, `lvlf` and the four placeholders returns 0 matches, and the browser check asserts 0 `input` elements and 4 `select` elements in the left panel at both widths.
- Searches: 0 hard-coded `#hex` or `rgb()` in `pages.js` / `core.js`.

### 14.8 Screenshots

`tests\screenshots\ui-fixes\before\` (previous WAR, 26 files) and `tests\screenshots\ui-fixes\after\` (34 files), each at `-desktop` (1440 px) and `-phone` (390 px): logins, dashboards of the four roles, `admin-allot-screen`, `admin-review-dropdown`, `hod-review-dropdown` (after only), the request and complaint modals, `admin-complaints`, `admin-reports`, and the new `admin-users-edit-modal`, `admin-flats-edit-modal`, `admin-assets-edit-modal` (after only).

### 14.9 Deliverable

- WAR: `target\jindal-portal.war`, SHA-256 **70B4CDADB5E939DF5C636B1A3BDCD4CB39DD8B4B66E173915F785EBDD116350C** (this exact file passed both suites).
- Deploy: `powershell -ExecutionPolicy Bypass -File .\deploy-tomcat9.ps1 -SkipBuild` in an Administrator PowerShell. CSS / JS carry `?v=20261104a`, so no hard refresh is needed.
- Rollback: `backups\before-ui-fixes-20261104-104237\jindal-portal.war` (SHA 3F1F840D...).

### 14.10 Questions for you (nothing below was done; none blocks deployment)

1. **Code 6 label.** The live `common_constant` stores 6 as "Reject By Admin"; the portal now *shows* "Rejected By HAC" without touching the DB, but the CSV exports and any other tool still print "Reject By Admin". Do you want `UPDATE common_constant SET common_constant_name = 'Rejected By HAC' WHERE common_constant_id = 6` on the live DB? (A data change: I will not run it without your yes.)
2. **Complaints / Maintenance Edit.** I added none. Do you want Super Admin to be able to correct a complaint's description or category?
3. **HOD login id field.** It writes `user.hod_emailId`, which holds the HOD's *login id* (`user_id`, e.g. `hod.name@example.com`), as the original application does. Confirm that is the field you meant.
4. **Department / designation text.** Manage User edits the text; the foreign key follows only when an exact master name exists, otherwise the old key is kept for unchanged text and cleared for new text. If you prefer a dropdown limited to the master list, say so.
5. **Shifting request tab "Rejected By HAC"** shows status 6 only; the former combined "Rejected" tab (4 and 6) is split into the two HOD / HAC tabs. Confirm.
6. **KPI colours.** Pending = Dark Peach means the Accommodation and Shifting pending cards are now Peach, not Saffron / Twilight. Confirm.
7. **Test copy.** The rebuilt `cmpdb_anguldb_test` contains the live data as of today. Drop it when you no longer need it.


## 15. Dashboards v4 (5 November 2026): Employee and HOD top-band layout

Reference: `colony_portal_v4_reference.html`. Backup of the source before any change: `backups\before-dashboards-v4-20261104-161158\src`. **Nothing was written to the live database `cmpdb_anguldb` (it was only read) and the decision-log ALTER was not run anywhere**, as decided. All tests ran on `cmpdb_anguldb_test` (port 8090), rebuilt from a read-only dump before the last run.

### 15.1 What was built

| Piece | Where |
|---|---|
| Employee and HOD pages use the new layout; Super Admin and Helpdesk stay on the sidebar shell (`portal.jsp`). `portal.jsp` forwards only Employee / HOD users to `colony.jsp`; the old URLs (`?page=dashboard`, `accommodation`, `complaints`, `shift`, `allotment`) still work and map onto the new screens, and the 403 for pages a role may not open is unchanged. The old dashboard code (`DashboardServlet`, `/api/dashboard`, the sidebar pages) was **not deleted**, only re-routed. | `portal.jsp`, `colony.jsp` |
| Variables in `portal.css` (`--band-end`, `--cp-*` tints and inks); layout rules in the new `colony.css` (classes prefixed `cp-`, nothing shared with the sidebar shell). Poppins from the self-hosted files. | `portal.css`, `colony.css` |
| Screens: Home, My requests, Colony news, Profile; HOD also New requests and My decisions. | `colony.js` |
| Server read model | `HomeServlet` (`GET /api/home`, `GET /api/home/decisions`) |
| Profile edit (mobile, email, photo) | `ProfileServlet` (`POST /api/profile`, `GET /api/profile/photo`) |
| HOD decision (Approve / Reject) | `HodDecision` (new class) called by a new `decide` action of `AccommodationRequestServlet`; role and scope rules reused from `RequestReview`, which is **unchanged** |
| Quarter-holder rule | `Allotments` (helper) + 403 in `AccommodationRequestServlet` |
| Optional decision log columns | `DecisionLog` (checks once whether the columns exist) |

**Endpoints kept, and the ones not duplicated.** Kept: `/api/home` (a per-user view model: quarter, menu and only the requests that user may see, with the complaint engineer history; no existing endpoint returns this), `/api/home/decisions` (needs the decision log), `/api/profile` and `/api/profile/photo` (the only existing user write, `/api/users`, is Super Admin only). **Removed after your review:** `/api/home/queue`; the HOD queue reads the existing `GET /api/accommodation-requests?view=team&status=1&sort=date&dir=asc`. Colony news reads the existing `GET /api/news`. Not touched: `/api/dashboard`, `/api/users/me`, `/api/complaints`, `/api/shifting-requests`.

### 15.2 Components (reference classes in brackets)

Top band (Twilight #446183 to #2F4A68, gradient, min-height 260 px) with logo mark "JS", menu, user block; greeting 34 px (26 px on phone); ticket card with semicircle notches 22 px; content overlapping the band by 70 px, max width 1120 px, page #F3F4F6 · request card with 5-stop route tracker (done = Spring Green with a tick, current = Saffron with soft ring and "You are here" tag, rejected = Burgundy with a cross, future = grey outline, green fill up to the current stop) · message bar (4 tints) · "Show steps" real `button` with `aria-expanded` and a timeline · status pills (dot + word) · quick tiles (48 px icon square, 4 across / 2 across) · news item (dot, title, meta, "New" tag) · HOD decision card (5 px Saffron top border, age tag, 2x2 facts, Approve green / Reject burgundy) · stat tiles · profile (96 px avatar, 2x3 facts) · profile modal (circular photo preview, mobile, email, Cancel / Save) · decision confirm modal (reason box on reject, Go back / Approve / Reject) · 3 px Saffron focus ring, 3 px offset · hamburger sheet on phone · skip link. Both modals trap focus, close on Esc and give focus back.

### 15.3 Role rules

| Role | Sees | Hidden | Server check |
|---|---|---|---|
| New employee (no `accommodation_allotment` row with `is_allocated = 0`) | Home with only their latest accommodation request; ticket "Your next step / Request a quarter / Start my request"; tiles Request a quarter, Colony news, Edit profile; menu Home, Colony news, Profile | Complaint and shifting requests, "Your requests and complaints", My requests, complaint / shift tiles | `GET /api/home` returns only the latest accommodation request (no complaint or shift rows even when they exist in the DB); the complaint and shifting APIs are unchanged and still work when valid |
| Employee with an active allotment | "My quarter" ticket (quarter, allotment date, "In your name"); complaint and shifting requests with tracker; old closed requests as "Earlier requests"; tiles Raise a complaint, Ask to shift home, Colony news, Edit profile; My requests | "Request a quarter" tile, button, link and wording; no hint a new quarter can be requested; a rejected request card shows status and reason only | `POST /api/accommodation-requests` (submit) and `GET .../form` return **403** |
| HOD | Everything above for their own quarter and requests, plus New requests (3 stat tiles, decision cards) and My decisions | Approve / Reject for requests outside the team | `decide`: 403 role or not the employee's HOD or own request, 404 unknown, 409 already decided, 400 bad input; one `UPDATE ... WHERE status = 1` |
| Super Admin, Helpdesk | unchanged sidebar | | `colony.jsp` redirects them to `portal.jsp` |

### 15.4 Status to colour map (pills, tracker, message bars; dot + word, never colour alone)

| Meaning | Codes and words | Look |
|---|---|---|
| Waiting | 1 "Waiting for HOD", 7 "Pending", 9 "Engineer assigned" | Saffron tint, dark brown text; Saffron current stop |
| In progress | 2 "With HAC" | Twilight tint, Twilight text |
| Approved / done | 3 "Solved", 23 "Completed", 5 "Final approved", 8 "Alloted" | Green tint, dark green text |
| Rejected | 4 "Rejected by HOD", 6 "Rejected by HAC" (stored as "Reject By Admin"), 28 "Rejected" | Burgundy tint, Burgundy text; Burgundy X stop |
| Closed | 10 / 11 "Vacated" | Oyster tint, Oyster-dark text |

### 15.5 Contrast (WCAG AA, calculated from `portal.css`; 61 pairs, text 4.5:1, icons and graphics 3:1)

**58 of 61 passed on the first calculation; 3 failed (the current menu item, and the focus ring on White and on the band) and were fixed. Every pair now passes.**

| Pair | Ratio | Result |
|---|---:|---|
| Hero heading White on Twilight / on band end | 6.40 / 9.13 | Pass |
| Hero text (95% white), menu (92%), logo sub-line (90%) on Twilight | 5.97 / 5.70 / 5.55 | Pass |
| **Current menu item: White on a White 12% layer over Twilight** (was 18%: 4.24) | **4.83** | **Fixed, pass** |
| Log out, logo mark and avatar (Ink on Saffron) | 6.40 / 5.47 | Pass |
| Ticket label, facts, request meta, tile text, news meta, hints, profile labels (Muted #5F6166 on White / on page) | 6.20 / 5.63 | Pass |
| Ticket value, headings, links, "Show steps" (Twilight on White / on page) | 6.40 / 5.81 | Pass |
| Pill, message bar, age tag and stat tile, Waiting (dark brown on Saffron tint) | 8.64 | Pass |
| Same, In progress (Twilight on Twilight tint) | 5.57 | Pass |
| Same, Approved (dark green on Green tint) | 7.93 | Pass |
| Same, Rejected (Burgundy on Burgundy tint) | 6.28 | Pass |
| Pill Closed (Oyster-dark on Oyster tint) | 7.18 | Pass |
| Route labels: future Muted 6.20, done / current Ink 15.12, rejected Burgundy 7.50 | | Pass |
| Stop number: Ink on Spring Green 5.96, Ink on Saffron 5.47, White on Burgundy 7.50; "You are here" White on Ink | 15.12 | Pass |
| "New" tag Ink on Saffron | 5.47 | Pass |
| Buttons: Saffron 5.47, Approve (Ink on Spring Green) 5.96, Reject (White on Burgundy) 7.50, default (Twilight on White) 6.40 | | Pass |
| Modal title, labels, hint, error (Burgundy on White) | 6.40 / 15.12 / 6.20 / 7.50 | Pass |
| Tile icons on their tints (non-text, 3:1) | 5.57 / 8.64 / 7.93 / 7.18 | Pass |
| Future stop outline #8E939B vs White (the reference's #C7CCD3 is about 1.6) | 3.09 | Fixed, pass |
| **3 px Saffron focus ring vs White 2.76 and vs Twilight band 2.32** (non-text 3:1) | | **Fixed:** the ring stays Saffron 3 px with 3 px offset as specified, plus a 1 px hairline against the element: Ink on White 15.12, White on the band 6.40 |

Muted text is #5F6166, not the reference's #686A6F: the reference value is 4.5:1 or lower on the Oyster tint.

### 15.6 Codes and their source

HOD decisions reuse the existing review actions; nothing was added to `common_constant`. Source: `cmp-Angul-New`, `approver-dashboard.jsp` lines 113-114, 1205, 1244 (`<option value="2">Revised Approval By HOD`, `<option value="4">Revised Rejection By HOD`, written by `PUT /app/update-request/{id}/{status}`). Live `common_constant` has 2 "Approved By HOD" and 4 "Rejected By HOD" (verified). The request must be status 1 (Pending By HOD), as in the original HOD queue.

### 15.7 Photo column and news table

- **Photo:** `user.image_path`, the column `User.java` maps in the original application. The file goes to `documents.basePath/profile/<empcode>-<time>.jpg|png`; only that relative path is stored. JPG / PNG decided from the file's first bytes (not name or declared type), 2 MB maximum, both checked on the server. The `photo` column is not used. An old `image_path` whose file is not on this server counts as "no photo" and the page shows the initial. **Live `db.properties` has no `documents.basePath`, so on live a photo upload answers 503 with a clear message until it is set** (see question 2); mobile and email save without it.
- **News:** table `news` (`news_title`, `news_desc`, `news_link`, `news_post_date`, `news_publish_date`, `is_deleted`), through the existing `GET /api/news`. "New" means posted in the last 7 days (there is no per-user read table).
- Mobile and email: `user.mobile` and `user.email`, the columns the portal already reads and `UserServlet` already writes. Name, employee code and designation are never read by `/api/profile`.

### 15.8 Works with and without the decision-log columns

The three nullable columns of `sql/2026-11-04-hod-decision-log.sql` (draft only; not run) are detected once by `DecisionLog`. **Without them (the state of the test copy and of live):** Approve and Reject save the status in one `UPDATE ... WHERE status = 1`; the reason box, the monthly Approved / Rejected tiles and the rejection reason on the employee's card are hidden; My decisions shows a note instead of a list; nothing returns an error. **With them:** the same UPDATE also stores reason, HOD login id and date; a reason is required on reject (400 if empty); My decisions lists the decisions. **This second path is not tested** (it needs the ALTER, which you told me not to run, not even on the test copy).

### 15.9 Differences from the reference and from your prompt

1. Added a visible **Log out** link (the reference has none).
2. Profile avatar is **96 px** (your prompt) not the reference's 140 px.
3. Band height: the reference's geometry gives 360 to 525 px with the ticket; I set a 260 px minimum, as the prompt says "about 260".
4. The reference's first heading sits inside the band because of a margin collapse (Twilight text on Twilight); headings now start below the band, cards still overlap it by 70 px.
5. Pills use the reference's friendly words ("Waiting for HOD", "With HAC"), not the database names; code 6 is shown as "Rejected by HAC". Waiting is **Saffron tint** here (your Task 5 rule) while the admin screens keep Dark Peach (Task 4).
6. "Takes about 5 minutes" and "four steps" were dropped (invented; the tracker has 5 stops).
7. Timeline times: only dates are stored for requests, so the timeline shows dates and "Date not recorded" where none exists, never an invented time.
8. Colours: Muted #5F6166, stop outline #8E939B, current menu item 12% (see 15.5).
9. A **HOD account without `ROLE_USER`** (test HOD 10002055 is one) cannot raise complaints or requests under the existing server rules, so the page does not show those tiles for it.
10. The 403 for a quarter holder applies to the employee's own submission. The Super Admin's "raise a request for an employee" is unchanged.

### 15.10 Tests (test copy, port 8090, final WAR)

- `mvn clean package` succeeded.
- `tests\api-tests.ps1`: **531 passed, 0 failed** (`tests\results-20261105-074325.md`); 57 more checks than last round (474): the three role views from the server, 403 for a quarter holder (POST and form), the HOD queue, one decision, the second decision 409, outside-team 403, unknown 404, bad input 400, missing CSRF 403, employee and helpdesk 403, profile edit (validation, admin-only fields unchanged, PNG accepted, non-image / GIF / 2.5 MB rejected, photo served only to its owner, no session 401) and news. One older check changed: a quarter holder's new request is now 403 (was 409).
- `tests\browser-check.ps1`: **166 passed, 0 failed** (`tests\browser-results-20261105-085213.md`) at 1440 px and 390 px for Employee with a quarter, new employee and HOD (and the Super Admin and Helpdesk pages as before): no console errors, 0 px horizontal overflow, band gradient, 70 px overlap, notches, 34 / 26 px greeting, hamburger sheet, ticket full width on phone, role rules in the rendered page, Show steps, profile modal, focus ring, HOD cards and both confirm dialogs (opened and cancelled; the check never submits a decision).

### 15.11 Screenshots

`tests\screenshots\dashboards-v4\before\` (previous WAR, 44 files) and `\after\` (58 files), each at `-desktop` and `-phone`: `v4-emp`, `v4-qemp` (employee with a quarter), `v4-newemp` and `v4-hod` for `home`, `requests`, `news`, `profile` (HOD also `queue`, `decided`), plus the unchanged Super Admin and Helpdesk shots.

### 15.12 Questions for you

1. **Decision log:** may I run `sql/2026-11-04-hod-decision-log.sql` on the **test copy** to test the with-columns path? On live it stays yours to run.
2. **Photo folder:** what folder should `documents.basePath` point to on the live server? Without it photo upload answers 503.
3. **HODs without `ROLE_USER`:** such a HOD cannot raise complaints or requests (existing rule). Should HODs also hold `ROLE_USER`?
4. **HOD shifting requests:** the new HOD layout has no shifting queue and no Manage User team list. The API still works but the HOD has no screen for shifting approvals. Should shifting requests join the New requests queue? (They would need their own decision columns.)
5. Should the Super Admin's "raise for employee" also be refused for an employee who holds a quarter?
6. Is "New" = posted within 7 days right for news?


### 15.13 Follow-up (5 November 2026): your answers

| # | Your answer | Done |
|---|---|---|
| 1 | Run the ALTER on the test DB only, after a backup | Backup `backups\test-db-before-decision-log-20261105-093450.sql` (taken before the ALTER); `sql\2026-11-04-hod-decision-log.sql` applied to `cmpdb_anguldb_test` only. **Live was not touched** (read-only check afterwards: 0 decision-log columns, `accom_request` unchanged). The with-columns path is now tested: `api-tests` **539 / 0**, `browser-check` **166 / 0**. The same WAR without the columns: **536 / 0** and **166 / 0**. New checks cover reason required on reject (400), reason / HOD / date stored, none stored on approve, monthly counts, My decisions list, and the rejected employee seeing the reason on their request. |
| 2 | Folder outside webapp, same convention as the original | The original uses one base folder outside the web app (`application.upload.basePath.attachment=.../UploadFileAngul`), files stored as `<base>/YYYYMM/<file>` with that relative path in the database; live `user.image_path` already holds paths such as `202403/_2/...jpg`. The portal now stores photos the same way (`YYYYMM/<empcode>-<time>.jpg|png`, was `profile/...`). Created `D:\jindal-portal-data\` and added `documents.basePath=D:/jindal-portal-data` to `src\main\resources\db.properties` (so it ships in the WAR). Write access: you (Modify) and Administrators (Full); the folder also inherits "Authenticated Users: Modify" from `D:\`. There is no Tomcat Windows service on this PC (zip install), so there is no service account to grant; if Tomcat is later installed as a service, give that account Modify on the folder. |
| 3 | Check the original; if HODs raise their own requests there, assign ROLE_USER in Manage User | In the original the Profile / request / complaint items are shown only to `ROLE_USER` (`approver-header.jsp` line 79, `header.jsp` line 99), so a HOD can raise their own requests only if they also hold `ROLE_USER`; the portal behaves the same. **No code change.** Sign in as Super Admin, Manage User, open the HOD (for example 10002055), tick "Employee (ROLE_USER)". On the test copy this is now tested through the same Manage User action (HOD gains `isEmployee`, and can open the request form when they hold no quarter; revoked again afterwards). **I did not change any role on live.** |
| 4 | Add HOD shifting approvals to New requests next round, with their own decision columns | Not built now. **Until then a HOD has no screen for shifting requests** (the new layout has no shifting queue, and `?page=shift` opens My requests). What works today: the Super Admin can apply the HOD step ("Revised Approval / Rejection By HOD") to shifting requests from Shifting Requests in the sidebar (the Super Admin holds the HOD actions too); the HOD API (`POST /api/shifting-requests`, action `review`) still works for a HOD but has no button. If this gap is a problem before next round, I can add a temporary link for HODs to the old Shifting Requests page. |
| 5 | Keep Super Admin allowed; check the original | The original has no "raise a request for an employee" screen at all (Task 2), so it blocks nothing there; its own-request rule (a quarter holder gets no new request, `header.jsp`) applies to employees only. The Super Admin's raise stays allowed and unchanged. |
| 6 | "New" = posted in the last 7 days, as a constant | `NEW_NEWS_DAYS = 7` at the top of `assets\js\colony.js`. |

**Final WAR: `target\jindal-portal.war`, SHA-256 `B836BB3C30D39F9052D9E81EE04B5CA49E8F2F363FBE7480EA70B89B605F9997`** (replaces the 5F2EAE6E... of 15.10; the only differences are the photo path convention, the news constant and the `documents.basePath` line). Test results for this WAR: `tests\results-20261105-094005.md` (with columns, 539 / 0), `tests\results-20261105-094655.md` (without, 536 / 0), `tests\browser-results-20261105-094245.md` and `...094940.md` (166 / 0 each). Extra screenshots with the columns present: `tests\screenshots\dashboards-v4\after-with-log\`.

**Before you run the ALTER on live:** run `sql\2026-11-04-hod-decision-log.sql` as the database owner after your own backup; no redeploy is needed (the portal notices the columns within 30 seconds). Rollback line is in the file.


## 16. Brand colours and logo (5 November 2026): no blue on Employee, HOD and login

Backup before the change: `backups\before-brand-colours-20261105-121712\` (the css, jsp, js and test files touched). Scope as decided: **option A**. Blue is removed from the Employee and HOD pages and the login page; the Super Admin and Helpdesk sidebar shell keeps its blue (out of scope). No DB, schema, SQL, role or business-logic change.

### 16.1 How it was done

- Colours stay in `assets\css\portal.css` as variables; there is no hex in any JSP or JS. New neutral variables: `--grey-rgb`, `--ink-rgb`, `--grey-dark`, `--cp-page`, `--cp-tint`, `--cp-line`, `--cp-track`, `--cp-stop`, `--cp-btn-line`.
- `colony.css` no longer uses `--twilight` (0 uses; `--band-end` was deleted).
- **Scoped remap in `portal.css`:** `body.cp, body.login-body { --twilight: Grey; --twilight-deep: Grey; ... }`. The shared dialogs (new complaint / shift / quarter forms), buttons, inputs and toasts that appear inside the Employee and HOD pages and the login page therefore turn Grey too. The sidebar shell has no `cp` or `login-body` class, so it keeps Twilight.

### 16.2 Old to new colour map

| Where | Old | New |
|---|---|---|
| Top band | gradient #446183 to #2F4A68 | solid Grey #636466 (`--grey`), no gradient |
| Ticket notches, phone menu sheet | #2F4A68 | Grey #636466 / Grey-dark #4F5052 |
| `--twilight`, `--twilight-deep` (Employee, HOD, login only) | #446183, #223042 | #636466 |
| `--twilight-dark` (hover) | #31465E | #4F5052 (Grey x 0.80) |
| Headings, links, ticket value, "Show steps", White button text | Twilight | Grey #636466 (links and "Show steps" underlined) |
| In progress pill and message bar | Twilight on #EAF0F6 | Grey on #EEEEF0 |
| Tint (`--tw-tint` / `--cp-tw-tint`, now `--cp-tint`) | #EAF0F6 | #EEEEF0 |
| Page background | #F3F4F6 | #F3F3F4 |
| Lines, route track | #E2E4E8, #DCE0E6 | #DDDDDF |
| White button outline | #C6D2E0 | Grey tint #A9AAAC |
| Future stop outline | #C7CCD3 / #8E939B | #8A8A8C (neutral, 3.45:1) |
| Input border in the band-page dialogs | #C8CDD5 | #A9AAAC |
| Muted text | #5F6166 | Grey #636466 |
| Shadows and overlays | rgba(34,48,66) / rgba(20,35,55) | rgba(38,38,39) (Ink) |
| Menu hover and current item | White 12% layer | Ink 22% layer (the white layer was 4.49:1) |
| Login art overlay | Twilight to Twilight-deep | Grey 55% fading to Ink at 40% (Saffron text on plain Grey is only 2.8:1) |
| Login heading and brand word | Twilight | Grey |

Unchanged brand colours: Saffron (accents, primary buttons, focus ring, current stop), Spring Green (approved, done, Approve button), Burgundy (rejected, Reject button), Oyster tint (closed pill), Saffron / Green / Burgundy tints for waiting / approved / rejected.

### 16.3 Every blue hit

**Employee, HOD and login: all changed (0 left).** Search over `colony.css`, `colony.js`, `core.js`, `pages.js`, `colony.jsp`, `login.jsp`, `portal.jsp`, `accessDenied.jsp`: 0 hex or rgb blues. In the browser, every computed colour of every element on the Employee and HOD pages and on the login page (text, fill, border, outline, gradient, shadow) is scanned: **0 blue**, at 1440 and 390 px (the check fails the build if one appears).

| Hit | Was | Now |
|---|---|---|
| `portal.css` 21 `--twilight` #446183 | used by band, dialogs, login | still defined for the admin shell; overridden to Grey on `body.cp` and `body.login-body` |
| `portal.css` 66 `--band-end` #2F4A68 | band gradient end | deleted |
| `portal.css` 70 `--cp-tw-tint` #EAF0F6 | in progress tint | `--cp-tint` #EEEEF0 |
| `portal.css` 77, 78, 79 `--cp-track` #DCE0E6, `--cp-stop` #8E939B, `--cp-btn-line` #C6D2E0 | route line, stop outline, button outline | #DDDDDF, #8A8A8C, Grey tint #A9AAAC |
| `portal.css` 68 `--cp-line` #E2E4E8 | card lines | #DDDDDF |
| `colony.css` (19 lines) | `var(--twilight)`, `var(--band-end)`, `rgba(var(--shadow-rgb))` | `var(--grey)`, Grey, `rgba(var(--ink-rgb))` |
| `portal.css` login rules | `.login-art` gradient, `.login-form h2`, `.login-top .brand` | Grey and Ink |

**Out of scope, kept (admin shell, as decided, not failures):** `portal.css` lines 21 `--twilight` #446183, 29 `--twilight-dark` #31465E, 30 `--twilight-deep` #223042, 49 `--twilight-t25` #D0D8E0, 62 `--twilight-rgb` 68, 97, 131, 63 `--shadow-rgb` 34, 48, 66; used by the Super Admin and Helpdesk sidebar gradient, primary buttons, links, table headers and toasts (48 lines of `portal.css`).

**Kept because it is imagery, not UI colour (please decide, see question 2):**
- The login page photograph `images\colony.jpg` (sky is blue).
- The existing login header logo `images\jindal_logo_crop.png` (its own colours).
- The admin sidebar logo.

### 16.4 Logo: not installed yet

`jindal-steel-logo-transparent.png` and `colony_portal_v7_reference.html` were **not on this PC** (searched the project folder, Downloads, Desktop, Documents, Pictures). The header is wired and tested for the logo but shows the existing "JS" mark until the file is placed:

- Place the PNG at **`src\main\webapp\assets\img\jindal-steel-logo-transparent.png`** (the folder exists and is empty) and rebuild, or drop it into the deployed `webapps\jindal-portal\assets\img\`. `colony.jsp` shows the logo only when the file exists, so there is never a broken image.
- When present: white card (`#FFFFFF`, radius 12 px, padding 6 px 10 px, height 44 px desktop / 36 px phone), the image unchanged (height set only, width automatic; no recolour, stretch, rotation, stroke or new swoosh), `alt="Jindal Steel logo"`, "Colony Portal" in white beside it with a 22 px gap (at least the "J" height of clear space). `browser-check.ps1` verifies all of this at both widths as soon as the file exists (card colour, radius, height, alt text, image loaded, white text); today it verifies the "JS" fallback.
- Because the supplied logo is a PNG, "keep the logo as supplied" wins over "no blue": any blue inside the logo image stays.
- I did **not** use `jindal_logo.png` for the header, as instructed.
- The v7 reference was not available, so the layout was not compared with it; only the colour and logo rules of the prompt were applied.

### 16.5 Contrast (Employee, HOD and login; 49 pairs; text 4.5:1, graphics 3:1)

**48 passed first time; 1 failed (current menu item 4.49:1) and was fixed (now 7.32:1). Every pair passes.**

| # | Pair | Ratio | Result |
|---:|---|---:|---|
| 1 | Hero heading, logo text, Log out: White on Grey #636466 | 5.92 | Pass |
| 2 | Hero text (95% white) on Grey | 5.53 | Pass |
| 3 | Menu item (92% white) on Grey | 5.34 | Pass |
| 4 | User role line (90% white) on Grey | 5.19 | Pass |
| 5 | **Current / hover menu item: White on Ink 22% over Grey (#565658)** (was White 12%: 4.49) | **7.32** | **Fixed, pass** |
| 6 | Phone menu sheet: White on Grey-dark #4F5052 | 8.07 | Pass |
| 7 | Logo mark, avatar, "New" tag, Saffron buttons, stop number, login Sign in: Ink on Saffron #F47920 | 5.47 | Pass |
| 8 | Ticket label and facts, meta, tile text, hints, news meta, login heading and links: Grey on White | 5.92 | Pass |
| 9 | Body text: Ink on White / on page #F3F3F4 | 15.12 / 13.63 | Pass |
| 10 | Section heading and sub-text, profile label: Grey on page #F3F3F4 | 5.34 | Pass |
| 11 | Pill, message bar, white button hover: Grey on tint #EEEEF0 | 5.11 | Pass |
| 12 | Waiting (pill, bar, age tag, stat): dark brown #6B3510 on #FDEEE2 | 8.64 | Pass |
| 13 | Approved: dark green #22531C on #E6F4E3 | 7.93 | Pass |
| 14 | Rejected: Burgundy on #F5E8E8 | 6.28 | Pass |
| 15 | Closed: Oyster-dark on #F1EEE8 | 7.18 | Pass |
| 16 | Route label rejected, modal error, login Fire Help: Burgundy on White | 7.50 | Pass |
| 17 | Stop tick: Ink on Spring Green; Approve button | 5.96 | Pass |
| 18 | Stop X, Reject button: White on Burgundy | 7.50 | Pass |
| 19 | "You are here" tag: White on Ink | 15.12 | Pass |
| 20 | Dialog primary button and toast: White on Grey / on Grey-dark | 5.92 / 8.07 | Pass |
| 21 | Login brand "Colony": Saffron-dark on White | 6.59 | Pass |
| 22 | Login Health Centre: Spring-dark on White | 5.87 | Pass |
| 23 | Login art, "WELCOME TO" and "Portal": Saffron on the rendered Ink overlay (measured on the screenshot pixels, worst case) | 5.47 | Pass (was 3.47 with the first overlay; darkened) |
| 24 | Login art: White on Ink | 15.12 | Pass |
| 25 | Tile icons on tints (non-text 3:1) | 5.11 to 8.64 | Pass |
| 26 | Future stop outline #8A8A8C vs White (non-text) | 3.45 | Pass |
| 27 | Focus ring: Saffron 3 px with an Ink hairline (vs White 15.12) or a White hairline on the Grey band (5.92); Saffron vs Ink 5.47 | | Pass |

### 16.6 Tests (test copy, port 8090, final WAR)

- `mvn clean package` succeeded.
- `tests\api-tests.ps1`: **539 passed, 0 failed** (`tests\results-20261105-143743.md`).
- `tests\browser-check.ps1`: **168 passed, 0 failed** (`tests\browser-results-20261105-144014.md`) at 1440 px and 390 px: no console errors, 0 px horizontal overflow, solid Grey band (`rgb(99,100,102)`, no gradient), page `rgb(243,243,244)`, 0 blue computed colours on the Employee, HOD and login pages, plus all earlier layout and role checks. 2 new checks per viewport (login no-blue) and the no-blue scan inside the layout check.

### 16.7 Screenshots

`tests\screenshots\brand-colours\before\` (previous WAR, 22 files) and `\after\` (58 files), each at `-desktop` and `-phone`: `login`, and for `v4-hod`, `v4-qemp` (before) / `v4-hod`, `v4-qemp`, `v4-emp`, `v4-newemp` (after): `home`, `requests`, `news`, `profile`, HOD `queue` and `decided`. **No logo close-up:** the logo file is not installed yet (16.4); it will be added once the file is in place.

### 16.8 Deliverable and questions

- **WAR: `target\jindal-portal.war`, SHA-256 `04AE401B55F4DCF69B0BF5A0FCBE4811FF9497E38A86911CFD14B7BD336F39E1`.**
- Deploy: `deploy-tomcat9.ps1 -SkipBuild` as Administrator. Assets carry `?v=20261105a`.
- Rollback: `backups\before-brand-colours-20261105-121712\` or the previous WAR (B836BB3C...).

Questions:
1. Please copy `jindal-steel-logo-transparent.png` and `colony_portal_v7_reference.html` into the project folder; I will install the logo, take the close-up and compare with v7 (a new WAR will be needed).
2. The login photograph has blue sky and the login logo carries its own colours. Keep both, or should I desaturate the photo (CSS grayscale) and use the new logo on the login header too?
3. The in-progress status is now a neutral Grey tint (there is no blue). Is that acceptable, or should "With HAC" use Moss Green or Dark Peach?


### 16.9 Follow-up (5 November 2026): logo installed, login logo, decisions

| # | Decision | Done |
|---|---|---|
| 1 | Install the logo | `src\main\webapp\assets\img\jindal-steel-logo-transparent.png` is present: **25,557 bytes** (identical to `D:\Downloads\jindal-steel-logo-transparent.png`), 360 x 175 px, transparent, colours Grey, Saffron and Green (no blue). It is inside the WAR (25,557 bytes). It is used as supplied: only the height is set, the width follows. |
| 2 | Same logo in the login header | `login.jsp` now uses it (`alt="Jindal Steel logo"`, 44 px high, 91 x 44 px shown) in place of `jindal_logo_crop.png`. The photo and the Grey / Ink overlay are unchanged. The admin sidebar logo is unchanged. |
| 3 | "With HAC" pill | Kept neutral: **Ink text on the Grey tint #EEEEF0** (was Grey text), contrast ****. The In progress message bar uses the same pair. No Moss Green or Dark Peach. |
| 4 | Verify the logo renders | See below. |

**Header logo, verified at 1440 px and 390 px (browser check, every Employee and HOD role):** white card `#FFFFFF`, radius 12 px, padding 6 px 10 px, card height **44 px desktop / 36 px phone**, image 66 x 32 px (desktop) and 49 x 24 px (phone) of 360 x 175, `alt="Jindal Steel logo"`, image loaded (no broken image), "Colony Portal" in white beside it. The user block stays on the first row of the header on desktop (I tightened the header spacing so the six HOD menu items fit with the wider logo). **Login logo:** present, loaded, natural 360 x 175, aspect ratio matches (2.057).

**Tests (test copy, port 8090, final WAR):** `api-tests.ps1` **539 passed, 0 failed** (`tests\results-20261105-172636.md`); `browser-check.ps1` **170 passed, 0 failed** (`tests\browser-results-20261105-172900.md`): no console errors, 0 px horizontal overflow, 0 blue, logo and in-progress pill checks included. The comparison with `colony_portal_v7_reference.html` is still **not done: that file is not on this PC** (only the logo was copied).

**Screenshots:** `tests\screenshots\brand-colours\logo-before-header-desktop.png`, `logo-before-header-phone.png`, `logo-before-login-desktop.png`, `logo-before-login-phone.png` (previous build: "JS" mark and old login logo) and `logo-after-header-desktop.png`, `logo-after-header-phone.png`, `logo-after-login-desktop.png`, `logo-after-login-phone.png` (close-ups at 2x). Full-page sets: `before\` (22 files) and `after\` (58 files).

**Backups:** `backups\before-brand-colours-20261105-121712\` (first change) and `backups\before-brand-colours-20261105-150132\` (this change: `login.jsp`, `colony.jsp`, `portal.css`, `colony.css`, `browser-check.ps1`, this report). No DB, role, business-logic or Super Admin change.

**Final WAR (replaces 04AE401B... of 16.8): `target\jindal-portal.war`, SHA-256 `783732F2A5F967FFD1C2242CA1ED33FB005A6203DC24A396F1A4598E75D090B4`.** Deploy with `deploy-tomcat9.ps1 -SkipBuild` as Administrator (assets carry `?v=20261105b`). Section 16.4 ("Logo: not installed yet") and question 3 of 16.8 are superseded by this section.


## 17. Super Admin fixes, part A (12 November 2026)

Backup before the change: `backups\before-superadmin-fixes-20261112-120801\`. **No live DB change.** Parts B (users, engineers), C (complaints) and D (tracker emails) are not started: plan and exact SQL come first, as agreed.

### 17.1 What changed

| # | Request | Done |
|---|---|---|
| 1 | Remove "Request status overview" from the dashboard | Removed from the **Super Admin view** (`d.view = all`). Helpdesk, HOD and employee dashboards keep it (you asked for Super Admin only). Request queues and Recent activity stay. |
| 2 | Allotment Screen: Total, Bache hue (Vacant), Bahar hue (Vacated) | Three boxes at the top of the screen, refreshed after every allot or vacate. **Total flats** = flats not deleted. **Vacant (remaining)** = flats with no allotment in force (`is_allocated = 0`); the Total box also shows how many are occupied. **Vacated (moved out)** = closed allotment records (`is_allocated = 1`). New read-only endpoint `GET /api/allotments/summary` (Super Admin only, 403 for others). On the test copy: 1,269 / 315 / 481. |
| 3 | Manage Accommodation edit does not edit | **I could not reproduce a failure.** The edit saves in the browser test (open Edit, Save, "Quarter ... updated") at 1440 and 390 px, and every live quarter's rent, area and year pass the form's rules. The edit only covers description, rent, built-up area, year of construction and civil in-charge. If you tried to change something else (quarter name, tower, floor, photo, booked flag) it is not editable. See question 1. |
| 4 | Complaint View shows only the complaint; edit separate | **View is now read-only** (no assign / progress / resolve panel). A separate **Manage** button on the Maintenance / Service rows (pending or engineer assigned), and a **Manage complaint** button at the bottom of the View window, open the actions. |
| 5 | Log out in red | The button was already Burgundy (the brand red). It is now solid Burgundy, bold, with a shadow and a Burgundy border instead of the faint white outline. No bright red, as agreed. |
| 6 | Pending in light red across Super Admin | Pending is now **light Burgundy**: badges, Pending / Open / Awaiting KPI cards, Pending bars on the dashboard and reports, the open part of the complaints chart (legend updated). Rejected is now a **solid Burgundy** badge with white text, so it never looks like Pending. Employee and HOD pages keep their own Saffron "waiting" tint. New variables `--burgundy-t15` #EBE3E4 and `--burgundy-t50` #BEA2A4. |

### 17.2 Contrast

| Pair | Ratio | Result |
|---|---:|---|
| Pending badge and KPI card: Burgundy-dark #613638 on #EBE3E4 | 7.95 | Pass |
| Rejected badge, Log out: White on Burgundy #7C4548 | 7.50 | Pass |
| Allotment boxes: White on Grey; Ink on Spring Green; Ink on Moss Green | 5.92 / 5.96 / 5.45 | Pass |
| Pending bar (non-text): Burgundy outline vs White | 7.50 | Pass |

### 17.3 Tests (test copy, port 8090) and WAR

- `mvn clean package` succeeded.
- `api-tests.ps1`: **544 passed, 0 failed** (`tests\results-20261112-121258.md`); 5 new checks (summary equals SQL, 403 for HOD, employee and helpdesk, flat edit with no id gives 400).
- `browser-check.ps1` (Super Admin, Employee, HOD, Helpdesk): **134 passed, 0 failed** (`tests\browser-results-20261112-121528.md`) at 1440 and 390 px, no console errors, no overflow. New checks: dashboard has no overview, Pending cards are light Burgundy, Log out is Burgundy, three Allotment boxes, complaint View has no action panel and Manage has one, quarter edit saves.
- Screenshots: `tests\screenshots\superadmin-fixes\after\`.
- **WAR: `target\jindal-portal.war`, 5,141,117 bytes, SHA-256 `2B2C894866F87EA76E8BD2EB7FDA893F16253D1FD93E91672D8D869A9CE19FD8`** (identical to the WAR the tests ran on). Assets carry `?v=20261112a`.

### 17.4 Questions

1. **Manage Accommodation edit:** what exactly did you try to change when it failed, and what did the screen say? Which fields should it edit (the old portal's screen listed more)?
2. **Vacated:** is "closed allotments" (481 here) the number you meant, or "quarters that are empty because someone left" (a smaller number)?
3. **Complaints page vs Maintenance page:** the Manage button is on Maintenance / Service. Should it also be on the Complaints register?


### 17.5 Part A, follow-up (12 November 2026): your answers

**1. Manage Accommodation edit: field audit (test copy, no failure reproduced).** The original app's source folder (`D:\Downloads\cmp-Angul-New`) is no longer on this PC, so the field list comes from the live `flat` table (14 columns), the hierarchy maps and `DATABASE_MAPPING.md`. `tests\flat-field-audit.ps1` tries every field as Super Admin through `POST /api/registers/flat`, compares the database before and after, and restores every value (restored: yes).

| Field | In the edit screen | HTTP | Server message | Saved |
|---|---|---:|---|---|
| description | yes | 200 | success | **yes** |
| rent | yes | 200 | success | **yes** |
| built-up area (`buildup_area`) | yes | 200 | success | **yes** |
| year of construction (`year_costruction`) | yes | 200 | success | **yes** |
| civil in-charge (`incharge_civil`) | yes | 200 | success | **yes** |
| quarter name (`flat_name`) | **no** | 200 | success | **no** |
| tower | **no** | 200 | success | **no** |
| floor | **no** | 200 | success | **no** |
| construction done (`costruction_done`) | **no** | 200 | success | **no** |
| booked flag (`isBooked`, opposite value sent) | **no** | 200 | success | **no** |
| last painted date | **no** | 200 | success | **no** |
| photo (`flat_image_path`, `flat_file_name`) | **no** | 200 | success | **no** |

- **The five fields you already have all save**, in the browser test as well (Edit, Save, "Quarter ... updated"), and the validation messages work: rent "abc" gives 400 "Rent must be a number such as 1500 or 1500.50."; area "-5" gives 400 "Built-up area must be a number such as 850 or 850.5."; year "20x4" gives 400 "Year of construction must be a four-digit year."; a 300-character description gives 400 "Description must be 255 characters or fewer."
- **The seven other fields do not save because the screen has no input for them and the server ignores them.** There is no error on screen. The server answers **200 "success"** even though it changed nothing; that reply is misleading and is a defect to fix together with the missing fields.
- Live data: all 1,269 quarters have the five editable fields in a valid format; `costruction_done` is filled for all 1,269, photo for 1,016 (the earlier mapping notes say these are NULL or the text 'null'), last painted for 116, booked for 944.
- Not changed, as you asked: the five working fields stay exactly as they are. Tower and floor live in map tables (`floor_flat_map`, `tower_floor_map`), so moving a quarter needs care; the booked flag is also set by Book / Vacate, so editing it by hand can contradict the allotment records.

**2. Allotment Screen boxes.** The third box is now **"Allotment closed (history)"** (481 on the test copy). Each box has its own one-line tooltip: Total "All quarters (flats) in the colony."; Vacant (remaining) "Quarters (flats) that are empty now: no allotment in force." (315); Allotment closed "Allotment records closed in the past (history); one quarter can have several. This is not a count of quarters."

**3. Complaints register.** The **Manage** button is now on the Complaints register too, for the Super Admin and for Helpdesk (the same people who see it on Maintenance / Service; employees and HODs have no complaints register any more). View stays read-only. The server still decides which actions each person may take.

**Final Part A WAR (replaces `2B2C8948...` of 17.3): `target\jindal-portal.war`, SHA-256 `4AFB1FF3E93747A9EA94C260F03B5802C5D20E176A52AAB83AEF38FC44E9F3D0`**, identical to the WAR the tests ran on.
- `api-tests.ps1`: **544 passed, 0 failed** (`tests\results-20261112-124539.md`).
- `browser-check.ps1`: **180 passed, 0 failed** (`tests\browser-results-20261112-124834.md`), Super Admin, Employee, HOD and Helpdesk at 1440 and 390 px; new checks cover the renamed box and tooltips, and View / Manage on both the Maintenance and the Complaints register.
- Assets carry `?v=20261112b`. No live DB change. Deploy is yours to confirm.

**Question for you:** which of the seven missing fields do you want editable in Manage Accommodation (quarter name, tower, floor, construction done, booked flag, last painted date, photo)? I would also make the server answer 400 for fields it does not accept instead of "success".


### 17.6 Section 17.5 updated (12 November 2026, after the follow-up; test copy only)

**Editable in Manage Accommodation now (8):** description, rent, built-up area, year of construction, civil in-charge (as before) plus **construction done**, **last painted date** and **photo**. **Read-only (no input on the screen, server answers 400): quarter name, tower, floor, booked flag.** Backup: `backups\before-part-a-followup-20261112-135710\`.

| Rule | How it works |
|---|---|
| Construction done | Text up to 100 characters (letters, digits, space and `. , / ( ) & ' -`); live value is "NA" for all quarters. Saved only when sent. |
| Last painted date | Date picker, stored as a date at 00:00:00 like the live rows; a future date or a non-date is refused (400). Empty clears it. Saved only when sent. |
| Photo | JPG or PNG up to 2 MB (type read from the file's first bytes, not its name). Stored under `documents.basePath` as `YYYYMM/flat-<id>-<time>.png|jpg`; **only the path** and the file name go to `flat_image_path` / `flat_file_name`, nothing binary in the database. A new endpoint `GET /api/registers/flat-photo?id=` (Super Admin) serves it; the Allotment Screen quarter picture now uses it. No photo selected means the current photo is kept. |
| Any other field | **HTTP 400 naming the field**, for example "The field 'name' cannot be edited here. Editable fields: ...". The same for an unknown file field. Nothing is ignored silently and nothing is saved when a field is refused (a photo sent together with a refused field is not stored either). |
| Safety | One `UPDATE` with `PreparedStatement`; if it fails or no row matches, the stored photo file is deleted again. The five older fields behave exactly as before (an empty value clears it); the three new fields change only when they are sent. |

**Tests (test copy, port 8090), final WAR `target\jindal-portal.war`, SHA-256 `DF430E04680ED62CCB82EFDBA4F83B45D422D8659950EAA61B7176EB37342897`:**
- `flat-field-audit.ps1` (rewritten with an Expected column): **13 of 13 fields behave as expected**: description, rent, built-up area, year, civil in-charge, construction done, last painted date and photo save (200) and read back; name, flatName, towerId, floorId and isBooked are refused with 400 naming the field and the database unchanged; every value restored. Validation answers: rent "abc", area "-5", year "20x4", future date, date "abc" and a 300-character description all give 400 with a clear message.
- `api-tests.ps1`: **579 passed, 0 failed** (`tests\results-20261112-140232.md`); 35 new checks: each of the 3 fields saves and reads back, the older five-field edit leaves the three new values untouched, non-image / GIF / over 2 MB photo and bad dates give 400, hod / employee / helpdesk get 403 (edit and photo), 11 read-only or unknown field names (`name`, `flat`, `flatName`, `flat_name`, `tower`, `towerId`, `floor`, `floorId`, `booked`, `isBooked`, `foo`) each give 400 with the field name and change nothing, a refused field with a photo stores nothing, the quarter is restored.
- `browser-check.ps1`: **180 passed, 0 failed** (`tests\browser-results-20261112-140926.md`), all roles at 1440 and 390 px: the edit screen has exactly the 8 inputs (no name, tower, floor or booked input), the photo chooser accepts only PNG and JPEG, Edit then Save shows "Quarter ... updated", and the three values read back (construction done, date, photo served as image/png).
- No live DB change; deploy is yours to confirm.

## 18. Part B plan: users and engineers (PLAN ONLY, nothing built, nothing executed)

### 18.1 What the data says about the missing emails (live, read-only)

The portal shows exactly what `user.email` holds, so there is no display bug: the data is missing.

| Measure | Count |
|---|---:|
| Users not deleted | 10,429 |
| `email` is NULL | **7,638** (73%) |
| `email` is the placeholder "0" (no "@") | **1,723** |
| **Users with no usable email** | **9,361 (90%)** |
| of the 7,638 NULL: login id (`user_id`) looks like an email | **7,629** (9 have none) |

By role (a user with two roles counts in each): ROLE_USER 7,021 of 9,803 have no email; ROLE_HOD_APPROVER 11 of 12; ROLE_HELPDESK 1 of 1; ROLE_SUPERADMIN 0 of 1; no role at all 607 of 614. Other facts that affect the plan: **137 employee codes occur more than once** among live users (130 with two active rows), and **all 10,427 stored passwords are plain text** (0 BCrypt; the login accepts both).

### 18.2 Plan

1. **Emails (data fix, your approval first).** Fill the missing email from the login id where the login id is an email. Preview with a SELECT, back up the user table first, change nothing else. The tracker emails of Part D will go to these addresses, so wrong ones would send mail to the wrong place; employees can already correct their own email in Profile. Exact SQL in 18.3.
2. **Add new user** (Manage User, "Add New" button, a window like the original's User Registration Form). Fields: first name*, last name*, email, employee code*, company*, location*, designation*, department*, date of joining*, date of grade, gender, marital status, role*, mobile*, phone, ext no, HOD login id* (HOD name filled automatically from that login id), password*, repeat password*, photo. Company (1 value: JSPL), location (1: Angul), designation (44) and department (110) come from their master tables. Server checks: required fields, lengths and formats, employee code unique among live users (today 130 codes are already duplicated), HOD login id must exist, email format. One transaction inserts the `user` row (status active) and its `user_roles` row. Photo stored like profile photos (`YYYYMM/...`, path only). **No new column or table.**
3. **Full edit screen** (replaces the six-field edit): the same fields as Add except employee code, which stays fixed, plus status Active / Deactivated and the role. Name is split into first and last name (the original screen has both). Same validations, one `UPDATE`, Super Admin only, 403 for others.
4. **Engineers.** I have not received the Edit engineer screenshot, only the user screens. Today the engineer record has name, department, designation, location, company, email and contact (the whole `engineer` table). Please send the screenshot; anything beyond those seven fields (for example the plumber / electrician category from Part C) needs a column or a mapping and will come with its own SQL for your approval.
5. **Excel.** The build has no Excel library. Option A (recommended): real `.xlsx` through Apache POI (one new dependency, about 8 MB more in the WAR, needs internet once for the build). Option B: CSV saved as UTF-8, which opens in Excel, no new dependency. Either way: **Download** users (current filter) and the five lists of the original screenshot (Company, Location, Designation, Department, User Role); a downloadable **template** with the exact columns and a sheet of allowed values; **Upload**: a preview first ("will add 12, update 3, reject 2 with the reason per row"), then Confirm; rows matched by employee code (existing: update the profile fields, never the password; new: add), 2,000 rows at most, an error list to download. Nothing is stored for the upload except the users themselves.
6. **"tat ka option"** (from your list): I could not tell what it is. My guess is "turn-around time" for complaints, which belongs to Part C. Please tell me if you meant something else.

### 18.3 Exact SQL (text only, not executed; no DDL is needed for Part B)

```sql
-- 1. Preview: how many users would get an email (run first, read-only)
SELECT COUNT(*) AS would_change
FROM user
WHERE is_deleted = 0
  AND (email IS NULL OR TRIM(email) = '' OR email NOT REGEXP '^[^ @]+@[^ @]+[.][^ @]+$')
  AND user_id REGEXP '^[^ @]+@[^ @]+[.][^ @]+$';
-- today: 7,629 NULL + the "0" placeholders whose login id is an email (count shown by the preview)

-- 2. Backup first (outside SQL): mysqldump --single-transaction cmpdb_anguldb user > backups\before-email-fill\user.sql

-- 3. The change (run only after your approval, in one transaction)
START TRANSACTION;
UPDATE user
   SET email = user_id, modify_by = 'email-fill', modify_date = NOW()
 WHERE is_deleted = 0
   AND (email IS NULL OR TRIM(email) = '' OR email NOT REGEXP '^[^ @]+@[^ @]+[.][^ @]+$')
   AND user_id REGEXP '^[^ @]+@[^ @]+[.][^ @]+$';
-- check ROW_COUNT() equals the preview, then COMMIT; otherwise ROLLBACK;

-- 4. Undo (from the backup, only if you ask): restore the email column of the affected users from backups\before-email-fill\user.sql
```

New user insert (built by the server, shown for review; all values bound as parameters):
```sql
INSERT INTO user (first_name, last_name, name, email, emp_code, user_id, password, company_fk_id, location_fk_id, designation, designation_fk_id,
                  department, department_fk_id, DOJ, DOG, gender, marital_status, mobile, phone, ext_no, hod_emailId, hod_name, image_path,
                  user_status, is_deleted, created_by, created_date)
VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, 0, 0, ?, NOW());
INSERT INTO user_roles (role_fk_id, user_fk_id) VALUES (?, ?);   -- same pattern the Manage User role assignment already uses
```

### 18.4 Decisions I need before starting Part B

1. **Password for new users:** BCrypt (safer; the login already accepts it) or plain text like the 10,427 existing ones? I recommend BCrypt. Should an uploaded sheet contain a password, or should the portal generate a temporary one and show it once?
2. **Login id (`user_id`) of a new user:** the email (the HOD matching uses it) when an email is given, otherwise the employee code. OK?
3. **Employee code:** fixed after creation (as I planned), or editable?
4. **Excel:** option A (.xlsx, needs the POI dependency and internet once) or option B (CSV)?
5. **Duplicates:** the 130 duplicated employee codes: leave as they are, or list them for you to clean?
6. **Email fill:** approve the fill from the login id (preview count first), or leave the emails to the employees?
7. Please send the Edit engineer screenshot, and tell me what "tat" means.


### 18.1 (update) Part B step 1: delivered on the test copy (12 November 2026; not deployed, live DB not written)

Backup before any change: `backups\before-part-b-step1-20261112-141935\` (UserServlet, LoginServlet, RoleRepository, pages.js, core.js, portal.css, 4 JSPs, api-tests.ps1, browser-check.ps1). Test WAR `target\jindal-portal.war`, **SHA-256 `6AF485D056044CDE02141A4F87D4B84FB12D1272CA0350996C8A9977ECB7FFBC`**. Cache-bust is now `?v=20261112d`. No schema change was needed.

**What was built (Super Admin, Manage User)**

| Item | Behaviour |
|---|---|
| Add New | Window with first / last name, employee code, email, mobile, phone, extension, designation and department (master lists), joining date, grade date, gender, marital status, HOD login id, role. Required: code, first and last name, mobile, designation, department, joining date, HOD login id. Employee code unique among live users (409), login id = email if given else employee code (409 if used), HOD login id must be an active employee (400), email format (400). One transaction inserts `user` + `user_roles`. A **temporary password (10 characters) is generated, stored as BCrypt and shown once** with a Download CSV button. Super Admin cannot be granted here. |
| Full edit | Replaces the six-field edit. Employee code, login id and password are not editable. Edits first / last name, email, mobile, phone, extension, designation, department, dates, gender, marital status, HOD login id, **status Active / Deactivated and role checkboxes**. Only the fields sent are changed. One transaction. You cannot deactivate yourself or remove your own Super Admin role (409). |
| Login | BCrypt and plain-text passwords both work (`$2a/$2b/$2y` are checked as BCrypt, everything else compared as before). Existing passwords are never read, changed or hashed by any new code. **A deactivated user cannot log in** (message "Your account is deactivated") and an open session of a user deactivated meanwhile is refused at the next request. |
| CSV | **Template** (header + example row), **Download CSV** (current search / role filter, no password column), **Upload CSV**: choose file, **preview** (rows to add / update / unchanged / rejected with the reason per row, nothing saved), then **Confirm** (the same file is re-checked and applied in one transaction; rejected rows are skipped). Matched by employee code; a blank cell on an existing employee leaves the value unchanged; a `password` column is refused; Super Admin role cannot be set; 2,000 rows and 2 MB at most; cells starting with `= + - @` are exported with a leading quote and the quote is removed on upload. Employee codes that exist on more than one live record are rejected with a message (never touched). |
| Duplicate employee codes | Read-only report in Manage User > Reports and as CSV: 137 codes, 130 with more than one active record. No row is changed or deleted. |
| Email fill preview | Read-only (SELECT only) in Manage User > Reports; the UPDATE is **not** built into the portal and was not run anywhere. |

**Email fill preview, live database (read-only SELECTs on `cmpdb_anguldb`, nothing changed)**

| Measure | Count |
|---|---:|
| Users not deleted | **10,429** |
| Email empty (NULL) | **7,638** |
| Email is the placeholder "0" (the only placeholder value) | **1,723** |
| **No usable email (total)** | **9,361** |
| Of the 7,638 empty: login id is an email | **7,629** |
| Of the 1,723 "0": login id is an email | **38** |
| Would be filled from the login id | 7,667 |
| Would still have no email afterwards | 1,693 |

Sample of 20 empty-email rows and 20 "0" rows (login id to email) is in the Reports window and was sent to the owner in the delivery message. Some login ids are dummy addresses (for example `someone@dummy.example`); the UPDATE needs the owner's approval and a backup of the `user` table first (SQL in 18.3).

**Tests (test copy, port 8090, built WAR above):** `api-tests.ps1` **664 passed, 0 failed** (`tests\results-20261112-143454.md`), 85 new checks in the section "Part B step 1": add happy path (stored values, BCrypt, role row, HOD name, login id), duplicate code 409, duplicate login id 409, bad email 400 (two forms), missing / unknown HOD login id 400, missing name / mobile, designation / department not in master, future date, markup, Super Admin role through Add New, 403 for hod / emp / helpdesk and without the CSRF header, no row created by any rejected request, login for the BCrypt user and for a plain-text user, wrong password refused, edit saves names / email / mobile / designation / dates / gender / marital status / roles, password and employee code untouched, edit validations (no role, unknown role, bad email / gender / date / designation), own Super Admin role 409, deactivation stops login and an open session (403), reactivation restores both, CSV template, export (no password column, formula guard), round trip (download then upload shows only "unchanged"), preview classes rows and writes nothing, confirm adds / updates / skips, a password column is refused, wrong file type / no file 400, 403 for non-admins, duplicate report = SQL, email preview counts = SQL, reports change no data. `browser-check.ps1` **190 passed, 0 failed** (`tests\browser-results-20261112-144539.md`, all roles, 1440 and 390 px): toolbar, Add New (temporary password dialog), full edit (status, roles, read-only employee code), CSV preview with Confirm shown and nothing saved before it, Reports window. Screenshots: `tests\screenshots\part-b-step1\`.

**Changes in existing behaviour the owner should know before deploying**
1. **101 deactivated users (status 1) on the live database currently can log in** because the old login never looked at the status. After this WAR they cannot. This is what "deactivated" means, but it is a change for those 101 accounts.
2. Designation and department must now come from the master lists. An unchanged legacy value on an existing employee is still accepted.
3. An existing test (HOD decision section) picked an arbitrary employee who was deactivated; its picker now takes active employees only (test change, not a product change).
4. Not built (not in this step): photo upload on Add New, emailing the temporary password, Excel `.xlsx`, engineers, the email UPDATE.


## 19. Parts C and D plan (13 November 2026): PLAN ONLY, nothing built, nothing executed

Status of the owner's list (message of 12 November): dashboard overview removed, allotment totals, Manage Accommodation edit, Burgundy pending/logout, Manage User add/edit/CSV/reports and the email fill are **done** (parts A and B step 1; the email fill ran on live with approval). Dashboard "Recent activity" and "Quick navigation" are removed in WAR 2595AF7B (test copy, not deployed). **Still open: Part B step 2 (Engineer), Part C (complaints), Part D (tracker emails).**

### 19.1 What I need from the owner before building
1. **Edit Engineer screenshot** was never received (only user and complaint screens). Today an engineer has 7 fields: name, department, designation, location, company, email, contact.
2. **"tat"**: I read it as turn-around time (complaint raised to solved, with a due time). Confirm or correct.
3. **Part D mail server**: SMTP host, port, security, sender address, user. The code has no mail library today. Credentials go into the external config file, never into the WAR or the report.
4. **"har ek tracker ki mail"**: confirm the stages that send mail (proposed: request submitted, HOD approved/rejected, HAC final approved/rejected, allotted) and who receives it (proposed: the employee; the HOD on submit).
5. **Complaint import**: confirm it should only update existing complaints, or also create new ones (proposed: both, with preview before confirm, matched on complaint ID).

### 19.2 Part C plan (complaints)
| # | Item | Change | Schema |
|---|---|---|---|
| C1 | Services/actions by category (plumber, electrical, carpentry, civil) | Category tabs and filter on Complaints and Maintenance; engineer list limited to the category of the complaint. Uses the existing `category`, `enggsubcategory`, `enggsubcat_category_map` tables. | none |
| C2 | Date for "Under Observation (25)", "Customer Not Available (26)", "Material Not Available (27)" | Date picker (required for these three statuses) and the date shown in the view and the list. Works with and without the column. | 1 column (SQL below) |
| C3 | Job card | Printable job card per complaint: complaint ID, employee, flat, category, sub-category, description, date, engineer, signature lines, Print button. Read-only. | none |
| C4 | Complaints CSV export / import | Template, Download (current filter), Upload with preview then Confirm, same pattern as Manage User. | none |
| C5 | TAT | After answer to 19.1(2). | to be decided |

Complaint View stays read-only; editing stays behind the existing Manage button.

### 19.3 Exact SQL (text only, NOT executed; run on live only after written approval, backup first)
```sql
-- Backup first (read-only dump): mysqldump --single-transaction cmpdb_anguldb complaint > backups\before-complaint-expected-date-<timestamp>\complaint.sql
ALTER TABLE complaint ADD COLUMN expected_date DATE NULL;   -- C2; existing rows stay NULL
```
On the test copy only the same ALTER may be run after a test-DB backup. No data UPDATE, INSERT or DELETE is part of C or D.

### 19.4 Part D plan (tracker emails)
- New dependency: JavaMail (`javax.mail` 1.6.2, about 0.6 MB; needs internet once for the build).
- SMTP settings in an external properties file (like the DB config). If the file is missing, mail is switched off and the portal works as today.
- Mail is sent after the status change is committed, on a background thread; a failed or slow mail never blocks or rolls back the request, and the failure is logged (no addresses or passwords in the log).
- Users with no usable email (3,963 live rows still empty) are skipped and counted in the log.
- Optional audit table, only if the owner wants a sent-mail history (not required):
```sql
CREATE TABLE notification_log (id BIGINT AUTO_INCREMENT PRIMARY KEY, accom_req_id INT, stage VARCHAR(40), to_emp_code VARCHAR(50), sent_at DATETIME, ok TINYINT(1), error VARCHAR(200));
```
- Tests on the test copy use a local capture server (no real mail leaves the PC).

### 19.5 Order of work after approval
B step 2 (Engineer) after the screenshot, then C1 to C4, then D, each with api-tests, browser-check at 1440 and 390 px, and the WAR SHA-256. Nothing is deployed by me.

## 20. Round 5 build (13 November 2026): Edit User, complaints, status e-mails

Built on the owner's "approve all" with these defaults: TAT = turn-around time in days; import = update existing complaints only; mails to the employee (and the HOD on submit). Nothing was run on the live database and nothing was deployed.

**WAR:** `target\jindal-portal.war`, SHA-256 `94B7084FD59F4296546210DCFDDFA25E6898BEB21081C653AAA2B6FD3AB83B06`, 5,194,975 bytes.
**Tests (test copy `cmpdb_anguldb_test`, Tomcat 8090):** API 699 passed / 0 failed (includes the new Round 5 checks and the e-mail checks against a fake SMTP sink); browser (headless Chrome, 1440 px and 390 px) 193 passed / 1 failed on the first run (helpdesk phone: category buttons did not wrap and widened the page), fixed, then admin + helpdesk re-run 98 / 0. The other roles were not re-run after that one CSS fix.

### 20.1 What changed
| Item | Change |
|---|---|
| Dashboard | "Engineer Assigned" card is Dark Peach, no blue card left (status badges "In Process" / "Engineer Assigned" are still Twilight blue; not asked). |
| B2 Edit User | New fields: Company and Location (master lists), HOD name (read-only, filled from the HOD login id). Role stays as the existing checkboxes, password stays out of the form, profile picture NOT built (needs a per-user photo endpoint; `user.image_path` convention exists). |
| C1 | Category buttons (All, Electrical, Carpentry, Plumbing, Civil) above the complaint register and Manage list. |
| C2 | For Under Observation (25), Customer Not Available (26), Material Not Available (27) a completion date is required (today or later). Stored in `complaint.expected_date`. If the column does not exist yet, the date is kept at the start of the comment text, so nothing breaks before the ALTER is run. |
| C3 | "Job card" button beside Manage (and in the complaint window) once an engineer is assigned. Opens a printable page: complaint no., date, category, subcategory, priority, status, description, employee name/code/e-mail/contact, accommodation, sub accommodation, tower, floor, flat, engineer name/designation/contact/e-mail, signature lines. |
| C4 | Super Admin: Template, Download CSV (respects tab, category, search), Upload CSV with preview then confirm. Matches by complaint number; editable columns engineer, work_progress, expected_date, comments, mark_solved; never creates complaints; closed complaints are rejected; max 500 rows. |
| C5 | TAT column (days; open complaints show days open so far and the due date), sortable; also in the detail and the CSV. |
| D | Status e-mails: accommodation submitted (employee + HOD), HOD approve/reject, HAC approve/reject, allotted; shifting review steps; complaint registered, engineer assigned, work status change (with expected date), completed. Asynchronous, never blocks or fails a request. No mail library exists offline, so a small SMTP client is built in (plain, STARTTLS or SSL, AUTH LOGIN). |

### 20.2 Files
Java: `api\Mailer.java`, `api\Notifier.java` (new); `api\ApiServlet.java`, `api\HodDecision.java`, `api\RequestReview.java`, `api\UserOps.java`, `servlet\ComplaintServlet.java`, `servlet\AccommodationRequestServlet.java`, `servlet\AllotmentServlet.java`, `servlet\UserAdminServlet.java`, `servlet\UserServlet.java`. Web: `assets\js\pages.js`. SQL: `sql\2026-11-13-complaint-expected-date.sql`. Tests: `tests\api-tests.ps1`, `tests\browser-check.ps1`, `tests\FakeSmtp.java` (test-only SMTP sink).

### 20.3 SQL for LIVE (not run; needs the owner's written go-ahead)
File: `sql\2026-11-13-complaint-expected-date.sql`. Both statements are additive.
1. Backup first: `mysqldump -u <user> -p --single-transaction cmpdb_anguldb complaint > complaint-backup-2026-11-13.sql`
2. `ALTER TABLE complaint ADD COLUMN expected_date DATE NULL;`
3. `CREATE TABLE IF NOT EXISTS notification_log (...)` (full text in the file; only for the e-mail history on the complaint window).
Rollback: `ALTER TABLE complaint DROP COLUMN expected_date; DROP TABLE notification_log;`
The portal needs no restart after the ALTER (it re-checks for the column).

### 20.4 Switching mail on (not required to deploy)
Without a settings file no mail is sent (nothing breaks). To switch on, create `C:\Program Files\apache-tomcat-9.0.123\conf\portal-mail.properties` (or point to another file with the JVM property `portal.mail.config` or the environment variable `PORTAL_MAIL_CONFIG`):
```
mail.host=<smtp server>
mail.port=587
mail.security=starttls   # starttls | ssl | none
mail.from=<sender address>
mail.username=<login, blank if none>
mail.password=<password>
```
The file is read on the next event after it appears; the password lives only in that file. From that moment real employees and HODs receive real mail, including mail for complaints changed by a CSV import. Employees without an e-mail on record are skipped (logged in `catalina` log).

### 20.5 Open risks
- Mail was tested only against a local sink, not a real SMTP server (TLS / AUTH path not exercised).
- The e-mail history screen only shows when `notification_log` exists.
- Status e-mails are not sent for engineers (the brief named the user's tracker only).
- Profile picture upload in Edit User was not built.
- The complaints CSV import applies row by row (each row its own transaction); a failed row is reported, earlier rows stay applied.

## 21. Side rail (Employee / HOD / New employee) and Super Admin round 6 (17 November 2026)

**Final WAR (test copy only, not deployed):** 5208991 FE240E890E3B7AC4B170C39668D40D22A8DC8F6522E3F74816E0A8996C2C3755 (size, SHA-256). Tests on the test copy: API 746 passed / 0 failed, browser 206 passed / 0 failed. Live DB and live Tomcat were not touched.

### A. Side rail
- New `assets/css/refs/ref-a.css` (cp- selectors, ported from the reference build), loaded by `colony.jsp` after `colony.css`. At 1111 px and wider the menu is a fixed Grey rail (248 px): logo card, then "Colony Portal", vertical menu (current page darker with a 3 px Saffron bar, HOD "New requests" with a Saffron count badge drawn from `data-count`), and at the bottom avatar, name, role and a full-width solid Burgundy Log out. No grey band on top; greeting top left, ticket top right; content max 1120 px. Below 1111 px the grey top band and hamburger sheet are unchanged.
- `colony.js`: only `paintMenu` changed (adds `data-count` for the HOD waiting count). The reference `colony.js` was not copied: the portal's version already uses the real API (field names remapped: none needed).
- `portal.css`: the global grey remap was reverted to `body.cp, body.login-body`, so Super Admin and Helpdesk keep the old Twilight blue.
- Real URLs in use (unchanged): logout `/logout`, login form `POST /login` with `empCode` and `password`, `X-Portal-Request: 1` on every POST (`AuthorizationFilter.CSRF_HEADER`).
- Not loaded: ref-b to ref-e, preview-data.js.

### B. Super Admin
1. **Manage User > Add New** is the original "User Registration Form": First/Last name, E-mail, Employee code, Password + Repeat Password (typed: BCrypt, 8-72 characters, must match; empty: generated temporary password as before), Gender, Marital status, Mobile, Phone, Ext, HOD Name (read-only, filled from the HOD e-mail through `GET /api/user-admin/hod`) and HOD E-mail ID, Company (JSPL preselected), Location, Designation, Department, Date of joining, Date of grade, Role (ROLE_USER, ROLE_SUPERADMIN, ROLE_HOD_APPROVER, ROLE_HELPDESK) and an optional profile picture (JPG/PNG up to 2 MB, validated before anything is written, stored like ProfileServlet after the user exists; a storage failure leaves the user created and says so). Backend: `UserAdminServlet.add`, `UserOps` (company/location validated on add, `ADD_ROLES`, `roleSet` with a list). CSV import still grants only USER, HOD_APPROVER, HELPDESK.
   - Master data checked on the test copy: 44 designations and 110 departments, none flagged deleted, all returned by the lookups; 1 company (JSPL) and 1 location. "Assistant Manager Associate" does not exist as one name (the list has "Assistant Manager" and "Associate").
2. **Asset Details > Add asset** (Super Admin): code (unique among live assets), name, category, description, unit type; asset and category mapping in one transaction (`RegisterServlet.addAsset`).
3. **Tabs:** every `.tab` is bold; the active tab has a Saffron tint background (`--saffron-t25`) with a Saffron underline.
4. **CSV buttons** removed from Complaints and Maintenance (endpoints kept). Accommodation Allotment and the Allotment Screen now have Upload CSV / Template / Download CSV: template `employee_code, flat_name, booking_date` (dd/mm/yyyy, empty = today); download = current / vacated / all allotments; upload = preview (nothing written), then confirm. Each confirmed row goes through `AllotmentServlet.bookCore`, the same code as the Allot button (the screen's `book` now calls it). Per-row errors are reported (unknown employee or flat, flat not vacant, no Final Approved request, employee already holds a quarter, duplicate employee or flat in the file).
5. **News Updates ticker** now sits above the page header on every Super Admin / Helpdesk page (`portal.jsp` + `paintNewsTicker` reading `api/news`); the dashboard-only copy was removed.

### Defaults I chose
- Date of grade is required in the Add form (as in the screenshot); the server still treats it as optional.
- HOD Name is read-only and not sent; `hodLoginId` (HOD E-mail ID) is what the server resolves.
- The "Vaccination" field mentioned in the brief was not built (not in the screenshot, no column).

### Not verified
- An allotment made through the new CSV upload was tested through the API only; the browser test opens the dialog but does not upload a file.
- 861-1110 px widths, and the photo upload from the Add form in a real browser.
- Live server: no live login or live data was used.


## 22. Excel import for accommodation allotments and assets (3 December 2026)

**What it does.** Super Admin only. *Manage Accommodation* and *Assets* each have **Import Excel** and **Excel template** buttons. The upload is a preview first (nothing saved); **Confirm** appears only when every row is valid, and then all rows are written in one transaction (all or nothing).

| Sheet | Row means | Rules |
|---|---|---|
| Accommodation | one allotment | Employee must be a portal user. Accommodation Type, Sub Accommodation, Tower, Floor and Flat Name must match an existing flat. **Allotted**: flat must be vacant, employee must hold no other quarter; inserts an in-force allotment (`is_allocated = 0`) and marks the flat booked. **Vacated**: history, needs a Vacant Date not before the Booking Date; inserts `is_allocated = 1`, flat unchanged. Re-uploading the same row is rejected. |
| Assets | one asset (and optionally one flat link) | Asset Code is the key: an existing code gets its name, description and unit type updated; a new code is added with its category. A Flat Name (with Quantity, default 1) adds or updates that flat's link in `flat_asset_map`. |

**Files.** `servlet/ImportServlet.java` (`/api/import/*`), `api/XlsxReader.java` (reads .xlsx with the JDK only; no pom change; a CSV saved from the sheet also works), templates in `WEB-INF/templates/`, `assets/js/pages.js` (`importBar`, `openExcelImport`), `portal.jsp` (`pages.js?v=20261203a`). `AllotmentServlet.PLACEMENT_FROM` is now package-visible (no behaviour change). Dates accept dd/MM/yyyy, yyyy-MM-dd or an Excel serial; 31/02 is rejected.

**Quarters (structure) import, added the same day.** *Manage Accommodation* also has **Import quarters** / **Quarters template** (`Structure_Import_Template.xlsx`, one row per flat: Accommodation Type, Sub Accommodation, Tower, Floor, Flat Name, optional Description, Rent, Built-up Area, Year of Construction, Civil In-charge). Missing accommodation, sub accommodation, tower and floor are created with their map rows (`acco_sub_acco_map`, `sub_acco_tower_map`, `tower_floor_map`, `floor_flat_map`, ids stored as text like the existing rows); a name already present under the same parent is reused (case-insensitive); a flat already in the same place is skipped; a flat name used anywhere else is rejected so flat names stay unique. New flats are vacant (`isBooked = 0`); a blank Description becomes the Sub Accommodation name. Same preview and all-or-nothing confirm. Import this sheet first, then allotments and assets.

**Not done on purpose.** It does not create employees, and it does not delete or replace the old colony data. Deleting needs a backup and your separate go-ahead.

**Tested on the copy `cmpdb_anguldb_test` only (never live):** a scripted run covering rejected rows, preview writes nothing, one bad row blocks the whole upload, Allotted and Vacated rows land correctly, re-upload rejected, assets add / update / link, a real .xlsx filled in Excel, 403/401/CSRF/404. `XlsxReaderTest` (2 tests) reads both templates. Browser check (admin, 1440 and 390 px): the import buttons, template links and dialog are present. Structure import on the copy: 23 scripted checks passed (bad rows, nothing written on preview or on an error, 4 new flats with their levels and map rows, reuse of existing parents, re-upload does nothing, then an allotment and an asset link into a brand-new flat). The existing browser check "allot-lists+waiting" fails on the copy after these test runs (cause not found; booking into a new-structure flat through the Allotment API works).
