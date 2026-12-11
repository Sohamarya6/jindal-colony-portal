# Database mapping: `cmpdb_anguldb`

Verified against the **live** database (MySQL 8.0.46 on `127.0.0.1:3306`) on 2–3 November 2026, using read-only queries. The SQL dump `colony_angul15102026.sql` was used only for comparison (engines, original table set) and was not re-imported. Credentials are in `src/main/resources/db.properties` and are not reproduced here.

The full column, index, engine and collation listing for all 48 tables is generated in **Appendix A**.

---

## 1. Facts that differ from the brief or the earlier report

| # | Finding | Evidence | Consequence in the portal |
|---|---|---|---|
| 1 | **`accommodation_allotment.is_allocated` is inverted.** `0` means the allotment is in force; `1` means it has been vacated. | Original `AccommodationServiceImpl.bookAccommodation` sets 0 and `vacantFlat` sets 1 with `vacant_date`. Live data has 984 rows with `0`, a booked flat and no vacate date, and 465 rows with `1`, 462 of them with a vacate date. Request status 8 matches `0` in 991 cases. | The earlier modernization treated `1` as current everywhere (profile, dashboard, complaint form, shifting form, inventory occupant, search, export). It is now fixed to `COALESCE(is_allocated,0) = 0`. |
| 2 | **`user.user_status = 0` means active; `1` means deactivated.** | Original `add-user.jsp` renders `userStatus==0` as the "Yes" (active) switch. 10,328 live users are 0, 101 are 1, and all four test accounts are 0. | The Active Users KPI counts `user_status = 0` (10,328, not 101). Manage User shows "Active" / "Deactivated". |
| 3 | `common_constant` also contains **28 Rejected** (type NULL). Ids 9 and 11 have type NULL. | `SELECT * FROM common_constant` | Labels are always joined from the table. 28 is not used by any live row. |
| 4 | `accom_request.req_id` is NULL in **all** rows. `shift_request` and `complaint` have no request-number column. | Counts | Request numbers are derived: `REQ<accom_req_pk_id>`, `SFTREQ<shift_req_pk_id>`, `CMP<complaint_pk_id>`. |
| 5 | 48 tables, not 47: `accom_request_backup_20261030_094149` (1,592 rows) exists. `accom_request` was recreated on 2026-10-30 09:41. | `information_schema.tables.create_time` | Left untouched and reported. Rows 2446–2449 were added after the backup (emp_code `<name>` ×2 and `10002095` ×2, status 1, `req_id` NULL); they are pre-existing data and were not changed. |
| 6 | **MyISAM** (non-transactional): `accom_request`, `complaintsubcatmap`, `news`, `shift_req_documents`, `category`, `department`, `designation`, `enggsubcat_category_map`, `enggsubcategory`, `helpdesk_cat_mapper`, `map_location_company`, plus the backup table. Everything else is InnoDB. | `information_schema.tables.engine`; identical in the original dump | No schema change, by decision. Multi-table writes use guarded single-statement updates on the MyISAM row plus explicit compensation (see `IMPLEMENTATION_REPORT.md` §6). |
| 7 | Only **2 declared foreign keys** exist: `complaint.complaint_closed_by → user.user_pk_id` and `complaint_documents.complaint_fk_id → complaint`. All other relations are by convention, and many FK columns are `varchar` holding numeric ids. | `key_column_usage` | Joins `CAST` where needed. The hierarchy maps have no indexes, so they are joined through grouped derived tables. |
| 8 | Every complaint category is mapped to helpdesk user `towncare` (15,831 of 15,831 complaints). | `helpdesk_cat_mapper` | Helpdesk "category" scope currently equals all complaints. The scope code is still enforced and tested with a deliberately unmapped category on the test copy. |
| 9 | **HOD matching uses the HOD's login id `user.user_id`, not `user.email`.** | Original `approver-dashboard.jsp`: `uName = user.username` (mapped to column `user_id`), rows shown when `item.hodName == uName`. Live: HOD `10001665` matches 32 requests and 51 team members by `user_id`, 0 by email. | Fixed (task 2): team scope now uses `user_id`. 8 of 11 live HODs have a team (only 1 did under the email rule). |
| 10 | **`req_by` / `shift_req_by` hold the employee's login id (`user.user_id`)**, not `user.email`. `user_fk_id` and `first_name` were left NULL by the original form. | `request-detail.jsp` posts `reqBy = newUser.username`; live: `req_by = user_id` in 1,443 of 1,548 matched rows (`= email` in 179); `shift_req_by = user_id` in 49 of 52; `user_fk_id` NULL in 1,594 of 1,596. | New requests (employee or Super Admin raised) are stored the same way. |
| 11 | The 4 review-action codes (2, 4, 5, 6) **already exist** in `common_constant`. | Original JSP option values; live table ids 1–28. | No data change needed (see §7). |

## 2. Status dictionary: `common_constant` (the only source of labels)

| id | name | type | Used by |
|---:|---|---|---|
| 1 | Pending By HOD | STATUS | accom_request, shift_request |
| 2 | Approved By HOD | STATUS | accom_request, shift_request (no live row has 2; old flow went 1 → 5) |
| 3 | Solved | STATUS | complaint |
| 4 | Rejected By HOD | STATUS | accom_request, shift_request |
| 5 | Final Approved | STATUS | accom_request, shift_request (awaiting allotment) |
| 6 | Reject By Admin | STATUS | accom_request, shift_request |
| 7 | Pending | STATUS | complaint |
| 8 | Alloted | STATUS | accom_request, shift_request (quarter booked) |
| 9 | Assign Engineer | NULL | complaint |
| 10 | Vacant | STATUS | request after a *temporary* vacate (original UI button "Temporary") |
| 11 | Permanent Vacant | NULL | request after a *permanent* vacate (original UI button "Permanent") |
| 12 | To assign the complaints | TYPE | helpdesk_task |
| 13 | To change the status | TYPE | helpdesk_task |
| 14 | To generate the job card | TYPE | helpdesk_task (no portal function) |
| 15 | To close the issue | TYPE | helpdesk_task |
| 16 | To log the complaints on behalf of others | TYPE | helpdesk_task (no portal function) |
| 17 / 18 / 19 | Low / Medium / High | level | complaint.priority_level |
| 20 / 21 / 22 | Minor / Medium / Major | NATURE | complaint.nature_complaint (21 rows use it) |
| 23–27 | Completed / In Process / Under Observation / Customer Not Available / Material Not Available | ComplaintStatus | complaint.complaint_status (varchar) |
| 28 | Rejected | NULL | original complaint reject; not present in live data |

