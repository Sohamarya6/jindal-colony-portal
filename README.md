# Jindal Steel Colony Portal

Web portal for colony (quarter) management at Jindal Steel, Angul: accommodation requests, HOD and Super Admin approval,
quarter allotment (Single / Double sharing), shifting, complaints, engineers, assets, news and reports. It also serves the
mobile app API (`/service`).

Java 11 servlets and JSP on Tomcat 9, MySQL 8, built with Maven (WAR).

## Roles

| Role | What it does |
|---|---|
| Employee (USER) | Requests a quarter, follows the request, reports problems, asks to shift |
| HOD Approver | Approves or rejects requests of the employees who report to them |
| Super Admin | Final approval, allotment, vacating, users, Quarter Access, masters, reports |
| Helpdesk / Engineer | Complaint handling |

Request flow: Employee request (Single or Double) > Pending By HOD > Approved By HOD > Final Approved (Super Admin) > Alloted.

## Requirements

- JDK 11
- Apache Maven 3.9 or later
- Apache Tomcat 9.0.x
- MySQL 8.0 with the portal database (`cmpdb_anguldb`)

## Configuration (nothing secret is in this repository)

| What | Where | Template |
|---|---|---|
| Database connection (JNDI `jdbc/portal`) | Tomcat `conf/Catalina/localhost/jindal-portal.xml` | `deploy/jindal-portal.context.xml.example` |
| Mail (notifications) | Tomcat `conf/portal-mail.properties` | `deploy/portal-mail.properties.example` |
| Upload folder, SSO settings | `src/main/resources/db.properties` | commented in the file |

Copy a template, fill in the real values and keep that copy out of git (`.secrets/` and `portal-mail.properties` are ignored).
Use the limited database user from `sql/2026-12-07-limited-db-user.sql`, never root.

## Build and test

```
mvn clean package        # runs the unit tests and creates target/jindal-portal.war
```

`tests/` holds PowerShell integration checks (`api-tests.ps1`, `browser-check.ps1`). They run against a **test copy** of the
database and portal (port 8090), never against production. See `docs/IMPLEMENTATION_REPORT.md` for how the test copy is made.

## Database changes

Schema and data changes are plain SQL files in `sql/`, named `YYYY-MM-DD-description.sql`. An administrator runs them once,
in date order, on a backup-protected database. They are written to be safe to run twice.

## Deploy (Windows, Tomcat 9)

```
mvn clean package
deploy-as-admin.bat      # asks for administrator rights, then stops Tomcat, replaces the WAR and starts it again
```

`deploy-tomcat9.ps1` does the work and checks Tomcat, the JDK and the database context first.
`tools/enable-compression.ps1` turns on gzip in the Tomcat connector.

## Layout

```
src/main/java      servlets, filters, API helpers (com.jindal.portal)
src/main/webapp    JSP pages, JS (portal.jsp / colony.jsp front ends), CSS, templates
src/main/resources db.properties (non-secret settings)
src/test           unit tests
sql/               dated database migrations
deploy/            example configuration files
tests/             integration and browser checks
tools/             one-off admin tools
docs/              database mapping and implementation report
```

## Notes

- Passwords are stored as BCrypt hashes. New and reset accounts must change the password at first sign-in.
- `quarter_access` limits the quarter section to listed employees; employees added through Add User join it automatically.
- Do not commit database dumps, exports with employee data, or anything under `.secrets/` and `backups/`.

This is proprietary software of its owner; no open-source licence is granted.