### Status values in use (live, 2026-11-02)

| Table | Status → rows |
|---|---|
| `accom_request` | 1 → 26 · 4 → 7 · 5 → 108 · 6 → 4 · 8 → 991 · 11 → 460 (total 1,596) |
| `shift_request` | 1 → 40 · 5 → 9 · 8 → 5 (total 54) |
| `complaint` | 3 → 9,484 · 7 → 6,285 · 9 → 62 (total 15,831) |
| `complaint.priority_level` | 17 → 3,483 · 18 → 3,888 · 19 → 8,078 · NULL → 382 |
| `complaint.complaint_status` | NULL → 15,064 · 0 → 8 · 23 → 18 · 24 → 532 · 25 → 145 · 27 → 64 |

## 3. Table → module → API

| Module | Tables | API (servlet) |
|---|---|---|
| Login / session | `user`, `user_roles` (varchar FKs), `role` | `POST /login`, `/logout` (LoginServlet, LogoutServlet); roles reloaded per request by `AuthorizationFilter` |
| Dashboards | `accom_request`, `shift_request`, `complaint`, `user`, `engineer`, `news`, `accommodation_allotment`, `common_constant` | `GET /api/dashboard?view=all\|team\|category\|mine` (DashboardServlet) |
| Accommodation requests | `accom_request` + `designation`, `department`, `location`, `flat`, `request_documents`, `user` | `/api/accommodation-requests` list (rows carry `actions`), `/{id}` (`reviewActions`), `/form[?employee=CODE]`, `submit`, `submit-for` (Super Admin raises for an employee), `review&status=2\|4\|5\|6` (aliases `hod-approve`, `hod-reject`, `final-approve`, `final-reject`) |
| Shifting | `shift_request` + `shift_req_documents`, `accommodation_allotment`, `flat` | `/api/shifting-requests` (same list/detail/review actions) |
| **Allotment: Book / Vacate** | `accommodation_allotment`, `flat`, `accom_request`, `shift_request`, hierarchy maps | `GET /api/allotments/placements`, `POST /api/allotments action=book\|vacate` (AllotmentServlet) |
| **Allotment screen** (original accommodation.jsp) | `accommodation` → `acco_sub_acco_map` → `sub_accommodation` → `sub_acco_tower_map` → `tower` → `tower_floor_map` → `floor` → `floor_flat_map` → `flat`; `accommodation_allotment`, `user` | `GET /api/allotments/hierarchy?level=accommodations\|subs\|towers\|floors&parent=`, `/flats?floor=`, `/candidates?q=`; Allot/Vacate reuse `book`/`vacate` |
| Complaints / Maintenance (one table) | `complaint` + `complaintsubcatmap`, `asset_category`, `enggsubcategory`, `engineer`, `engineer_history`, `feedback`, `complaint_documents`, hierarchy tables | `/api/complaints` list, `/{id}`, `/form`, `submit`, `assign`, `progress`, `resolve` |
| Users | `user`, `user_roles`, `role`, `accommodation_allotment` | `/api/users` list, `/me`, `/detail`, `update-email`, `assign-role`, `revoke-role` |
| Engineers | `engineer` | `/api/engineers` list, `/{id}`, `add`, `edit`, `deactivate` (soft delete `is_Deleted = 1`) |
| News | `news` (legacy HTML in `news_desc`, stripped server-side) | `/api/news` list, `add`, `edit`, `archive` (`is_deleted = 1`) |
| Inventory | `flat` → `floor_flat_map` → `floor` → `tower_floor_map` → `tower` → `sub_acco_tower_map` → `sub_accommodation` → `acco_sub_acco_map` → `accommodation` | `/api/registers/flats`, `/api/registers/flat?id=` |
| Allotment register | `accommodation_allotment` + hierarchy | `/api/registers/allotments` |
| Assets | `asset`, `asset_category_map`, `asset_category`, `flat_asset_map` | `/api/registers/assets` |
| Reports | complaint/request tables, `flat`, `engineer` | `/api/reports/summary`, `/api/reports/export?type=complaints\|accommodation\|shift\|allotments&from=&to=` (CSV) |
| Helpdesk lookup | requests, `user`, `flat`, `accommodation_allotment` | `/api/search?q=` (scoped per role) |
| Documents | `request_documents`, `complaint_documents`, `shift_req_documents` | `/api/documents/{accommodation\|complaint\|shift}/{id}` (parent scope check, `documents.basePath`) |
| Helpdesk scope | `helpdesk_cat_mapper` (categories), `helpdesk_task` (12 assign, 13 change status, 15 close) | applied inside the complaint servlet and `Scope` |

Tables **not used** by the portal: `global_user`, `mobile_otp`, `clean_document`, `asset_account`, `company`, `company_location_map`, `map_location_company`, `domain`, `category`, `quater_cg_mapping`, `quater_desgination_mapping`, `enggsubcat_category_map`, `accom_request_backup_20261030_094149`.

## 4. Scope rules (enforced in Java)

| View | Role | SQL rule |
|---|---|---|
| `all` | ROLE_SUPERADMIN | `isDeleted = 0` |
| `team` | ROLE_HOD_APPROVER with a login id | `a.hod_name = :hodKey OR EXISTS (user hu WHERE hu.emp_code = CONVERT(a.emp_code USING latin1) AND hu.is_deleted = 0 AND hu.hod_emailId = :hodKey)`, where **`:hodKey` = the HOD's `user.user_id`** (original rule, §1 #9). Complaints have no `hod_name`, so only the profile rule applies. |
| `category` | ROLE_HELPDESK with mapped categories | `a.asset_category_fk_id IN (helpdesk_cat_mapper of the user)` |
| `mine` | ROLE_USER | `a.emp_code = :sessionEmpCode` |

### HOD approvers

19 `ROLE_HOD_APPROVER` assignments: 11 point to live users and 8 point to missing user rows. Under the original login-id rule (§1 #9), team sizes (employees whose `hod_emailId` = the HOD's `user_id`, live) are:

| HOD | Team members |
|---|---:|
| `10001665` | 51 |
| `10002055` | 32 |
| `11100356` | 18 |
| `1050` | 11 |
| `011102981` | 2 |
| `AR0258` | 2 |
| `03251` | 1 |
| `011101639` | 1 |
| `10000108` · `011102463` and `0011102463` (duplicate code) | 0 |

The earlier email rule gave a team only to `10002055`. HOD `10002055`'s figures are identical under both rules, because its `user_id` equals its email.

Role counts: ROLE_USER 10,934 · ROLE_SUPERADMIN 4 · ROLE_HOD_APPROVER 19 · ROLE_HELPDESK 2.

## 5. Column conventions and pitfalls

- **Collations:** `complaint` (and `engineer`) are `utf8mb3_general_ci`, while `user`, `accom_request`, `shift_request` and `accommodation_allotment` are `latin1_swedish_ci`. Joins to `user` use `CONVERT(<expr> USING latin1)` so that the `user.emp_code` index stays usable.
- **Duplicate employee codes:** 138 `emp_code` values occur more than once in `user`. The portal always picks one live row, `MAX(user_pk_id)` with `is_deleted = 0` (login, principal and every join).
- **Display name:** `first_name + ' ' + last_name`, falling back to `name`. All three are never concatenated.
- **Complaint text** is in `complaint.remark`. `complaint_for` is NULL in all rows and `description` is used rarely.
- **Dates** are `varchar` in `dd/MM/yyyy`. Sorting and filtering use `STR_TO_DATE(col, '%d/%m/%Y')`. `news_post_date` uses `dd-MM-yyyy`.
- **Hierarchy maps** store ids as `varchar` without indexes. 44 flats map to more than one floor, 8 floors to more than one tower and 3 towers to more than one sub accommodation. Registers show the lowest-id path. Booking requires the admin to pick one complete, valid path (as the original UI did).
- **Allotment `user_fk_id`** is NULL in all 1,468 rows and `booked_by` is the admin's `user_pk_id` (49 = Super Admin 3000 in 1,467 rows). New bookings follow the same convention.
- **Data quality:**
  - 33 flats have more than one in-force allotment. Vacating one of them keeps the flat booked while another allotment remains in force.
  - 40 vacant flats have no complete hierarchy path and cannot be booked through the portal.
  - 2 live flats are not mapped to any floor.

## 7. Review actions (original "Approved/Pending Request" Action dropdown)

| Option (original label) | Writes status | `common_constant` label (shown as badge) | Allowed from | Who | Original source |
|---|---:|---|---|---|---|
| Revised Approval By HOD | **2** | Approved By HOD | 1 | HOD of the request's team, Super Admin | `approver-dashboard.jsp` 113 / 1205 / 1244; `admin-dashboard.jsp` 187 / 819 / 849 |
| Revised Rejection By HOD | **4** | Rejected By HOD | 1, 2 | HOD of the request's team, Super Admin | same lines (option value 4) |
| Approved By HAC | **5** | Final Approved | 1, 2 | Super Admin only | `admin-dashboard.jsp` 189 / 819 / 849 (not on the HOD screen) |
| Rejected By HAC | **6** | Reject By Admin | 1, 2 | Super Admin only | `admin-dashboard.jsp` 190 / 819 / 849 |

- **Tables / columns:** `accom_request.status` (`PUT /app/update-request/{reqId}/{status}` → `AccomRequestController.updateRequest` → `AccomRequestDAOImpl.updateRequest`: `UPDATE AccomRequest SET status = :status WHERE accomReqPkId = :reqId`) and `shift_request.status` (`/app/update-shift-request/{reqId}/{status}`). The same four options appear on shifting rows.
- **Rows offered:** status 1 or 2 only, and never the signed-in user's own request (`empCode != user.empCode`). Setting 2 on a request already at 2 would change nothing, so Revised Approval is offered from 1 only.
- **Roles:** `HomeController` sends ROLE_SUPERADMIN to `admin-dashboard` (all 4 options) and ROLE_HOD_APPROVER to `approver-dashboard` (only 2 and 4, rows where `hodName == HOD login id`). The HAC options are therefore Super Admin only.
- **Server enforcement:** the original endpoint checked nothing (any signed-in user could send any status). The portal enforces all of the following:
  - role → 403
  - HOD team scope → 404 outside the team
  - own request → 403
  - allowed source status → 409
  - a single `UPDATE … WHERE status = <current>` → 409 if it changed meanwhile
  - the CSRF header
- **Live data:** codes 2/4/5/6 exist in `common_constant` (ids 1–28), so no INSERT is needed. Live `accom_request` has 1 → 26, 4 → 7, 5 → 108, 6 → 4 and no 2; `shift_request` has 1 → 40, 5 → 9, no 2/4/6. The old flow went 1 → 5 directly through "Approved By HAC", which the dropdown allows.

## 8. Super Admin raising a request for an employee

The original application has **no** such screen. Its request forms (`request-detail.jsp`, `approver-dashboard.jsp` → `req-accom.jisl` / `approver-request.jisl`) always use the signed-in user (`newUser`). `request-view.jsp`, which the admin dashboard includes, is a read-only view of an existing request.

The portal therefore stores an admin-raised request exactly like the original form would for that employee. Everything comes from the employee's newest live `user` row, never from the form:

| Column | Value |
|---|---|
| `status` | 1 (Pending By HOD) |
| `req_date` | today (dd/MM/yyyy) |
| `isDeleted` | 0 |
| `emp_code` | the employee's code |
| `req_by` | the employee's `user_id` (email when `user_id` is empty) |
| `hod_name` | the employee's `hod_emailId` |
| `user_fk_id`, `first_name` | NULL, as in the original rows |
| `reason`, `current_addr`, `permanent_addr`, `nearBy_addr`, `marital_status`, `no_of_children` | as entered on the form |
| `DOJ`, `department_*`, `designation_*`, `mobile`, `employee_join`, `types_of_quater` | profile snapshot columns, also filled for employee submissions (the original left these empty) |

There is no column recording that the Super Admin raised it (no schema change); the request is indistinguishable from one the employee raised.

## 9. Allotment screen rules (original `accommodation.jsp`)

| Item | Original | Portal |
|---|---|---|
| Cascade | Accommodation → Sub Accom → Tower → Floor (`get-accommodation-by-id`, `get-tower-by-id`, `get-floor-by-id`) | Same tables; each list searchable |
| Flat list | `AccommodationDAOImpl.getFlatById`: `INNER JOIN flat_asset_map / asset` (flats without assets hidden, one row per asset under DISTINCT) | Every live flat on the floor (`floor_flat_map`), one row each |
| Occupied / Vacant | `IF(flat.isBooked = 0, 'Vacant', 'Occupied')` | In-force allotment (`is_allocated = 0`) decides; `isBooked` is cross-checked and any disagreement or more than one in-force allotment is shown as a warning |
| Allocated to | `accommodation_allotment` with `is_allocated = 0 AND flat.isBooked = 1`, `user.first_name last_name` | Newest in-force allotment's `emp_code` (Name) |
| Image | `flat_image_path` | Shown when set; all 1,269 live flats have NULL or the text `'null'`, so the initials avatar is shown |
| Allot list | `getApprovedUser`: employees with a status-5 accommodation **or** shifting request **and no in-force allotment** | Status-5 accommodation requests of employees without an in-force allotment, plus **all** status-5 shifting requests (existing Book rule). See `IMPLEMENTATION_REPORT.md` for this difference |

## 10. Documents

`request_documents` holds 1,555 rows; paths look like `202610//20261012135801_755977.jpg`. The original application stored files under `application.upload.basePath.attachment=/mnt/disks/jsplcolony-app/apache-tomcat-9.0.115/UploadFileAngul` (a Linux server). **The files are not on this PC.** The portal streams them from `documents.basePath` in `db.properties` once a copy of that folder is available.


## Appendix A: Live schema (generated from information_schema)

Generated 2026-11-03 00:32 from `cmpdb_anguldb` on MySQL 8.0.46 (localhost). Declared foreign keys: 2 (all relations are logical, by convention, see section 3).

| Table | Engine | Collation | Rows (exact) | Indexes |
|---|---|---|---:|---|
| `acco_sub_acco_map` | InnoDB | latin1_swedish_ci | 9 | PK(acco_subacco_map_pk_id) |
| `accom_request` | MyISAM | latin1_swedish_ci | 1596 | emp_code(emp_code), PK(accom_req_pk_id) |
| `accom_request_backup_20261030_094149` | MyISAM | latin1_swedish_ci | 1592 | emp_code(emp_code), PK(accom_req_pk_id) |
| `accommodation` | InnoDB | latin1_swedish_ci | 1 | accommodation_pk_id(accommodation_pk_id), PK(accommodation_pk_id) |
| `accommodation_allotment` | InnoDB | latin1_swedish_ci | 1468 | emp_code(emp_code), PK(allotment_pk_id) |
| `asset` | InnoDB | latin1_swedish_ci | 363 | PK(asset_Pk_Id) |
| `asset_account` | InnoDB | latin1_swedish_ci | 320 | complaint_fk_id(complaint_fk_id), idx_asset_account_fk(complaint_fk_id), PK(asset_account_Pk_Id) |
| `asset_category` | InnoDB | latin1_swedish_ci | 4 | PK(asset_category_pk_id) |
| `asset_category_map` | InnoDB | latin1_swedish_ci | 352 | PK(asset_category_map_pk_id) |
| `category` | MyISAM | latin1_swedish_ci | 0 | PK(cat_pk_id) |
| `clean_document` | InnoDB | latin1_swedish_ci | 8997 | PK(clean_pk_id) |
| `common_constant` | InnoDB | utf8mb3_general_ci | 28 | idx_common_constant_id_type(common_constant_id,type), PK(common_constant_id) |
| `company` | InnoDB | latin1_swedish_ci | 1 | PK(company_pk_id) |
| `company_location_map` | InnoDB | utf8mb3_general_ci | 0 | PK(company_location_map_pk_id) |
| `complaint` | InnoDB | utf8mb3_general_ci | 15831 | complaint_status(complaint_status), emp_code(emp_code), FK_cvf92nqwxenkabo4d8t63kln3(complaint_closed_by), idx_complaint_accomm(accomm_fk_id), idx_complaint_engineer(engineer_fk_id), idx_complaint_flat(flat_fk_id), idx_complaint_floor(floor_fk_id), idx_complaint_status_pk(status,complaint_pk_id), idx_complaint_sub_accomm(sub_accomm_fk_id), idx_complaint_tower(tower_fk_id), PK(complaint_pk_id), status(status) |
| `complaint_documents` | InnoDB | latin1_swedish_ci | 11742 | FK_1jg82scygy18vdkaihyhym737(complaint_fk_id), PK(comp_doc_pk_id) |
| `complaintsubcatmap` | MyISAM | latin1_swedish_ci | 3985 | PK(comp_engg_subCatMap_pk_id) |
| `department` | MyISAM | latin1_swedish_ci | 110 | PK(dept_pk_id) |
| `designation` | MyISAM | latin1_swedish_ci | 44 | PK(desg_pk_id) |
| `domain` | InnoDB | latin1_swedish_ci | 5 | PK(domain_pk_id) |
| `enggsubcat_category_map` | MyISAM | latin1_swedish_ci | 1113 | FK_87fjwc5dr1yebqb32ntjuac7(engineer_fk_id), PK(enggSubCat_category_map_pk_id) |
| `enggsubcategory` | MyISAM | latin1_swedish_ci | 114 | PK(enggSubCategory_pk_id) |
| `engineer` | InnoDB | utf8mb3_general_ci | 36 | PK(engineer_pk_id) |
| `engineer_history` | InnoDB | latin1_swedish_ci | 9883 | PK(eng_history_pk_id) |
| `feedback` | InnoDB | latin1_swedish_ci | 73 | PK(feedback_pk_id) |
| `flat` | InnoDB | latin1_swedish_ci | 1269 | flat_pk_id(flat_pk_id), PK(flat_pk_id) |
| `flat_asset_map` | InnoDB | latin1_swedish_ci | 60331 | PK(flat_asset_map_pk_id) |
| `floor` | InnoDB | latin1_swedish_ci | 429 | floor_pk_id(floor_pk_id), PK(floor_pk_id) |
| `floor_flat_map` | InnoDB | latin1_swedish_ci | 1655 | PK(floor_flat_map_pk_id) |
| `global_user` | InnoDB | latin1_swedish_ci | 3407 | PK(user_pk_id) |
| `helpdesk_cat_mapper` | MyISAM | latin1_swedish_ci | 22 | PK(helpdesk_cat_mapper_pk_id) |
| `helpdesk_task` | InnoDB | latin1_swedish_ci | 20 | PK(helpdesk_pk_id) |
| `location` | InnoDB | latin1_swedish_ci | 1 | PK(location_pk_id) |
| `map_location_company` | MyISAM | latin1_swedish_ci | 1 | FK_nds42wrvmy39hn2w1e9qnvdo6(company_fk_id), FK_s91hkmt98hiafbl6443vn76rq(location_fk_id), PK(location_company_pk_id) |
| `mobile_otp` | InnoDB | latin1_swedish_ci | 392 | PK(mobile_user_pk_id) |
| `news` | MyISAM | latin1_swedish_ci | 1 | PK(news_pk_id) |
| `quater_cg_mapping` | InnoDB | latin1_swedish_ci | 0 | PK(quater_pk_id) |
| `quater_desgination_mapping` | InnoDB | latin1_swedish_ci | 0 | PK(pk_id) |
| `request_documents` | InnoDB | latin1_swedish_ci | 1555 | PK(req_doc_pk_id) |
| `role` | InnoDB | latin1_swedish_ci | 4 | PK(role_pk_id) |
| `shift_req_documents` | MyISAM | latin1_swedish_ci | 62 | FK_fnm0hnqh7gj8xcs7t4e838004(shift_request_fk_id), PK(shift_req_doc_pk_id) |
| `shift_request` | InnoDB | latin1_swedish_ci | 54 | emp_code(emp_code), PK(shift_req_pk_id) |
| `sub_acco_tower_map` | InnoDB | latin1_swedish_ci | 130 | PK(sub_acco_tower_map_pk_id) |
| `sub_accommodation` | InnoDB | latin1_swedish_ci | 9 | PK(sub_accommodation_pk_id), sub_accommodation_pk_id(sub_accommodation_pk_id) |
| `tower` | InnoDB | latin1_swedish_ci | 119 | PK(tower_pk_id), tower_pk_id(tower_pk_id) |
| `tower_floor_map` | InnoDB | latin1_swedish_ci | 506 | PK(tower_floor_map_pk_id) |
| `user` | InnoDB | latin1_swedish_ci | 10431 | emp_code(emp_code), PK(user_pk_id), user_id(user_id) |
| `user_roles` | InnoDB | latin1_swedish_ci | 10964 | PK(user_role_pk_id) |

### `acco_sub_acco_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `acco_subacco_map_pk_id` | int auto_increment | PRI | NO |  |
| `accommodation_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `sub_accommodation_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |

### `accom_request`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `accom_req_pk_id` | int auto_increment | PRI | NO |  |
| `req_loc` | varchar(255) |  | YES | latin1_swedish_ci |
| `req_date` | varchar(255) |  | YES | latin1_swedish_ci |
| `req_for` | varchar(255) |  | YES | latin1_swedish_ci |
| `status` | int |  | NO |  |
| `req_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `isDeleted` | int |  | NO |  |
| `reason` | text |  | YES | latin1_swedish_ci |
| `req_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `nearBy_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `reasonFor_accom` | varchar(255) |  | YES | latin1_swedish_ci |
| `DOJ` | varchar(255) |  | YES | latin1_swedish_ci |
| `department_fk_id` | int |  | YES |  |
| `designation_fk_id` | int |  | YES |  |
| `emp_code` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `mobile` | varchar(255) |  | YES | latin1_swedish_ci |
| `first_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `user_fk_id` | int |  | YES |  |
| `user_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `current_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `permanent_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `department_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `designation_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `hod_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `marital_status` | varchar(255) |  | YES | latin1_swedish_ci |
| `no_of_children` | int |  | YES |  |
| `req_doc_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `employee_join` | varchar(255) |  | YES | latin1_swedish_ci |
| `location_transfer_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `types_of_quater` | varchar(255) |  | YES | latin1_swedish_ci |

### `accom_request_backup_20261030_094149`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `accom_req_pk_id` | int auto_increment | PRI | NO |  |
| `req_loc` | varchar(255) |  | YES | latin1_swedish_ci |
| `req_date` | varchar(255) |  | YES | latin1_swedish_ci |
| `req_for` | varchar(255) |  | YES | latin1_swedish_ci |
| `status` | int |  | NO |  |
| `req_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `isDeleted` | int |  | NO |  |
| `reason` | varchar(255) |  | YES | latin1_swedish_ci |
| `req_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `nearBy_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `reasonFor_accom` | varchar(255) |  | YES | latin1_swedish_ci |
| `DOJ` | varchar(255) |  | YES | latin1_swedish_ci |
| `department_fk_id` | int |  | YES |  |
| `designation_fk_id` | int |  | YES |  |
| `emp_code` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `mobile` | varchar(255) |  | YES | latin1_swedish_ci |
| `first_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `user_fk_id` | int |  | YES |  |
| `user_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `current_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `permanent_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `department_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `designation_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `hod_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `marital_status` | varchar(255) |  | YES | latin1_swedish_ci |
| `no_of_children` | int |  | YES |  |
| `req_doc_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `employee_join` | varchar(255) |  | YES | latin1_swedish_ci |
| `location_transfer_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `types_of_quater` | varchar(255) |  | YES | latin1_swedish_ci |

### `accommodation`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `accommodation_pk_id` | int auto_increment | PRI | NO |  |
| `accommodation_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `accommodation_description` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | YES |  |

### `accommodation_allotment`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `allotment_pk_id` | int auto_increment | PRI | NO |  |
| `booked_by` | int |  | YES |  |
| `booking_date` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_fk_id` | int |  | YES |  |
| `user_fk_id` | int |  | YES |  |
| `accommodation_fk_id` | int |  | YES |  |
| `floo_fk_id` | int |  | YES |  |
| `is_deleted` | int |  | YES |  |
| `sub_accommodation_fk_id` | int |  | YES |  |
| `tower_fk_id` | int |  | YES |  |
| `emp_code` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `is_allocated` | int |  | YES |  |
| `vacant_date` | varchar(255) |  | YES | latin1_swedish_ci |

### `asset`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `asset_Pk_Id` | int auto_increment | PRI | NO |  |
| `description` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_code` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | YES |  |
| `asset_UnitType` | varchar(255) |  | YES | latin1_swedish_ci |

### `asset_account`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `asset_account_Pk_Id` | int auto_increment | PRI | NO |  |
| `asset_amount` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_quantity` | varchar(255) |  | YES | latin1_swedish_ci |
| `complaint_fk_id` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `total_amount` | varchar(255) |  | YES | latin1_swedish_ci |

### `asset_category`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `asset_category_pk_id` | int auto_increment | PRI | NO |  |
| `asset_category_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `description` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | YES |  |

### `asset_category_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `asset_category_map_pk_id` | int auto_increment | PRI | NO |  |
| `asset_category_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_quantity` | int |  | YES |  |
| `asset_unit_type` | varchar(255) |  | YES | latin1_swedish_ci |

### `category`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `cat_pk_id` | int auto_increment | PRI | NO |  |
| `cat_desc` | varchar(255) |  | YES | latin1_swedish_ci |
| `cat_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | NO |  |

### `clean_document`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `clean_pk_id` | int auto_increment | PRI | NO |  |
| `created_date` | datetime |  | YES |  |
| `emp_id_1` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_id_2` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_id_3` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_mail_1` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_mail_2` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_mail_3` | varchar(255) |  | YES | latin1_swedish_ci |
| `file_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `file_path` | varchar(2000) |  | YES | latin1_swedish_ci |
| `my_emp_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `my_emp_mail` | varchar(255) |  | YES | latin1_swedish_ci |

### `common_constant`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `common_constant_id` | int auto_increment | PRI | NO |  |
| `common_constant_name` | varchar(45) |  | YES | utf8mb3_general_ci |
| `type` | varchar(45) |  | YES | utf8mb3_general_ci |

### `company`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `company_pk_id` | int auto_increment | PRI | NO |  |
| `company_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `company_desc` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_Deleted` | int |  | YES |  |

### `company_location_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `company_location_map_pk_id` | int auto_increment | PRI | NO |  |
| `company_fk_id` | varchar(255) |  | YES | utf8mb3_general_ci |
| `location_fk_id` | varchar(255) |  | YES | utf8mb3_general_ci |

### `complaint`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `complaint_pk_id` | int auto_increment | PRI | NO |  |
| `complaint_by` | varchar(255) |  | YES | utf8mb3_general_ci |
| `complaint_date` | varchar(255) |  | YES | utf8mb3_general_ci |
| `complaint_for` | varchar(255) |  | YES | utf8mb3_general_ci |
| `description` | varchar(255) |  | YES | utf8mb3_general_ci |
| `isDeleted` | int |  | NO |  |
| `status` | int | MUL | NO |  |
| `remark` | varchar(255) |  | YES | utf8mb3_general_ci |
| `accomm_fk_id` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `flat_fk_id` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `floor_fk_id` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `tower_fk_id` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `complain_doc_path` | varchar(255) |  | YES | utf8mb3_general_ci |
| `sub_accomm_fk_id` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `user_fk_id` | int |  | YES |  |
| `emp_code` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `asset_category_fk_id` | int |  | YES |  |
| `eng_sub_category_fk_id` | int |  | YES |  |
| `engineer_fk_id` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `complaint_solved_date` | varchar(255) |  | YES | utf8mb3_general_ci |
| `priority_level` | int |  | YES |  |
| `nature_complaint` | varchar(255) |  | YES | utf8mb3_general_ci |
| `complaint_status` | varchar(255) | MUL | YES | utf8mb3_general_ci |
| `comments` | varchar(255) |  | YES | utf8mb3_general_ci |
| `rating1` | varchar(255) |  | YES | utf8mb3_general_ci |
| `complaint_closed_by` | int | MUL | YES |  |
| `reopen_count` | int |  | YES |  |

### `complaint_documents`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `comp_doc_pk_id` | int auto_increment | PRI | NO |  |
| `complaint_fk_id` | int | MUL | YES |  |
| `doc_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `doc_path` | varchar(255) |  | YES | latin1_swedish_ci |

### `complaintsubcatmap`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `comp_engg_subCatMap_pk_id` | int auto_increment | PRI | NO |  |
| `asset_category_fk_id` | int |  | YES |  |
| `complaint_fk_id` | int |  | YES |  |
| `enggSubCategory_fk_id` | int |  | YES |  |

### `department`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `dept_pk_id` | int auto_increment | PRI | NO |  |
| `dept_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | NO |  |

### `designation`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `desg_pk_id` | int auto_increment | PRI | NO |  |
| `desg_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | NO |  |

### `domain`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `domain_pk_id` | int auto_increment | PRI | NO |  |
| `domain_url` | varchar(255) |  | YES | latin1_swedish_ci |
| `domain_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `image_url` | varchar(255) |  | YES | latin1_swedish_ci |

### `enggsubcat_category_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `enggSubCat_category_map_pk_id` | int auto_increment | PRI | NO |  |
| `asset_category_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `enggSubCategory_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `engineer_fk_id` | int | MUL | YES |  |

### `enggsubcategory`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `enggSubCategory_pk_id` | int auto_increment | PRI | NO |  |
| `assetCategory_fk_id` | int |  | YES |  |
| `enggSubCategory_desc` | varchar(255) |  | YES | latin1_swedish_ci |
| `enggSubCategory_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_Deleted` | int |  | YES |  |
| `priority` | int |  | YES |  |
| `slg` | int |  | YES |  |

### `engineer`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `engineer_pk_id` | int auto_increment | PRI | NO |  |
| `engineer_dept` | varchar(255) |  | YES | utf8mb3_general_ci |
| `engineer_comp` | varchar(255) |  | YES | utf8mb3_general_ci |
| `engineer_contact` | varchar(45) |  | YES | utf8mb3_general_ci |
| `engineer_desg` | varchar(255) |  | YES | utf8mb3_general_ci |
| `engineer_email` | varchar(255) |  | YES | utf8mb3_general_ci |
| `engineer_name` | varchar(255) |  | YES | utf8mb3_general_ci |
| `is_Deleted` | int |  | YES |  |
| `engineer_loc` | varchar(255) |  | YES | utf8mb3_general_ci |

### `engineer_history`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `eng_history_pk_id` | int auto_increment | PRI | NO |  |
| `complaint_id` | int |  | YES |  |
| `engineer_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `assigned_date` | varchar(255) |  | YES | latin1_swedish_ci |

### `feedback`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `feedback_pk_id` | int auto_increment | PRI | NO |  |
| `comment` | varchar(255) |  | YES | latin1_swedish_ci |
| `complaint_fk_id` | int |  | YES |  |
| `created_date` | datetime |  | YES |  |
| `doc_path` | text |  | YES | latin1_swedish_ci |
| `rating` | varchar(255) |  | YES | latin1_swedish_ci |

### `flat`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `flat_pk_id` | int auto_increment | PRI | NO |  |
| `description` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `isDeleted` | int |  | NO |  |
| `rent` | varchar(255) |  | YES | latin1_swedish_ci |
| `buildup_area` | varchar(255) |  | YES | latin1_swedish_ci |
| `builup_area` | varchar(255) |  | YES | latin1_swedish_ci |
| `isBooked` | int |  | YES |  |
| `year_costruction` | varchar(255) |  | YES | latin1_swedish_ci |
| `costruction_done` | varchar(255) |  | YES | latin1_swedish_ci |
| `incharge_civil` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_file_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_image_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `last_painted_date` | datetime |  | YES |  |

### `flat_asset_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `flat_asset_map_pk_id` | int auto_increment | PRI | NO |  |
| `asset_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_cat_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `asset_quantity` | int |  | YES |  |

### `floor`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `floor_pk_id` | int auto_increment | PRI | NO |  |
| `description` | varchar(255) |  | YES | latin1_swedish_ci |
| `floor_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `isDeleted` | int |  | NO |  |

### `floor_flat_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `floor_flat_map_pk_id` | int auto_increment | PRI | NO |  |
| `flat_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `floor_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |

### `global_user`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `user_pk_id` | int auto_increment | PRI | NO |  |
| `DOG` | varchar(255) |  | YES | latin1_swedish_ci |
| `DOJ` | varchar(255) |  | YES | latin1_swedish_ci |
| `company_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `created_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `created_date` | datetime |  | YES |  |
| `department_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `designation_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_code` | varchar(255) |  | YES | latin1_swedish_ci |
| `ext_no` | varchar(255) |  | YES | latin1_swedish_ci |
| `flag` | varchar(255) |  | YES | latin1_swedish_ci |
| `gender` | varchar(255) |  | YES | latin1_swedish_ci |
| `global_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `hod_emailId` | varchar(255) |  | YES | latin1_swedish_ci |
| `hod_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `image_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | NO |  |
| `last_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `location_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `mail_otp` | varchar(255) |  | YES | latin1_swedish_ci |
| `marital_status` | varchar(255) |  | YES | latin1_swedish_ci |
| `mobile` | varchar(255) |  | YES | latin1_swedish_ci |
| `modify_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `modify_date` | datetime |  | YES |  |
| `first_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `password` | varchar(255) |  | YES | latin1_swedish_ci |
| `phone` | varchar(255) |  | YES | latin1_swedish_ci |
| `spouse_mobile` | varchar(255) |  | YES | latin1_swedish_ci |
| `user_status` | int |  | NO |  |
| `user_id` | varchar(255) |  | NO | latin1_swedish_ci |

### `helpdesk_cat_mapper`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `helpdesk_cat_mapper_pk_id` | int auto_increment | PRI | NO |  |
| `asset_category_fk_id` | int |  | YES |  |
| `user_fk_id` | int |  | YES |  |

### `helpdesk_task`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `helpdesk_pk_id` | int auto_increment | PRI | NO |  |
| `task_fk_id` | int |  | NO |  |
| `user_fk_id` | int |  | YES |  |

### `location`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `location_pk_id` | int auto_increment | PRI | NO |  |
| `location_desc` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_Deleted` | int |  | YES |  |
| `location_name` | varchar(255) |  | YES | latin1_swedish_ci |

### `map_location_company`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `location_company_pk_id` | int auto_increment | PRI | NO |  |
| `company_fk_id` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `location_fk_id` | varchar(255) | MUL | YES | latin1_swedish_ci |

### `mobile_otp`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `mobile_user_pk_id` | int auto_increment | PRI | NO |  |
| `mobile_User_pin` | varchar(255) |  | YES | latin1_swedish_ci |
| `mobile_no` | varchar(255) |  | YES | latin1_swedish_ci |
| `otp_created_date` | datetime |  | YES |  |
| `user_fk_id` | int |  | YES |  |

### `news`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `news_pk_id` | int auto_increment | PRI | NO |  |
| `is_deleted` | int |  | YES |  |
| `news_desc` | text |  | YES | latin1_swedish_ci |
| `news_link` | varchar(255) |  | YES | latin1_swedish_ci |
| `news_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `news_post_date` | varchar(255) |  | YES | latin1_swedish_ci |
| `news_priority` | varchar(255) |  | YES | latin1_swedish_ci |
| `news_publish_date` | varchar(255) |  | YES | latin1_swedish_ci |
| `news_title` | varchar(255) |  | YES | latin1_swedish_ci |
| `news_file_name` | varchar(255) |  | YES | latin1_swedish_ci |

### `quater_cg_mapping`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `quater_pk_id` | int auto_increment | PRI | NO |  |
| `cg_group` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_Deleted` | int |  | YES |  |
| `quater_fk_id` | int |  | YES |  |
| `designation_fk_id` | int |  | YES |  |

### `quater_desgination_mapping`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `pk_id` | int auto_increment | PRI | NO |  |
| `accommodation_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `designation` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | YES |  |

### `request_documents`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `req_doc_pk_id` | int auto_increment | PRI | NO |  |
| `doc_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `doc_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `request_fk_id` | int |  | YES |  |

### `role`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `role_pk_id` | int auto_increment | PRI | NO |  |
| `role_name` | varchar(255) |  | YES | latin1_swedish_ci |

### `shift_req_documents`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `shift_req_doc_pk_id` | int auto_increment | PRI | NO |  |
| `doc_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `doc_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `shift_request_fk_id` | int | MUL | YES |  |

### `shift_request`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `shift_req_pk_id` | int auto_increment | PRI | NO |  |
| `current_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_code` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `hod_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `isDeleted` | int |  | NO |  |
| `marital_status` | varchar(255) |  | YES | latin1_swedish_ci |
| `nearBy_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `no_of_children` | int |  | YES |  |
| `no_of_years` | varchar(255) |  | YES | latin1_swedish_ci |
| `permanent_addr` | varchar(255) |  | YES | latin1_swedish_ci |
| `quarter_no` | varchar(255) |  | YES | latin1_swedish_ci |
| `quarter_type` | varchar(255) |  | YES | latin1_swedish_ci |
| `reason` | varchar(255) |  | YES | latin1_swedish_ci |
| `reason_for_change` | varchar(255) |  | YES | latin1_swedish_ci |
| `shift_req_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `shift_req_date` | varchar(255) |  | YES | latin1_swedish_ci |
| `shift_req_doc_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `shift_req_for` | varchar(255) |  | YES | latin1_swedish_ci |
| `status` | int |  | YES |  |
| `DOA` | varchar(255) |  | YES | latin1_swedish_ci |
| `flat_fk_id` | int |  | YES |  |
| `types_of_quater` | varchar(255) |  | YES | latin1_swedish_ci |

### `sub_acco_tower_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `sub_acco_tower_map_pk_id` | int auto_increment | PRI | NO |  |
| `sub_accommodation_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `tower_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |

### `sub_accommodation`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `sub_accommodation_pk_id` | int auto_increment | PRI | NO |  |
| `description` | varchar(255) |  | YES | latin1_swedish_ci |
| `sub_accommodation_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | YES |  |

### `tower`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `tower_pk_id` | int auto_increment | PRI | NO |  |
| `description` | varchar(255) |  | YES | latin1_swedish_ci |
| `isDeleted` | int |  | NO |  |
| `tower_name` | varchar(255) |  | YES | latin1_swedish_ci |

### `tower_floor_map`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `tower_floor_map_pk_id` | int auto_increment | PRI | NO |  |
| `floor_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `tower_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |

### `user`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `user_pk_id` | int auto_increment | PRI | NO |  |
| `created_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `created_date` | datetime |  | YES |  |
| `department` | varchar(255) |  | YES | latin1_swedish_ci |
| `designation` | varchar(255) |  | YES | latin1_swedish_ci |
| `email` | varchar(255) |  | YES | latin1_swedish_ci |
| `is_deleted` | int |  | NO |  |
| `location_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `modify_by` | varchar(255) |  | YES | latin1_swedish_ci |
| `modify_date` | datetime |  | YES |  |
| `name` | varchar(255) |  | YES | latin1_swedish_ci |
| `password` | varchar(255) |  | YES | latin1_swedish_ci |
| `portrait` | varchar(255) |  | YES | latin1_swedish_ci |
| `user_id` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `DOJ` | varchar(255) |  | YES | latin1_swedish_ci |
| `company_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `department_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `designation_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `emp_code` | varchar(255) | MUL | YES | latin1_swedish_ci |
| `gender` | varchar(255) |  | YES | latin1_swedish_ci |
| `hod_emailId` | varchar(255) |  | YES | latin1_swedish_ci |
| `hod_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `image_path` | varchar(255) |  | YES | latin1_swedish_ci |
| `last_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `mobile` | varchar(255) |  | YES | latin1_swedish_ci |
| `first_name` | varchar(255) |  | YES | latin1_swedish_ci |
| `phone` | varchar(255) |  | YES | latin1_swedish_ci |
| `DOG` | varchar(255) |  | YES | latin1_swedish_ci |
| `user_status` | int |  | NO |  |
| `ext_no` | varchar(255) |  | YES | latin1_swedish_ci |
| `marital_status` | varchar(255) |  | YES | latin1_swedish_ci |
| `mail_otp` | varchar(255) |  | YES | latin1_swedish_ci |
| `flag` | varchar(255) |  | YES | latin1_swedish_ci |
| `spouse_mobile` | varchar(255) |  | YES | latin1_swedish_ci |
| `photo` | varchar(255) |  | YES | latin1_swedish_ci |
| `signature` | varchar(255) |  | YES | latin1_swedish_ci |

### `user_roles`

| Column | Type | Key | Null | Collation |
|---|---|---|---|---|
| `user_role_pk_id` | int auto_increment | PRI | NO |  |
| `role_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |
| `user_fk_id` | varchar(255) |  | YES | latin1_swedish_ci |


