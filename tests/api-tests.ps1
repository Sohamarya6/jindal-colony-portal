<#
.SYNOPSIS
    End-to-end API / page test suite for the Jindal Colony Portal.

.DESCRIPTION
    Runs every role and workflow check against a TEST deployment backed by a DISPOSABLE database copy.
    It writes data (requests, complaints, allotments, news, engineers, role changes) and therefore refuses
    to run unless -Database ends in "_test".

    -DbHelper must be a script that, when dot-sourced, defines:  Sql <query> <database> [-Raw]
    (used for independent SQL COUNT checks). Credentials are never printed by this suite.

.EXAMPLE
    .\tests\api-tests.ps1 -BaseUrl http://localhost:8090/jindal-portal -PasswordFile C:\...\test-password.txt -DbHelper C:\...\dbenv.ps1
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseUrl,
    [Parameter(Mandatory = $true)][string]$PasswordFile,
    [Parameter(Mandatory = $true)][string]$DbHelper,
    [string]$Database = 'cmpdb_anguldb_test',
    [string]$DocsRoot = '',
    [string]$AdminCode = '3000', [string]$HodCode = '10002055', [string]$EmployeeCode = '10002089', [string]$HelpdeskCode = 'towncare',
    # A second HOD whose team does not include $EmployeeCode (out-of-team checks).
    [string]$OtherHodCode = '10001665',
    # Optional: log file of tests\FakeSmtp.java. When given, the status e-mail checks run (Tomcat must have been started with -Dportal.mail.config).
    [string]$SmtpLog = ''
)
$ErrorActionPreference = 'Stop'
if ($Database -notmatch '_test$') { throw "Refusing to run write tests against '$Database' (must end in _test)." }
. $DbHelper
Add-Type -AssemblyName System.Net.Http
$Password = (Get-Content -LiteralPath $PasswordFile -Raw).Trim()
$Results = New-Object System.Collections.Generic.List[object]
$Section = ''

function S([string]$name) { $script:Section = $name; Write-Host "`n## $name" -ForegroundColor Cyan }
function Check([string]$name, [bool]$ok, [string]$detail = '') {
    $Results.Add([pscustomobject]@{ Section = $script:Section; Check = $name; Ok = $ok; Detail = $detail })
    if ($ok) { Write-Host "  PASS  $name" -ForegroundColor Green } else { Write-Host "  FAIL  $name  $detail" -ForegroundColor Red }
}
function Q([string]$sql) { $r = @(Sql $sql $Database -Raw); if ($r.Count -eq 0) { return $null }; return [string]$r[0] }
function QInt([string]$sql) { return [int](Q $sql) }
function Esc([string]$s) { return $s.Replace("\", "\\").Replace("'", "''") }
# Gives the matching users the test password. Login accepts BCrypt only, so the hash is copied from the
# admin test account (which signs in with -PasswordFile) instead of writing the password in clear text.
function Set-TestPassword([string]$where) {
    $null = Sql "UPDATE user u JOIN (SELECT password AS h FROM user WHERE emp_code='$AdminCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1) a SET u.password=a.h WHERE $where AND u.is_deleted=0" $Database
}

function New-Client {
    $h = New-Object System.Net.Http.HttpClientHandler
    $h.AllowAutoRedirect = $false
    $h.CookieContainer = New-Object System.Net.CookieContainer
    $c = New-Object System.Net.Http.HttpClient($h)
    $c.Timeout = [TimeSpan]::FromSeconds(120)
    return $c
}
function New-Message([string]$method, [string]$path, $data, [bool]$csrf) {
    $msg = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::new($method), "$BaseUrl/$path")
    $msg.Headers.Add('Accept', 'application/json')
    if ($method -ne 'GET') {
        if ($csrf) { $msg.Headers.Add('X-Portal-Request', '1') }
        $dict = New-Object 'System.Collections.Generic.Dictionary[string,string]'
        if ($data) { foreach ($k in $data.Keys) { $dict[[string]$k] = [string]$data[$k] } }
        $msg.Content = New-Object System.Net.Http.FormUrlEncodedContent($dict)
    }
    return $msg
}
function Read-Response($resp) {
    $body = $resp.Content.ReadAsStringAsync().Result
    $json = $null
    if ($resp.Content.Headers.ContentType -and $resp.Content.Headers.ContentType.MediaType -eq 'application/json' -and $body) { try { $json = $body | ConvertFrom-Json } catch { } }
    return [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $body; Json = $json; Type = "$($resp.Content.Headers.ContentType)"; Location = "$($resp.Headers.Location)" }
}
function Call($client, [string]$method, [string]$path, $data = $null, [switch]$NoCsrf) {
    if ($null -eq $client) { throw "No HTTP client for $method $path" }
    $task = $client.SendAsync((New-Message $method $path $data (-not $NoCsrf)))
    try { $null = $task.Wait() } catch { }
    if ($task.IsFaulted -or $null -eq $task.Result) { throw "$method $path failed: $($task.Status) $($task.Exception.InnerException.Message) $($task.Exception.InnerException.InnerException.Message)" }
    return Read-Response $task.Result
}
function CallPhoto($client, $bytes, [string]$fname, [string]$ctype, $fields, [string]$path = 'api/profile') {
    $mp = New-Object System.Net.Http.MultipartFormDataContent
    foreach ($k in $fields.Keys) { $mp.Add((New-Object System.Net.Http.StringContent([string]$fields[$k])), [string]$k) }
    if ($bytes) { $bc = New-Object System.Net.Http.ByteArrayContent(, $bytes); $bc.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse($ctype); $mp.Add($bc, 'photo', $fname) }
    $msg = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$BaseUrl/$path")
    $msg.Headers.Add('Accept', 'application/json'); $msg.Headers.Add('X-Portal-Request', '1'); $msg.Content = $mp
    $task = $client.SendAsync($msg); $null = $task.Wait()
    return Read-Response $task.Result
}
function Err($r) { if ($r.Json -and $r.Json.error) { return "HTTP $($r.Status): $($r.Json.error)" } return "HTTP $($r.Status)" }

function Login([string]$code, [string]$pw) {
    $c = New-Client
    $null = $c.GetAsync("$BaseUrl/login.jsp").Result
    $r = Call $c 'POST' 'login' @{ empCode = $code; password = $pw } -NoCsrf
    return @{ Client = $c; Response = $r }
}
function Kpi($dash, [string]$like) { $k = @($dash.kpis | Where-Object { $_.label -like $like }); if ($k.Count) { return [int]$k[0].value } return -1 }

# Invariant culture: with -Format, "/" becomes the culture's date separator (en-IN gives dd-MM-yyyy).
$today = [DateTime]::Now.ToString('dd/MM/yyyy', [Globalization.CultureInfo]::InvariantCulture)
$tag = 'QA-' + (Get-Date -Format 'yyyyMMddHHmmss')

# =====================================================================================
S 'Authentication'
$anon = New-Client
$r = Call $anon 'GET' 'api/dashboard'; Check 'API without session returns 401 JSON' ($r.Status -eq 401 -and $r.Json.error) (Err $r)
$r = Call $anon 'GET' 'portal.jsp?page=dashboard'; Check 'Page without session redirects to login' ($r.Status -eq 302 -and $r.Location -match 'login\.jsp') "HTTP $($r.Status) -> $($r.Location)"
$r = Call $anon 'GET' 'login.jsp'; Check 'login.jsp returns 200' ($r.Status -eq 200)
$bad = Login $EmployeeCode 'definitely-wrong-password'
Check 'Wrong password is rejected' ($bad.Response.Status -eq 200 -and $bad.Response.Body -match 'Invalid credentials') "HTTP $($bad.Response.Status)"
$empty = Login '' ''
Check 'Empty credentials show validation message' ($empty.Response.Body -match 'required')

$S = @{}
foreach ($pair in @(@('admin', $AdminCode), @('hod', $HodCode), @('emp', $EmployeeCode), @('hd', $HelpdeskCode), @('hod2', $OtherHodCode))) {
    $l = Login $pair[1] $Password
    Check "Login $($pair[0]) ($($pair[1])) redirects to portal" ($l.Response.Status -eq 302 -and $l.Response.Location -match 'portal\.jsp') "HTTP $($l.Response.Status) -> $($l.Response.Location)"
    $S[$pair[0]] = $l.Client
}

# =====================================================================================
S 'Pages per role (menu + 403 on forbidden direct URL)'
$allPages = 'dashboard','accommodation','allotment','allot','flats','users','engineers','helpdesk','complaints','maintenance','shift','news','reports','assets','profile'
$allowed = @{
    admin = $allPages
    hod   = 'dashboard','accommodation','users','helpdesk','complaints','shift','news','profile'
    emp   = 'dashboard','accommodation','allotment','helpdesk','complaints','shift','news','profile'
    hd    = 'dashboard','engineers','helpdesk','complaints','maintenance','news','reports','assets','profile'
}
foreach ($role in 'admin','hod','emp','hd') {
    $homePage = Call $S[$role] 'GET' 'portal.jsp?page=dashboard'
    if ($role -in 'hod', 'emp') {
        # Employee / HOD use the top-band layout: the menu is decided by the server (/api/home), not by sidebar links.
        $hm = (Call $S[$role] 'GET' 'api/home').Json
        $codeOf = if ($role -eq 'hod') { $HodCode } else { $EmployeeCode }
        $hasQ = (QInt "SELECT COUNT(*) FROM accommodation_allotment WHERE emp_code='$codeOf' AND COALESCE(is_deleted,0)=0 AND COALESCE(is_allocated,0)=0") -gt 0
        $expMenu = @('home') + $(if ($hasQ) { 'requests' }) + @('news', 'profile') + $(if ($role -eq 'hod') { 'queue', 'decided' })
        Check "$role top-band menu = $($expMenu -join ',')" ((@($hm.menu) -join ',') -eq ($expMenu -join ',')) ("menu: " + (@($hm.menu) -join ','))
        Check "$role page renders the band layout (no sidebar)" ($homePage.Status -eq 200 -and $homePage.Body -match 'cp-band' -and $homePage.Body -notmatch 'class="sidebar"') "HTTP $($homePage.Status)"
    } else {
    $menu = [regex]::Matches($homePage.Body, 'portal\.jsp\?page=([a-z]+)" class="nav-item') | ForEach-Object { $_.Groups[1].Value }
    # Super Admin has no Helpdesk menu item since 2026-11-26 (search opens a dialog instead, see browser-check
    # 'search-dialog-no-helpdesk'); ?page=helpdesk itself stays allowed and is checked below.
    $expMenu = @($allowed[$role] | Where-Object { -not ($role -eq 'admin' -and $_ -eq 'helpdesk') })
    $menuOk = (@(Compare-Object @($menu | Sort-Object -Unique) @($expMenu | Sort-Object -Unique)).Count -eq 0)
    Check "$role menu shows exactly its allowed modules" $menuOk ("menu: " + ($menu -join ','))
    }
    foreach ($pg in $allPages) {
        $r = Call $S[$role] 'GET' "portal.jsp?page=$pg"
        $expect = if ($allowed[$role] -contains $pg) { 200 } else { 403 }
        $clean = $r.Body -notmatch 'Exception|SQLException|stack trace'
        Check "$role page=$pg -> $expect" ($r.Status -eq $expect -and $clean) "HTTP $($r.Status)"
    }
}
$r = Call $S['emp'] 'GET' 'dashboard.jsp'; Check 'Legacy dashboard.jsp redirects into portal' ($r.Status -eq 302 -and $r.Location -match 'portal\.jsp') $r.Location
$r = Call $S['emp'] 'GET' 'newRequest.jsp'; Check 'Legacy newRequest.jsp redirects into portal' ($r.Status -eq 302 -and $r.Location -match 'portal\.jsp') $r.Location
$r = Call $S['emp'] 'GET' 'dbtest'; Check 'Employee /dbtest -> 403' ($r.Status -eq 403)
$r = Call $S['admin'] 'GET' 'dbtest'; Check 'Admin /dbtest -> 200 test schema' ($r.Status -eq 200 -and $r.Body -match $Database) $r.Body

# =====================================================================================
S 'API authorization matrix (GET)'
$matrix = [ordered]@{
    'api/dashboard'                    = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/accommodation-requests'       = @{ admin = 200; hod = 200; emp = 200; hd = 403 }
    'api/shifting-requests'            = @{ admin = 200; hod = 200; emp = 200; hd = 403 }
    'api/complaints'                   = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/users'                        = @{ admin = 200; hod = 200; emp = 403; hd = 403 }
    'api/users/me'                     = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/engineers'                    = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/registers/flats'              = @{ admin = 200; hod = 403; emp = 403; hd = 403 }
    'api/registers/allotments'         = @{ admin = 200; hod = 403; emp = 200; hd = 403 }
    'api/registers/assets'             = @{ admin = 200; hod = 403; emp = 403; hd = 200 }
    'api/registers/lookups'            = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/reports/summary'              = @{ admin = 200; hod = 403; emp = 403; hd = 200 }
    'api/news'                         = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/search?q=REQ1'                = @{ admin = 200; hod = 200; emp = 200; hd = 200 }
    'api/allotments/placements'        = @{ admin = 200; hod = 403; emp = 403; hd = 403 }
    'api/allotments/hierarchy?level=accommodations' = @{ admin = 200; hod = 403; emp = 403; hd = 403 }
    'api/allotments/flats?floor=1'     = @{ admin = 200; hod = 403; emp = 403; hd = 403 }
    'api/allotments/candidates'        = @{ admin = 200; hod = 403; emp = 403; hd = 403 }
    'api/accommodation-requests/form'  = @{ admin = 403; hod = 403; emp = 200; hd = 403 }
    'api/complaints/form'              = @{ admin = 403; hod = 403; emp = 200; hd = 403 }
}
foreach ($ep in $matrix.Keys) {
    foreach ($role in 'admin','hod','emp','hd') {
        $t0 = Get-Date; $r = Call $S[$role] 'GET' $ep; $ms = [int]((Get-Date) - $t0).TotalMilliseconds
        Check "$role GET $ep -> $($matrix[$ep][$role])" ($r.Status -eq $matrix[$ep][$role]) "$(Err $r) ($ms ms)"
    }
}
$r = Call $S['admin'] 'POST' 'api/news' @{ action = 'add'; title = 'x'; description = 'y' } -NoCsrf
Check 'POST without X-Portal-Request header -> 403' ($r.Status -eq 403) (Err $r)

# =====================================================================================
S 'Dashboard numbers vs SQL COUNT'
# HOD key = the HOD's login id (user.user_id), as matched by the original approver-dashboard (hodName == user.username).
$hodKey = Q "SELECT user_id FROM user WHERE emp_code='$HodCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$hodEmail = $hodKey
# Value the request stores in hod_name: the employee's own hod_emailId.
$empHod = Q "SELECT hod_emailId FROM user WHERE emp_code='$EmployeeCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$hdUser = QInt "SELECT MAX(user_pk_id) FROM user WHERE emp_code='$HelpdeskCode' AND is_deleted=0"
$cats = (@(Sql "SELECT asset_category_fk_id FROM helpdesk_cat_mapper WHERE user_fk_id=$hdUser" $Database -Raw) -join ',')
$teamA = "(a.hod_name='$(Esc $hodEmail)' OR EXISTS (SELECT 1 FROM user hu WHERE hu.emp_code=CONVERT(a.emp_code USING latin1) AND hu.is_deleted=0 AND hu.hod_emailId='$(Esc $hodEmail)'))"
$teamC = "EXISTS (SELECT 1 FROM user hu WHERE hu.emp_code=CONVERT(a.emp_code USING latin1) AND hu.is_deleted=0 AND hu.hod_emailId='$(Esc $hodEmail)')"
function DashChecks {
    param([string]$label)
    $d = (Call $S['admin'] 'GET' 'api/dashboard').Json
    Check "$label admin Pending Accommodation (1,2)" ((Kpi $d 'Pending Accommodation*') -eq (QInt "SELECT COUNT(*) FROM accom_request WHERE isDeleted=0 AND status IN (1,2)"))
    Check "$label admin Pending Shifting (1,2)" ((Kpi $d 'Pending Shifting*') -eq (QInt "SELECT COUNT(*) FROM shift_request WHERE isDeleted=0 AND status IN (1,2)"))
    Check "$label admin Open Complaints (7)" ((Kpi $d 'Open Complaints') -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND status=7"))
    Check "$label admin Engineer Assigned (9)" ((Kpi $d 'Engineer Assigned') -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND status=9"))
    Check "$label admin Final Approved (5)" ((Kpi $d 'Final Approved*') -eq (QInt "SELECT COUNT(*) FROM accom_request WHERE isDeleted=0 AND status=5"))
    Check "$label admin Active Users (user_status 0)" ((Kpi $d 'Active Users') -eq (QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND COALESCE(user_status,0)=0"))
    Check "$label admin Engineers" ((Kpi $d 'Engineers') -eq (QInt "SELECT COUNT(*) FROM engineer WHERE COALESCE(is_Deleted,0)=0"))
    Check "$label admin has no Total/Allotted/Vacant quarter cards" (@($d.kpis | Where-Object { $_.label -match 'Quarter|Vacant|Allotted' }).Count -eq 0)
    $h = (Call $S['hod'] 'GET' 'api/dashboard').Json
    Check "$label HOD accommodation awaiting review" ((Kpi $h 'Accommodation*Awaiting*') -eq (QInt "SELECT COUNT(*) FROM accom_request a WHERE a.isDeleted=0 AND a.status=1 AND $teamA"))
    Check "$label HOD shifting awaiting review" ((Kpi $h 'Shifting*Awaiting*') -eq (QInt "SELECT COUNT(*) FROM shift_request a WHERE a.isDeleted=0 AND a.status=1 AND $teamA"))
    Check "$label HOD approved with admin (2)" ((Kpi $h 'Approved*') -eq ((QInt "SELECT COUNT(*) FROM accom_request a WHERE a.isDeleted=0 AND a.status=2 AND $teamA") + (QInt "SELECT COUNT(*) FROM shift_request a WHERE a.isDeleted=0 AND a.status=2 AND $teamA")))
    Check "$label HOD team open complaints (7,9)" ((Kpi $h 'Team Open Complaints') -eq (QInt "SELECT COUNT(*) FROM complaint a WHERE a.isDeleted=0 AND a.status IN (7,9) AND $teamC"))
    Check "$label HOD team members" ((Kpi $h 'Team Members') -eq (QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND hod_emailId='$(Esc $hodEmail)'"))
    $e = (Call $S['emp'] 'GET' 'api/dashboard').Json
    Check "$label employee my accommodation requests" ((Kpi $e 'My Accommodation*') -eq (QInt "SELECT COUNT(*) FROM accom_request WHERE isDeleted=0 AND emp_code='$EmployeeCode'"))
    Check "$label employee my open complaints" ((Kpi $e 'My Open Complaints') -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND status IN (7,9) AND emp_code='$EmployeeCode'"))
    Check "$label employee my pending shifting" ((Kpi $e 'My Pending Shifting*') -eq (QInt "SELECT COUNT(*) FROM shift_request WHERE isDeleted=0 AND status IN (1,2) AND emp_code='$EmployeeCode'"))
    Check "$label employee my solved complaints" ((Kpi $e 'My Solved*') -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND status=3 AND emp_code='$EmployeeCode'"))
    $x = (Call $S['hd'] 'GET' 'api/dashboard').Json
    Check "$label helpdesk pending complaints (mapped categories)" ((Kpi $x 'Pending Complaints') -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND status=7 AND asset_category_fk_id IN ($cats)"))
    Check "$label helpdesk engineer assigned (mapped categories)" ((Kpi $x 'Engineer Assigned') -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND status=9 AND asset_category_fk_id IN ($cats)"))
    Check "$label helpdesk mapped categories" ((Kpi $x 'Mapped Categories') -eq (QInt "SELECT COUNT(*) FROM helpdesk_cat_mapper WHERE user_fk_id=$hdUser"))
    Check "$label helpdesk dashboard has no accommodation data" (-not ($x.breakdown | Where-Object { $_.module -eq 'Accommodation' }))
}
DashChecks 'before:'

# =====================================================================================
S 'Lists: scope, paging, sorting, search'
$r = (Call $S['admin'] 'GET' 'api/accommodation-requests?status=8&sort=date&dir=asc&page=2&pageSize=5').Json
Check 'Admin accommodation list total = SQL (status 8)' ($r.total -eq (QInt "SELECT COUNT(*) FROM accom_request WHERE isDeleted=0 AND status=8"))
Check 'Server paging returns 5 rows on page 2' (@($r.rows).Count -eq 5 -and $r.page -eq 2)
Check 'Status labels come from common_constant (8 = Alloted)' (@($r.rows | Where-Object { $_.status -ne 'Alloted' }).Count -eq 0)
$r = Call $S['admin'] 'GET' 'api/accommodation-requests?sort=status;DROP%20TABLE%20x&dir=sideways'
Check 'Unknown sort column is ignored (whitelist)' ($r.Status -eq 200)
$r = (Call $S['emp'] 'GET' 'api/accommodation-requests').Json
Check 'Employee sees only own accommodation requests' ($r.view -eq 'mine' -and @($r.rows | Where-Object { $_.employeeCode -ne $EmployeeCode }).Count -eq 0)
$r = (Call $S['hod'] 'GET' 'api/accommodation-requests?pageSize=100').Json
Check 'HOD list total = team SQL' ($r.view -eq 'team' -and $r.total -eq (QInt "SELECT COUNT(*) FROM accom_request a WHERE a.isDeleted=0 AND $teamA"))
$r = (Call $S['hd'] 'GET' 'api/complaints').Json
Check 'Helpdesk complaint list = mapped categories SQL' ($r.view -eq 'category' -and $r.total -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND asset_category_fk_id IN ($cats)"))
$r = (Call $S['admin'] 'GET' 'api/complaints?pageSize=20').Json
Check 'Complaint rows show names, not raw FK ids' (@($r.rows | Where-Object { $_.status -match '^\d+$' -or $_.engineer -match '^\d+$' -or $_.category -match '^\d+$' -or ($_.statusCode -and -not $_.status) }).Count -eq 0)
Check 'Complaint description comes from remark' (@($r.rows | Where-Object { $_.description }).Count -gt 0)
$r = (Call $S['admin'] 'GET' 'api/users?q=10002089').Json
Check 'User search finds employee 10002089' (@($r.rows | Where-Object { $_.employeeCode -eq '10002089' }).Count -ge 1)
$nm = @($r.rows | Where-Object { $_.employeeCode -eq '10002089' })[0].name
Check 'Employee name is not duplicated' ($nm -and ($nm -notmatch '^(.+) \1$')) $nm

# =====================================================================================
S 'Out-of-scope request IDs return 404'
$otherAccom = QInt "SELECT MAX(a.accom_req_pk_id) FROM accom_request a WHERE a.isDeleted=0 AND a.emp_code<>'$EmployeeCode' AND NOT $teamA"
$allotedReq = QInt "SELECT MIN(accom_req_pk_id) FROM accom_request WHERE isDeleted=0 AND status=8"
$otherCmp = QInt "SELECT MAX(a.complaint_pk_id) FROM complaint a WHERE a.isDeleted=0 AND a.emp_code<>'$EmployeeCode' AND NOT $teamC"
$r = Call $S['emp'] 'GET' "api/accommodation-requests/$otherAccom"; Check "Employee opens another employee's REQ$otherAccom -> 404" ($r.Status -eq 404) (Err $r)
$r = Call $S['emp'] 'GET' "api/complaints/$otherCmp"; Check "Employee opens another employee's CMP$otherCmp -> 404" ($r.Status -eq 404) (Err $r)
$r = Call $S['hod'] 'GET' "api/accommodation-requests/$otherAccom"; Check "HOD opens out-of-team REQ$otherAccom -> 404" ($r.Status -eq 404) (Err $r)
$r = Call $S['hod'] 'GET' "api/complaints/$otherCmp"; Check "HOD opens out-of-team CMP$otherCmp -> 404" ($r.Status -eq 404) (Err $r)
# Every live complaint is in a category mapped to the helpdesk user, so (on the disposable copy only) one
# complaint is moved to an unmapped category for this check and put back immediately afterwards.
$unmapped = Q "SELECT MIN(asset_category_pk_id) FROM asset_category WHERE asset_category_pk_id NOT IN ($cats)"
if ($unmapped -and $unmapped -ne 'NULL') {
    $origCat = Q "SELECT asset_category_fk_id FROM complaint WHERE complaint_pk_id=$otherCmp"
    $null = Sql "UPDATE complaint SET asset_category_fk_id=$unmapped WHERE complaint_pk_id=$otherCmp" $Database -Raw
    $r = Call $S['hd'] 'GET' "api/complaints/$otherCmp"; Check "Helpdesk opens unmapped-category CMP$otherCmp -> 404" ($r.Status -eq 404) (Err $r)
    $r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'resolve'; id = $otherCmp }; Check 'Helpdesk cannot act on unmapped category -> 403' ($r.Status -eq 403) (Err $r)
    $null = Sql "UPDATE complaint SET asset_category_fk_id=$origCat WHERE complaint_pk_id=$otherCmp" $Database -Raw
    Check 'Category of the borrowed complaint restored' ((Q "SELECT asset_category_fk_id FROM complaint WHERE complaint_pk_id=$otherCmp") -eq $origCat)
} else { Check 'Helpdesk unmapped-category check (skipped: every category is mapped)' $true 'skipped' }
$r = Call $S['admin'] 'GET' "api/accommodation-requests/$otherAccom"; Check "Admin opens REQ$otherAccom -> 200" ($r.Status -eq 200)
$d = $r.Json
Check 'Detail shows designation/department names (not FK numbers)' (($d.designation -notmatch '^\d+$') -and ($d.department -notmatch '^\d+$'))

# =====================================================================================
S 'Super Admin raises an accommodation request for an employee'
$empLogin = Q "SELECT user_id FROM user WHERE emp_code='$EmployeeCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$f = Call $S['admin'] 'GET' "api/accommodation-requests/form?employee=$EmployeeCode"
Check 'Admin loads the form for the employee (profile + HOD from the employee row)' ($f.Status -eq 200 -and $f.Json.employeeCode -eq $EmployeeCode -and $f.Json.hodEmail -eq $empHod -and -not $f.Json.openRequest) (Err $f)
foreach ($role in 'hod','emp','hd') { $r = Call $S[$role] 'GET' "api/accommodation-requests/form?employee=$EmployeeCode"; Check "$role cannot load another employee's form -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'GET' 'api/accommodation-requests/form?employee=NO-SUCH-EMP'; Check 'Unknown employee -> 404' ($r.Status -eq 404)
$raise = @{ action = 'submit-for'; employeeCode = $EmployeeCode; reason = "$tag raised by Super Admin`nsecond line"; currentAddress = "$tag current"; permanentAddress = "$tag permanent"; maritalStatus = 'Married'; children = '1';
    nearbyAddress = 'Sector 3'; requestedType = 'Double'; hodName = 'spoofed.hod@example.com'; reqBy = 'spoofed@example.com'; empCode = 'SPOOFED-1'; userFkId = '1' }
foreach ($role in 'hod','emp') { $r = Call $S[$role] 'POST' 'api/accommodation-requests' $raise; Check "$role cannot raise for another employee -> 403" ($r.Status -eq 403) (Err $r) }
$bad = $raise.Clone(); $bad.employeeCode = 'NO-SUCH-EMP'
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $bad; Check 'Raising for an unknown employee -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $raise
Check 'Super Admin raises a request for the employee' ($r.Status -eq 200 -and $r.Json.id -gt 0) (Err $r)
$A = [int]$r.Json.id
$stored = Q "SELECT CONCAT(status,'|',emp_code,'|',req_by,'|',COALESCE(user_fk_id,'NULL'),'|',hod_name,'|',COALESCE(first_name,'NULL'),'|',req_date,'|',isDeleted) FROM accom_request WHERE accom_req_pk_id=$A"
Check 'Stored like the original form: status 1, emp_code + req_by (login id) + hod_name (hod_emailId) from the user row, user_fk_id/first_name NULL; spoofed fields ignored' ($stored -eq "1|$EmployeeCode|$empLogin|NULL|$empHod|NULL|$today|0") $stored
$r = (Call $S['hod'] 'GET' 'api/accommodation-requests?status=1&pageSize=100').Json
Check "Appears in HOD $HodCode queue (team via HOD login id)" (@($r.rows | Where-Object { $_.id -eq $A }).Count -eq 1)
$r = (Call $S['hod'] 'GET' 'api/dashboard').Json; Check 'HOD dashboard counts it as awaiting review' ((Kpi $r 'Accommodation*Awaiting*') -ge 1)
$r = (Call $S['admin'] 'GET' 'api/accommodation-requests?status=1&pageSize=100').Json
$row = @($r.rows | Where-Object { $_.id -eq $A })[0]
Check 'Appears in the Super Admin queue with all 4 actions (2,4,5,6)' ($row -and (@($row.actions.status) -join ',') -eq '2,4,5,6') (@($row.actions.status) -join ',')
$r = (Call $S['hod'] 'GET' 'api/accommodation-requests?status=1&pageSize=100').Json
$row = @($r.rows | Where-Object { $_.id -eq $A })[0]
Check 'HOD row offers only the 2 HOD actions (2,4)' ((@($row.actions.status) -join ',') -eq '2,4') (@($row.actions.status) -join ',')
$r = (Call $S['emp'] 'GET' 'api/accommodation-requests').Json
$row = @($r.rows | Where-Object { $_.id -eq $A })[0]
Check 'Employee sees the request in "mine", without actions' ($row -and @($row.actions).Count -eq 0)
$r = Call $S['emp'] 'GET' "api/accommodation-requests/$A"; Check 'Employee opens the request detail' ($r.Status -eq 200 -and $r.Json.reason -match "raised by Super Admin`nsecond line")
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $raise; Check 'Admin raising a second open request -> 409' ($r.Status -eq 409) (Err $r)
$r = Call $S['emp'] 'POST' 'api/accommodation-requests' @{ action = 'submit'; reason = 'dup'; currentAddress = 'x'; permanentAddress = 'y'; maritalStatus = 'Single' }
Check 'Employee duplicate while the admin-raised request is open -> 409' ($r.Status -eq 409) (Err $r)
$r = Call $S['emp'] 'POST' 'api/accommodation-requests' @{ action = 'submit'; reason = ('x' * 300); currentAddress = 'x'; permanentAddress = 'y'; maritalStatus = 'Single' }
Check 'Over-length field -> 400' ($r.Status -eq 400) (Err $r)

# =====================================================================================
S 'Review actions (original Action dropdown: 2 / 4 / 5 / 6)'
$rev = { param($role, $id, $st) Call $S[$role] 'POST' 'api/accommodation-requests' @{ action = 'review'; id = $id; status = $st } }
foreach ($st in 2, 4, 5, 6) {
    $r = & $rev 'emp' $A $st; Check "Employee action $st -> 403" ($r.Status -eq 403) (Err $r)
    $r = & $rev 'hd' $A $st; Check "Helpdesk action $st -> 403" ($r.Status -eq 403) (Err $r)
}
foreach ($st in 2, 4) { $r = & $rev 'hod2' $A $st; Check "HOD outside the team (${OtherHodCode}) action $st -> 403 (scope)" ($r.Status -eq 403) (Err $r) }
$r = & $rev 'hod2' 999999999 2; Check 'Action on a request that does not exist -> 404' ($r.Status -eq 404) (Err $r)
$r = Call $S['hod2'] 'GET' "api/accommodation-requests/$A"; Check 'HOD outside the team cannot open it -> 404' ($r.Status -eq 404)
foreach ($st in 5, 6) { $r = & $rev 'hod' $A $st; Check "HOD cannot take HAC action $st (Super Admin only in the original) -> 403" ($r.Status -eq 403) (Err $r) }
$r = & $rev 'admin' $A 3; Check 'Unknown action code 3 -> 400' ($r.Status -eq 400)
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' @{ action = 'review'; id = $A; status = 2 } -NoCsrf; Check 'Review without CSRF header -> 403' ($r.Status -eq 403)
$r = & $rev 'hod' $A 2
Check 'HOD: Revised Approval By HOD -> status 2, label from common_constant' ($r.Status -eq 200 -and $r.Json.status -eq (Q "SELECT common_constant_name FROM common_constant WHERE common_constant_id=2") -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$A") -eq 2) (Err $r)
$r = & $rev 'hod' $A 2; Check 'Revised Approval again from status 2 -> 409' ($r.Status -eq 409) (Err $r)
$d = (Call $S['hod'] 'GET' "api/accommodation-requests/$A").Json
Check 'Detail modal now offers the HOD only Revised Rejection (4)' ((@($d.reviewActions.status) -join ',') -eq '4')
$r = & $rev 'hod' $A 4
Check 'HOD: Revised Rejection By HOD from 2 -> status 4' ($r.Status -eq 200 -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$A") -eq 4) (Err $r)
foreach ($st in 2, 4, 5, 6) { $r = & $rev 'admin' $A $st; Check "Super Admin action $st on a rejected (4) request -> 409" ($r.Status -eq 409) (Err $r) }
# A rejected request no longer blocks: the employee raises a new one.
$reason = "$tag line one`nline two of the reason"
$r = Call $S['emp'] 'POST' 'api/accommodation-requests' @{ action = 'submit'; reason = $reason; currentAddress = "$tag current address"; permanentAddress = "$tag permanent address"; maritalStatus = 'Married'; mobile = '9999999999'; employeeJoin = 'Transfer'; requestedType = 'Single'; nearbyAddress = 'Near sector 1'; children = '2'; empCode = 'SPOOFED-999' }
Check 'Employee submits a new request after the rejection' ($r.Status -eq 200 -and $r.Json.id -gt 0) (Err $r)
$A = [int]$r.Json.id
$stored = Q "SELECT CONCAT(status,'|',emp_code,'|',req_by,'|',COALESCE(user_fk_id,'NULL'),'|',hod_name) FROM accom_request WHERE accom_req_pk_id=$A"
Check 'Employee submission stored with the same original values (spoofed code ignored)' ($stored -eq "1|$EmployeeCode|$empLogin|NULL|$empHod") $stored
$d = (Call $S['hod'] 'GET' "api/accommodation-requests/$A").Json
Check 'Detail keeps line breaks in reason' ($d.reason -match "line one`nline two")
$r = & $rev 'admin' $A 2; Check 'Super Admin can use the HOD action too: Revised Approval By HOD -> 2' ($r.Status -eq 200 -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$A") -eq 2) (Err $r)
$r = & $rev 'admin' $A 5; Check 'Super Admin: Approved By HAC -> 5 Final Approved' ($r.Status -eq 200 -and $r.Json.status -eq 'Final Approved' -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$A") -eq 5) (Err $r)
foreach ($st in 2, 4, 5, 6) { $r = & $rev 'admin' $A $st; Check "Action $st on a Final Approved (5) request -> 409" ($r.Status -eq 409) (Err $r) }
$r = & $rev 'hod' $A 4; Check 'HOD action on a Final Approved request -> 409' ($r.Status -eq 409) (Err $r)
# HAC directly from 1 (the original admin dropdown offers it on Pending By HOD rows) and HAC rejection.
$hacReq = QInt "SELECT MIN(a.accom_req_pk_id) FROM accom_request a WHERE a.isDeleted=0 AND a.status=1 AND a.emp_code NOT IN ('$EmployeeCode','$AdminCode')"
$r = & $rev 'admin' $hacReq 6; Check "Super Admin: Rejected By HAC directly from Pending By HOD (REQ$hacReq) -> 6" ($r.Status -eq 200 -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$hacReq") -eq 6) (Err $r)
# Nobody reviews their own request (original: no dropdown when empCode == user.empCode).
$own = $raise.Clone(); $own.employeeCode = $AdminCode
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $own; $ownId = [int]$r.Json.id
Check 'Super Admin raises a request for himself (setup)' ($r.Status -eq 200) (Err $r)
$r = & $rev 'admin' $ownId 5; Check 'Super Admin cannot review his own request -> 403' ($r.Status -eq 403) (Err $r)
$r = (Call $S['emp'] 'GET' "api/accommodation-requests/$A").Json; Check 'Employee sees "Final Approved"' ($r.status -eq 'Final Approved')
$r = (Call $S['admin'] 'GET' "api/accommodation-requests/$A").Json; Check 'Admin detail offers Allot quarter' ($r.canAllot -eq $true)

# =====================================================================================
S 'Book (5 -> 8): validation, concurrency, double-booking'
$pl = (Call $S['admin'] 'GET' 'api/allotments/placements?pageSize=50').Json
Check 'Vacant placements listed = SQL vacant flats with full hierarchy' ($pl.total -gt 0) "total $($pl.total)"
$rows = @($pl.rows); $P1 = $rows[0]; $P2 = @($rows | Where-Object { $_.flatId -ne $P1.flatId -and $_.floorId -ne $P1.floorId })[0]; $P3 = @($rows | Where-Object { $_.flatId -ne $P1.flatId -and $_.flatId -ne $P2.flatId })[0]
$B = QInt "SELECT MIN(a.accom_req_pk_id) FROM accom_request a WHERE a.isDeleted=0 AND a.status=5 AND a.emp_code<>'$EmployeeCode' AND NOT EXISTS (SELECT 1 FROM accommodation_allotment x WHERE x.emp_code=a.emp_code AND COALESCE(x.is_deleted,0)=0 AND COALESCE(x.is_allocated,0)=0)"
$bookData = { param($req, $p) @{ action = 'book'; type = 'accommodation'; requestId = $req; flatId = $p.flatId; floorId = $p.floorId; towerId = $p.towerId; subAccommodationId = $p.subAccommodationId; bookingDate = $today } }
$r = Call $S['emp'] 'POST' 'api/allotments' (& $bookData $A $P1); Check 'Employee cannot book -> 403' ($r.Status -eq 403)
$r = Call $S['hd'] 'POST' 'api/allotments' (& $bookData $A $P1); Check 'Helpdesk cannot book -> 403' ($r.Status -eq 403)
$bad = & $bookData $A $P1; $bad.floorId = $P2.floorId
$r = Call $S['admin'] 'POST' 'api/allotments' $bad; Check 'Flat not in the selected floor -> 400' ($r.Status -eq 400) (Err $r)
$bad = & $bookData $A $P1; $bad.bookingDate = '31/02/2026'
$r = Call $S['admin'] 'POST' 'api/allotments' $bad; Check 'Invalid booking date -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['admin'] 'POST' 'api/allotments' (& $bookData $allotedReq $P1); Check "Request not at status 5 (REQ$allotedReq, Alloted) -> 409" ($r.Status -eq 409) (Err $r)
# Two admins book the same flat at the same moment for two different Final Approved requests.
$t1 = $S['admin'].SendAsync((New-Message 'POST' 'api/allotments' (& $bookData $A $P1) $true))
$t2 = $S['admin'].SendAsync((New-Message 'POST' 'api/allotments' (& $bookData $B $P1) $true))
[System.Threading.Tasks.Task]::WaitAll(@($t1, $t2))
$r1 = Read-Response $t1.Result; $r2 = Read-Response $t2.Result
Check 'Parallel booking of one flat: exactly one succeeds, the other gets 409' (((@($r1.Status, $r2.Status) | Sort-Object) -join ',') -eq '200,409') "A: $(Err $r1) / B: $(Err $r2)"
Check 'Flat has exactly one current allotment after the race' ((QInt "SELECT COUNT(*) FROM accommodation_allotment WHERE flat_fk_id=$($P1.flatId) AND COALESCE(is_allocated,0)=0") -eq 1)
$loser = if ($r1.Status -eq 200) { $B } else { $A }
Check 'Losing request was left at Final Approved (5)' ((QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$loser") -eq 5)
$r = Call $S['admin'] 'POST' 'api/allotments' (& $bookData $loser $P2); Check 'Loser books another vacant flat -> 200' ($r.Status -eq 200) (Err $r)
$flatA = if ($loser -eq $A) { $P2 } else { $P1 }
$flatB = if ($loser -eq $A) { $P1 } else { $P2 }
$r = Call $S['admin'] 'POST' 'api/allotments' (& $bookData $A $P3); Check 'Booking an already allotted request again -> 409' ($r.Status -eq 409) (Err $r)
$row = Q "SELECT CONCAT(status,'|',flat_fk_id) FROM accom_request WHERE accom_req_pk_id=$A"
Check "REQ$A is Alloted (8) with flat $($flatA.flatId)" ($row -eq "8|$($flatA.flatId)") $row
$al = Q "SELECT CONCAT(COALESCE(is_allocated,'null'),'|',booked_by,'|',booking_date,'|',floo_fk_id,'|',tower_fk_id,'|',sub_accommodation_fk_id,'|',COALESCE(user_fk_id,'NULL')) FROM accommodation_allotment WHERE emp_code='$EmployeeCode' AND flat_fk_id=$($flatA.flatId) ORDER BY allotment_pk_id DESC LIMIT 1"
$adminUser = QInt "SELECT MAX(user_pk_id) FROM user WHERE emp_code='$AdminCode' AND is_deleted=0"
Check 'Allotment row: is_allocated 0, booked_by admin, date, hierarchy, user_fk_id NULL' ($al -eq "0|$adminUser|$today|$($flatA.floorId)|$($flatA.towerId)|$($flatA.subAccommodationId)|NULL") $al
Check 'flat.isBooked = 1' ((QInt "SELECT isBooked FROM flat WHERE flat_pk_id=$($flatA.flatId)") -eq 1)
$prof = (Call $S['emp'] 'GET' 'api/users/me').Json
Check 'Employee profile shows the new current allotment' ($prof.allotment.flat -eq $flatA.flat) "$($prof.allotment.flat)"

# =====================================================================================
S 'Complaint workflow: submit -> assign -> progress -> resolve'
$pair = @(Sql "SELECT m.asset_category_fk_id, s.enggSubCategory_pk_id FROM helpdesk_cat_mapper m JOIN asset_category ac ON ac.asset_category_pk_id=m.asset_category_fk_id AND COALESCE(ac.is_deleted,0)=0 JOIN enggsubcategory s ON s.assetCategory_fk_id=m.asset_category_fk_id AND COALESCE(s.is_Deleted,0)=0 WHERE m.user_fk_id=$hdUser ORDER BY m.asset_category_fk_id LIMIT 1" $Database -Raw)[0] -split "`t"
$cat = [int]$pair[0]; $sub = [int]$pair[1]
$wrongSub = QInt "SELECT MIN(enggSubCategory_pk_id) FROM enggsubcategory WHERE assetCategory_fk_id<>$cat AND COALESCE(is_Deleted,0)=0"
$cf = (Call $S['emp'] 'GET' 'api/complaints/form').Json
Check 'Complaint form has the current quarter and priorities 17/18/19' ($cf.profile.flatId -eq $flatA.flatId -and (@($cf.priorities.id) -join ',') -eq '17,18,19')
$r = Call $S['emp'] 'POST' 'api/complaints' @{ action = 'submit'; categoryId = $cat; subcategoryId = $sub; remarks = 'x'; priority = '2' }; Check 'Priority 2 (old bug) -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['emp'] 'POST' 'api/complaints' @{ action = 'submit'; categoryId = $cat; subcategoryId = $wrongSub; remarks = 'x'; priority = '18' }; Check 'Mismatched category/subcategory -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['emp'] 'POST' 'api/complaints' @{ action = 'submit'; categoryId = $cat; subcategoryId = $sub; remarks = "$tag tap leaking in kitchen"; priority = '18' }
Check 'Employee submits complaint' ($r.Status -eq 200 -and $r.Json.id -gt 0) (Err $r)
$C = [int]$r.Json.id
Check 'Stored: status 7, priority 18, remark, flat from allotment' ((Q "SELECT CONCAT(status,'|',priority_level,'|',flat_fk_id,'|',remark) FROM complaint WHERE complaint_pk_id=$C") -eq "7|18|$($flatA.flatId)|$tag tap leaking in kitchen")
Check 'complaintsubcatmap row written' ((QInt "SELECT COUNT(*) FROM complaintsubcatmap WHERE complaint_fk_id=$C AND asset_category_fk_id=$cat AND enggSubCategory_fk_id=$sub") -eq 1)
$r = (Call $S['hod'] 'GET' "api/complaints/$C").Json; Check 'HOD sees team complaint read-only' ($r.id -eq $C -and -not $r.canAssign -and -not $r.canResolve)
$r = (Call $S['hd'] 'GET' "api/complaints/$C").Json; Check 'Helpdesk detail shows quarter hierarchy names' ($r.flat -eq $flatA.flat -and $r.tower -and $r.category -and $r.canAssign)
$eng = QInt "SELECT MIN(engineer_pk_id) FROM engineer WHERE COALESCE(is_Deleted,0)=0"
$r = Call $S['emp'] 'POST' 'api/complaints' @{ action = 'assign'; id = $C; engineerId = $eng }; Check 'Employee cannot assign -> 403' ($r.Status -eq 403)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'assign'; id = $C; engineerId = $eng }
Check 'Helpdesk (task 12) assigns engineer -> status 9 + engineer_history' ($r.Status -eq 200 -and (Q "SELECT CONCAT(status,'|',engineer_fk_id) FROM complaint WHERE complaint_pk_id=$C") -eq "9|$eng" -and (QInt "SELECT COUNT(*) FROM engineer_history WHERE complaint_id=$C") -eq 1) (Err $r)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'progress'; id = $C; progressStatus = '23' }; Check 'Progress 23 (Completed) must use Resolve -> 400' ($r.Status -eq 400)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'progress'; id = $C; progressStatus = '24'; comments = "$tag plumber visited" }
Check 'Helpdesk (task 13) sets In Process (24) with comments' ($r.Status -eq 200 -and (Q "SELECT CONCAT(complaint_status,'|',comments) FROM complaint WHERE complaint_pk_id=$C") -eq "24|$tag plumber visited") (Err $r)
$r = Call $S['admin'] 'POST' 'api/complaints' @{ action = 'resolve'; id = $C; comments = "$tag fixed" }
Check 'Admin resolves -> 3, progress 23, solved today, closed_by admin' ($r.Status -eq 200 -and (Q "SELECT CONCAT(status,'|',complaint_status,'|',complaint_solved_date,'|',complaint_closed_by) FROM complaint WHERE complaint_pk_id=$C") -eq "3|23|$today|$adminUser") (Err $r)
$r = Call $S['admin'] 'POST' 'api/complaints' @{ action = 'resolve'; id = $C }; Check 'Second resolve -> 409' ($r.Status -eq 409)

S 'Round 5: expected date, TAT, job card data, complaints CSV, Edit User company/location, status e-mails'
$hasCol = (QInt "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='$Database' AND TABLE_NAME='complaint' AND COLUMN_NAME='expected_date'") -eq 1
$r = Call $S['emp'] 'POST' 'api/complaints' @{ action = 'submit'; categoryId = $cat; subcategoryId = $sub; remarks = "$tag round5 complaint"; priority = '18' }
Check 'Round 5: employee submits a second complaint' ($r.Status -eq 200 -and $r.Json.id -gt 0) (Err $r); $C2 = [int]$r.Json.id
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'assign'; id = $C2; engineerId = $eng }; Check 'Round 5: helpdesk assigns engineer' ($r.Status -eq 200) (Err $r)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'progress'; id = $C2; progressStatus = '25' }; Check 'Under Observation without a date -> 400' ($r.Status -eq 400 -and $r.Json.error -match 'date') (Err $r)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'progress'; id = $C2; progressStatus = '26'; expectedDate = '2020-01-01' }; Check 'Customer Not Available with a past date -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'progress'; id = $C2; progressStatus = '26'; expectedDate = 'tomorrow' }; Check 'Customer Not Available with a bad date -> 400' ($r.Status -eq 400) (Err $r)
$due = (Get-Date).AddDays(5); $dueIso = $due.ToString('yyyy-MM-dd'); $dueDmy = $due.ToString('dd/MM/yyyy', [Globalization.CultureInfo]::InvariantCulture)
$r = Call $S['hd'] 'POST' 'api/complaints' @{ action = 'progress'; id = $C2; progressStatus = '27'; expectedDate = $dueIso; comments = "$tag waiting for tap" }; Check 'Material Not Available with a future date -> 200' ($r.Status -eq 200) (Err $r)
if ($hasCol) { Check 'expected_date stored in its own column' ((Q "SELECT expected_date FROM complaint WHERE complaint_pk_id=$C2") -eq $dueIso) } else { Check 'Without the column the date is kept in the comment' ((Q "SELECT comments FROM complaint WHERE complaint_pk_id=$C2") -match [regex]::Escape($dueDmy)) }
$r = (Call $S['hd'] 'GET' "api/complaints/$C2").Json
Check 'Detail carries every job-card field' ($r.employeeName -and $r.employeeCode -and $r.email -ne $null -and $r.flat -and $r.tower -and $r.category -and $r.subcategory -and $r.description -and $r.requestDate -and $r.priority -and $r.engineer -and $r.engineerContact -ne $null -and $r.accommodation -and $r.floor)
if ($hasCol) { Check 'Detail shows the expected date (dd/MM/yyyy) and TAT' ($r.expectedDate -eq $dueDmy -and $r.tatDays -eq 0) "expected=$($r.expectedDate) tat=$($r.tatDays)" }
$r = (Call $S['admin'] 'GET' "api/complaints?q=CMP$C2").Json; Check 'List row has tatDays for an open complaint' ($r.rows.Count -eq 1 -and $r.rows[0].tatDays -eq 0)
$sqlTat = QInt "SELECT DATEDIFF(STR_TO_DATE(complaint_solved_date,'%d/%m/%Y'),STR_TO_DATE(complaint_date,'%d/%m/%Y')) FROM complaint WHERE complaint_pk_id=$C"
$r = (Call $S['admin'] 'GET' "api/complaints?q=CMP$C").Json; Check 'TAT of a solved complaint = solved date - raised date' ($r.rows.Count -eq 1 -and $r.rows[0].tatDays -eq $sqlTat) "api=$($r.rows[0].tatDays) sql=$sqlTat"
$r = Call $S['admin'] 'GET' 'api/complaints?sort=tat&dir=desc&pageSize=5'; Check 'Complaints sort by TAT' ($r.Status -eq 200 -and $r.Json.rows.Count -gt 0)
$r = (Call $S['admin'] 'GET' "api/complaints?category=$cat&pageSize=100").Json; Check 'Category filter returns only that category' (@($r.rows | Where-Object { $_.category -ne (Q "SELECT asset_category_name FROM asset_category WHERE asset_category_pk_id=$cat") }).Count -eq 0 -and $r.total -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND asset_category_fk_id=$cat"))
# =====================================================================================
S 'Shifting workflow: HOD reject, then approve -> final -> Book new quarter'
$r = Call $S['emp'] 'POST' 'api/shifting-requests' @{ action = 'submit'; requestedQuarterType = 'Type C'; reason = "$tag need bigger quarter"; nearbyAddress = 'Sector 2' }
Check 'Employee submits shifting request' ($r.Status -eq 200) (Err $r)
$S1 = [int]$r.Json.id
$empLogin = Q "SELECT user_id FROM user WHERE emp_code='$EmployeeCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
Check 'Shift stored with status 1, current quarter, HOD (hod_emailId) and shift_req_by = login id' ((Q "SELECT CONCAT(status,'|',flat_fk_id,'|',hod_name,'|',shift_req_by) FROM shift_request WHERE shift_req_pk_id=$S1") -eq "1|$($flatA.flatId)|$empHod|$empLogin")
$r = Call $S['emp'] 'POST' 'api/shifting-requests' @{ action = 'submit'; requestedQuarterType = 'Type C'; reason = 'dup' }; Check 'Duplicate shifting request -> 409' ($r.Status -eq 409)
$srev = { param($role, $id, $st) Call $S[$role] 'POST' 'api/shifting-requests' @{ action = 'review'; id = $id; status = $st } }
$row = @((Call $S['admin'] 'GET' 'api/shifting-requests?status=1&pageSize=100').Json.rows | Where-Object { $_.id -eq $S1 })[0]
Check 'Shift row in the Super Admin queue offers 2,4,5,6' ((@($row.actions.status) -join ',') -eq '2,4,5,6') (@($row.actions.status) -join ',')
$row = @((Call $S['hod'] 'GET' 'api/shifting-requests?status=1&pageSize=100').Json.rows | Where-Object { $_.id -eq $S1 })[0]
Check 'Shift row in the HOD queue offers 2,4' ((@($row.actions.status) -join ',') -eq '2,4') (@($row.actions.status) -join ',')
foreach ($st in 2, 4, 5, 6) { $r = & $srev 'emp' $S1 $st; Check "Employee shift action $st -> 403" ($r.Status -eq 403) }
$r = & $srev 'hod2' $S1 4; Check 'Out-of-team HOD shift action -> 403 (scope)' ($r.Status -eq 403) (Err $r)
$r = & $srev 'hod' $S1 5; Check 'HOD cannot take the HAC action on a shift -> 403' ($r.Status -eq 403) (Err $r)
$r = & $srev 'hod' $S1 4; Check 'HOD: Revised Rejection By HOD on the shift -> 4' ($r.Status -eq 200 -and (QInt "SELECT status FROM shift_request WHERE shift_req_pk_id=$S1") -eq 4) (Err $r)
$r = Call $S['admin'] 'POST' 'api/shifting-requests' @{ action = 'final-approve'; id = $S1 }; Check 'Admin cannot approve a rejected request -> 409' ($r.Status -eq 409)
$r = Call $S['emp'] 'POST' 'api/shifting-requests' @{ action = 'final-approve'; id = $S1 }; Check 'Employee cannot final-approve -> 403' ($r.Status -eq 403)
$r = Call $S['emp'] 'POST' 'api/shifting-requests' @{ action = 'submit'; requestedQuarterType = 'Type C'; reason = "$tag second attempt" }; $S2 = [int]$r.Json.id
Check 'New shifting request allowed after rejection' ($r.Status -eq 200) (Err $r)
$r = & $srev 'hod' $S2 2; Check 'HOD: Revised Approval By HOD on the shift -> 2' ($r.Status -eq 200 -and (QInt "SELECT status FROM shift_request WHERE shift_req_pk_id=$S2") -eq 2) (Err $r)
$r = & $srev 'hod' $S2 2; Check 'Repeated Revised Approval on the shift -> 409' ($r.Status -eq 409)
$r = & $srev 'admin' $S2 5; Check 'Super Admin: Approved By HAC on the shift -> 5' ($r.Status -eq 200 -and (QInt "SELECT status FROM shift_request WHERE shift_req_pk_id=$S2") -eq 5) (Err $r)
$sb = & $bookData $S2 $P3; $sb.type = 'shift'
$r = Call $S['admin'] 'POST' 'api/allotments' $sb; Check 'Admin books new quarter for the shifting request' ($r.Status -eq 200) (Err $r)
Check 'Shift request is Alloted (8) with the new flat' ((Q "SELECT CONCAT(status,'|',flat_fk_id) FROM shift_request WHERE shift_req_pk_id=$S2") -eq "8|$($P3.flatId)")

# =====================================================================================
S 'Vacate (8 -> 10 Temporary / 11 Permanent)'
$altA = QInt "SELECT MAX(allotment_pk_id) FROM accommodation_allotment WHERE emp_code='$EmployeeCode' AND flat_fk_id=$($flatA.flatId)"
$altS = QInt "SELECT MAX(allotment_pk_id) FROM accommodation_allotment WHERE emp_code='$EmployeeCode' AND flat_fk_id=$($P3.flatId)"
$empB = Q "SELECT emp_code FROM accom_request WHERE accom_req_pk_id=$B"
$altB = QInt "SELECT MAX(allotment_pk_id) FROM accommodation_allotment WHERE emp_code='$(Esc $empB)' AND flat_fk_id=$($flatB.flatId)"
$r = Call $S['emp'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $altA; status = '10' }; Check 'Employee cannot vacate -> 403' ($r.Status -eq 403)
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $altA; status = '12' }; Check 'Vacate status other than 10/11 -> 400' ($r.Status -eq 400)
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $altA; status = '10'; vacantDate = $today }
Check 'Temporary vacate of the old quarter -> 200' ($r.Status -eq 200) (Err $r)
Check 'Old quarter: allotment is_allocated 1 + vacant date, REQ status 10, flat released' ((Q "SELECT CONCAT(a.is_allocated,'|',a.vacant_date,'|',r.status,'|',f.isBooked) FROM accommodation_allotment a JOIN accom_request r ON r.accom_req_pk_id=$A JOIN flat f ON f.flat_pk_id=a.flat_fk_id WHERE a.allotment_pk_id=$altA") -eq "1|$today|10|0")
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $altA; status = '10' }; Check 'Vacating twice -> 409' ($r.Status -eq 409)
$r = Call $S['emp'] 'POST' 'api/accommodation-requests' @{ action = 'submit'; reason = 'again'; currentAddress = 'x'; permanentAddress = 'y'; maritalStatus = 'Single' }
# Since Dashboards v4 the quarter-holder rule comes first: by now the employee holds the NEW quarter (shifting), so a new request is refused with 403.
Check 'Employee who holds a quarter: new accommodation request -> 403 (rule B; the temporary-vacate request alone would have given 409)' ($r.Status -eq 403) (Err $r)
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $altS; status = '11' }
Check 'Permanent vacate of the shifting allotment -> SFTREQ status 11, flat released' ($r.Status -eq 200 -and (Q "SELECT CONCAT(s.status,'|',f.isBooked) FROM shift_request s JOIN flat f ON f.flat_pk_id=$($P3.flatId) WHERE s.shift_req_pk_id=$S2") -eq "11|0") (Err $r)
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $altB; status = '11' }
Check "Permanent vacate of REQ$B allotment -> 11" ($r.Status -eq 200 -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$B") -eq 11) (Err $r)

# =====================================================================================
S 'Allotment screen: cascade, flat list vs SQL, Allot / Vacate'
$accs = @((Call $S['admin'] 'GET' 'api/allotments/hierarchy?level=accommodations').Json)
Check 'Accommodation Type list = SQL' ($accs.Count -eq (QInt "SELECT COUNT(*) FROM accommodation WHERE COALESCE(is_deleted,0)=0") -and $accs.Count -gt 0) "$($accs.Count)"
$fresh = @((Call $S['admin'] 'GET' 'api/allotments/placements?pageSize=100').Json.rows)
$floorsPicked = @($fresh | Group-Object floorId | Select-Object -First 3 | ForEach-Object { $_.Group[0] })
Check 'Three floors with vacant flats picked for the comparison' ($floorsPicked.Count -eq 3)
$p0 = $floorsPicked[0]
$subs = @((Call $S['admin'] 'GET' "api/allotments/hierarchy?level=subs&parent=$($p0.accommodationId)").Json)
Check 'Sub Accom level loads (= SQL) and contains the chain' ($subs.Count -eq (QInt "SELECT COUNT(DISTINCT s.sub_accommodation_pk_id) FROM acco_sub_acco_map m JOIN sub_accommodation s ON s.sub_accommodation_pk_id=CAST(m.sub_accommodation_fk_id AS UNSIGNED) WHERE m.accommodation_fk_id='$($p0.accommodationId)' AND COALESCE(s.is_deleted,0)=0") -and @($subs.id) -contains $p0.subAccommodationId)
$towers = @((Call $S['admin'] 'GET' "api/allotments/hierarchy?level=towers&parent=$($p0.subAccommodationId)").Json)
Check 'Tower level loads (= SQL) and contains the chain' ($towers.Count -eq (QInt "SELECT COUNT(DISTINCT t.tower_pk_id) FROM sub_acco_tower_map m JOIN tower t ON t.tower_pk_id=CAST(m.tower_fk_id AS UNSIGNED) WHERE m.sub_accommodation_fk_id='$($p0.subAccommodationId)' AND COALESCE(t.isDeleted,0)=0") -and @($towers.id) -contains $p0.towerId)
$floors = @((Call $S['admin'] 'GET' "api/allotments/hierarchy?level=floors&parent=$($p0.towerId)").Json)
Check 'Floor level loads (= SQL) and contains the chain' ($floors.Count -eq (QInt "SELECT COUNT(DISTINCT f.floor_pk_id) FROM tower_floor_map m JOIN floor f ON f.floor_pk_id=CAST(m.floor_fk_id AS UNSIGNED) WHERE m.tower_fk_id='$($p0.towerId)' AND COALESCE(f.isDeleted,0)=0") -and @($floors.id) -contains $p0.floorId)
$r = Call $S['admin'] 'GET' 'api/allotments/hierarchy?level=bogus'; Check 'Unknown hierarchy level -> 400' ($r.Status -eq 400)
foreach ($fp in $floorsPicked) {
    $api = (Call $S['admin'] 'GET' "api/allotments/flats?floor=$($fp.floorId)").Json
    $apiRows = @($api.flats | ForEach-Object { "$($_.id)|$($_.status)|$(if ($_.employeeCode) { $_.employeeCode } else { '-' })|$(if ($_.warning) { 'W' } else { '' })" })
    $sqlRows = @(Sql "SELECT CONCAT(f.flat_pk_id,'|',IF(x.n>0,'Occupied','Vacant'),'|',COALESCE(cur.emp_code,'-'),'|',IF(x.n>1 OR (x.n>0)<>(COALESCE(f.isBooked,0)=1),'W','')) FROM flat f
        JOIN (SELECT f2.flat_pk_id id, (SELECT COUNT(*) FROM accommodation_allotment a WHERE a.flat_fk_id=f2.flat_pk_id AND COALESCE(a.is_deleted,0)=0 AND COALESCE(a.is_allocated,0)=0) n FROM flat f2) x ON x.id=f.flat_pk_id
        LEFT JOIN accommodation_allotment cur ON cur.allotment_pk_id=(SELECT MAX(a.allotment_pk_id) FROM accommodation_allotment a WHERE a.flat_fk_id=f.flat_pk_id AND COALESCE(a.is_deleted,0)=0 AND COALESCE(a.is_allocated,0)=0)
        WHERE f.isDeleted=0 AND f.flat_pk_id IN (SELECT CAST(flat_fk_id AS UNSIGNED) FROM floor_flat_map WHERE floor_fk_id='$($fp.floorId)') ORDER BY f.flat_pk_id" $Database -Raw)
    Check "Floor $($fp.floor) ($($fp.tower)): $($apiRows.Count) flats - Occupied/Vacant, Allocated to and warnings = SQL" (($apiRows -join ';') -eq ($sqlRows -join ';') -and $apiRows.Count -gt 0) ("api " + ($apiRows -join ';') + " / sql " + ($sqlRows -join ';'))
    Check "Floor $($fp.floor): totals add up" ($api.total -eq $apiRows.Count -and ($api.occupied + $api.vacant) -eq $api.total)
}
$flatList = (Call $S['admin'] 'GET' "api/allotments/flats?floor=$($p0.floorId)").Json.flats
$target = @($flatList | Where-Object { $_.canAllot -and $_.id -eq $p0.flatId })[0]
Check 'Vacant flat offers Allot (and no Vacate)' ($target -and -not $target.canVacate) "$($p0.flat)"
$cands = @((Call $S['admin'] 'GET' 'api/allotments/candidates').Json.rows)
Check 'Allot list = Final Approved accommodation (no quarter held) + shifting requests (SQL)' ($cands.Count -eq [Math]::Min(50, (QInt "SELECT (SELECT COUNT(*) FROM accom_request a WHERE a.isDeleted=0 AND a.status=5 AND NOT EXISTS (SELECT 1 FROM accommodation_allotment x WHERE x.emp_code=a.emp_code AND COALESCE(x.is_deleted,0)=0 AND COALESCE(x.is_allocated,0)=0)) + (SELECT COUNT(*) FROM shift_request WHERE isDeleted=0 AND status=5)"))) "$($cands.Count)"
$cand = @($cands | Where-Object { $_.type -eq 'accommodation' })[0]
$found = @((Call $S['admin'] 'GET' "api/allotments/candidates?q=$($cand.employeeCode)").Json.rows | Where-Object { $_.id -eq $cand.id })
Check 'Allot list is searchable by employee code' ($found.Count -eq 1)
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'book'; type = $cand.type; requestId = $cand.id; flatId = $p0.flatId; floorId = $p0.floorId; towerId = $p0.towerId; subAccommodationId = $p0.subAccommodationId; bookingDate = $today }
Check "Allot $($p0.flat) to $($cand.requestCode) from the screen (existing Book logic)" ($r.Status -eq 200) (Err $r)
Check 'Request becomes 8 Alloted and the flat is booked' ((Q "SELECT CONCAT(r.status,'|',f.isBooked) FROM accom_request r JOIN flat f ON f.flat_pk_id=$($p0.flatId) WHERE r.accom_req_pk_id=$($cand.id)") -eq '8|1')
$after = @((Call $S['admin'] 'GET' "api/allotments/flats?floor=$($p0.floorId)").Json.flats | Where-Object { $_.id -eq $p0.flatId })[0]
Check 'Flat list now shows Occupied, allocated to that employee, Vacate offered' ($after.status -eq 'Occupied' -and $after.employeeCode -eq $cand.employeeCode -and $after.canVacate -and -not $after.canAllot -and -not $after.warning)
$r = Call $S['admin'] 'POST' 'api/allotments' @{ action = 'vacate'; allotmentId = $after.allotmentId; status = '11'; vacantDate = $today }
Check 'Vacate (Permanent) from the screen (existing Vacate logic) -> request 11, flat released' ($r.Status -eq 200 -and (Q "SELECT CONCAT(r.status,'|',f.isBooked) FROM accom_request r JOIN flat f ON f.flat_pk_id=$($p0.flatId) WHERE r.accom_req_pk_id=$($cand.id)") -eq '11|0') (Err $r)
$after = @((Call $S['admin'] 'GET' "api/allotments/flats?floor=$($p0.floorId)").Json.flats | Where-Object { $_.id -eq $p0.flatId })[0]
Check 'Flat list shows the flat Vacant again' ($after.status -eq 'Vacant' -and $after.canAllot)

# =====================================================================================
S 'Manage User: email edit, role assign/revoke, roles reloaded per request'
$empUser = QInt "SELECT MAX(user_pk_id) FROM user WHERE emp_code='$EmployeeCode' AND is_deleted=0"
$origEmail = Q "SELECT COALESCE(email,'') FROM user WHERE user_pk_id=$empUser"
$r = Call $S['hod'] 'POST' 'api/users' @{ action = 'update-email'; id = $empUser; email = 'qa@example.com' }; Check 'HOD cannot edit email -> 403' ($r.Status -eq 403)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'update-email'; id = $empUser; email = 'not-an-email' }; Check 'Invalid email -> 400' ($r.Status -eq 400)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'update-email'; id = $empUser; email = 'qa.portal.test@example.com' }
Check 'Admin updates email' ($r.Status -eq 200 -and (Q "SELECT email FROM user WHERE user_pk_id=$empUser") -eq 'qa.portal.test@example.com') (Err $r)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'update-email'; id = $empUser; email = $origEmail }; Check 'Email restored' ($r.Status -eq 200 -and (Q "SELECT email FROM user WHERE user_pk_id=$empUser") -eq $origEmail)
$r = Call $S['emp'] 'GET' 'api/registers/flats'; Check 'Employee has no inventory access (403) before role change' ($r.Status -eq 403)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'assign-role'; id = $empUser; role = 'USER_ADMIN' }; Check 'Admin assigns Super Admin role' ($r.Status -eq 200) (Err $r)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'assign-role'; id = $empUser; role = 'USER_ADMIN' }; Check 'Assigning the same role again -> 409' ($r.Status -eq 409)
$r = Call $S['emp'] 'GET' 'api/registers/flats'; Check 'New role takes effect on the next request (same session)' ($r.Status -eq 200)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'revoke-role'; id = $empUser; role = 'USER_ADMIN' }; Check 'Admin revokes the role' ($r.Status -eq 200)
$r = Call $S['emp'] 'GET' 'api/registers/flats'; Check 'Revoked role is gone on the next request (403)' ($r.Status -eq 403)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'revoke-role'; id = $empUser; role = 'USER_ADMIN' }; Check 'Revoking a role not held -> 409' ($r.Status -eq 409)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'revoke-role'; id = $adminUser; role = 'USER_ADMIN' }; Check 'Admin cannot revoke own Super Admin role -> 409' ($r.Status -eq 409)
Check 'Employee roles back to original' ((Q "SELECT GROUP_CONCAT(r.role_name) FROM user_roles ur JOIN role r ON r.role_pk_id=ur.role_fk_id WHERE ur.user_fk_id=$empUser") -eq 'ROLE_USER')

# =====================================================================================
S 'News CRUD'
$r = Call $S['emp'] 'POST' 'api/news' @{ action = 'add'; title = 'x'; description = 'y' }; Check 'Employee cannot publish -> 403' ($r.Status -eq 403)
$r = Call $S['admin'] 'POST' 'api/news' @{ action = 'add'; title = "$tag Water supply notice"; description = "Line 1`nLine 2"; link = 'https://example.com/notice'; publishDate = (Get-Date -Format 'yyyy-MM-dd') }
Check 'Admin publishes notice' ($r.Status -eq 200 -and $r.Json.id -gt 0) (Err $r); $N = [int]$r.Json.id
$r = Call $S['admin'] 'POST' 'api/news' @{ action = 'add'; title = 'x'; description = 'y'; link = 'javascript:alert(1)' }; Check 'Non-http link rejected -> 400' ($r.Status -eq 400)
$r = Call $S['admin'] 'POST' 'api/news' @{ action = 'edit'; id = $N; title = "$tag Water supply notice (edited)"; description = 'Updated' }; Check 'Admin edits notice' ($r.Status -eq 200 -and (Q "SELECT news_title FROM news WHERE news_pk_id=$N") -like '*(edited)')
$r = (Call $S['emp'] 'GET' 'api/news?pageSize=5').Json; Check 'Employee sees the notice' (@($r.rows | Where-Object { $_.id -eq $N }).Count -eq 1)
$r = Call $S['admin'] 'POST' 'api/news' @{ action = 'archive'; id = $N }; Check 'Admin archives notice (is_deleted = 1)' ($r.Status -eq 200 -and (QInt "SELECT is_deleted FROM news WHERE news_pk_id=$N") -eq 1)
$r = Call $S['admin'] 'POST' 'api/news' @{ action = 'archive'; id = $N }; Check 'Archiving twice -> 404' ($r.Status -eq 404)
$plainCheck = (Call $S['admin'] 'GET' 'api/news?pageSize=50').Json
Check 'Legacy news HTML is stripped server-side' (@($plainCheck.rows | Where-Object { $_.description -match '<[a-zA-Z/][^>]*>' }).Count -eq 0)

# =====================================================================================
S 'Engineer CRUD'
$r = Call $S['emp'] 'POST' 'api/engineers' @{ action = 'add'; name = 'x' }; Check 'Employee cannot add engineer -> 403' ($r.Status -eq 403)
$r = Call $S['admin'] 'POST' 'api/engineers' @{ action = 'add'; name = "$tag Engineer"; contact = ('9' * 46) }; Check 'Contact longer than 45 -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['admin'] 'POST' 'api/engineers' @{ action = 'add'; name = "$tag Engineer"; department = 'Civil'; designation = 'JE'; location = 'Angul'; email = 'qa.engineer@example.com'; contact = '9876543210'; company = 'JSPL' }
$E = QInt "SELECT MAX(engineer_pk_id) FROM engineer WHERE engineer_name='$tag Engineer'"
Check 'Admin adds engineer' ($r.Status -eq 200 -and $E -gt 0) (Err $r)
$r = Call $S['admin'] 'POST' 'api/engineers' @{ action = 'edit'; id = $E; name = "$tag Engineer"; contact = '9876500000'; designation = 'AE' }; Check 'Admin edits engineer' ($r.Status -eq 200 -and (Q "SELECT engineer_desg FROM engineer WHERE engineer_pk_id=$E") -eq 'AE')
$r = Call $S['admin'] 'POST' 'api/engineers' @{ action = 'deactivate'; id = $E }; Check 'Admin deactivates (soft delete)' ($r.Status -eq 200 -and (QInt "SELECT is_Deleted FROM engineer WHERE engineer_pk_id=$E") -eq 1)
$r = Call $S['admin'] 'POST' 'api/engineers' @{ action = 'deactivate'; id = $E }; Check 'Deactivating twice -> 404' ($r.Status -eq 404)

# =====================================================================================
S 'Reports and CSV export'
$r = (Call $S['admin'] 'GET' 'api/reports/summary?from=2026-01-01&to=2026-12-31').Json
$sqlCat = QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND STR_TO_DATE(complaint_date,'%d/%m/%Y') BETWEEN '2026-01-01' AND '2026-12-31'"
Check 'Complaints-by-category total = SQL for the date range' ((@($r.complaintsByCategory | ForEach-Object { [int]$_.total }) | Measure-Object -Sum).Sum -eq $sqlCat)
Check 'Summary includes accommodation/shift by status and occupancy' ($r.accommodationByStatus -or $r.shiftByStatus)
$occ = (@($r.occupancy | ForEach-Object { [int]$_.flats }) | Measure-Object -Sum).Sum
Check 'Occupancy covers every live flat' ($occ -eq (QInt "SELECT COUNT(*) FROM flat WHERE isDeleted=0"))
$r = Call $S['admin'] 'GET' 'api/reports/export?type=complaints&from=2026-10-01&to=2026-10-31'
$lines = @($r.Body -split "`r?`n" | Where-Object { $_ -ne '' })
$sqlOct = QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND STR_TO_DATE(complaint_date,'%d/%m/%Y') BETWEEN '2026-10-01' AND '2026-10-31'"
Check 'CSV export (complaints, October 2026) row count = SQL' ($r.Status -eq 200 -and $r.Type -match 'csv' -and ($lines.Count - 1) -eq $sqlOct) "rows $($lines.Count - 1) vs $sqlOct"
foreach ($t in 'accommodation','shift','allotments') { $r = Call $S['admin'] 'GET' "api/reports/export?type=$t"; Check "CSV export $t -> 200 text/csv" ($r.Status -eq 200 -and $r.Type -match 'csv') }
$r = Call $S['hd'] 'GET' 'api/reports/export?type=accommodation'; Check 'Helpdesk cannot export accommodation -> 403' ($r.Status -eq 403)
$r = Call $S['hd'] 'GET' 'api/reports/export?type=complaints&from=2026-10-01&to=2026-10-31'
$hdLines = @($r.Body -split "`r?`n" | Where-Object { $_ -ne '' })
Check 'Helpdesk complaint export limited to mapped categories' (($hdLines.Count - 1) -eq (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND asset_category_fk_id IN ($cats) AND STR_TO_DATE(complaint_date,'%d/%m/%Y') BETWEEN '2026-10-01' AND '2026-10-31'"))

# =====================================================================================
S 'Documents: secure download, scope, traversal'
if ($DocsRoot) {
    $doc = @(Sql "SELECT d.req_doc_pk_id, d.request_fk_id, d.doc_path FROM request_documents d JOIN accom_request a ON a.accom_req_pk_id=d.request_fk_id AND a.isDeleted=0 WHERE d.doc_path LIKE '20%' AND d.doc_path NOT LIKE '%..%' ORDER BY d.req_doc_pk_id DESC LIMIT 1" $Database -Raw)[0] -split "`t"
    $docId = [int]$doc[0]; $docPath = $doc[2]
    $target = Join-Path $DocsRoot ($docPath -replace '/', '\')
    New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
    $bytes = [Text.Encoding]::ASCII.GetBytes("QA placeholder for request_documents $docId")
    [IO.File]::WriteAllBytes($target, $bytes)
    $r = Call $S['admin'] 'GET' "api/documents/accommodation/$docId"
    Check 'Admin downloads a request document (bytes match)' ($r.Status -eq 200 -and $r.Body -eq [Text.Encoding]::ASCII.GetString($bytes)) "HTTP $($r.Status) $($r.Type)"
    $owner = Q "SELECT a.emp_code FROM request_documents d JOIN accom_request a ON a.accom_req_pk_id=d.request_fk_id WHERE d.req_doc_pk_id=$docId"
    if ($owner -ne $EmployeeCode) { $r = Call $S['emp'] 'GET' "api/documents/accommodation/$docId"; Check "Other employee's document -> 404" ($r.Status -eq 404) }
    $missing = QInt "SELECT MIN(req_doc_pk_id) FROM request_documents WHERE doc_path LIKE '20%' AND req_doc_pk_id<>$docId"
    $r = Call $S['admin'] 'GET' "api/documents/accommodation/$missing"; Check 'Document whose file is absent -> 404' ($r.Status -eq 404)
    foreach ($evil in 'api/documents/accommodation/..%2F..%2F..%2Fwindows%2Fwin.ini', 'api/documents/accommodation/1%00', 'api/documents/..%5C..%5Cdb.properties', 'api/documents/unknown/1') {
        $r = Call $S['admin'] 'GET' $evil; Check "Traversal / bad path rejected: $evil" ($r.Status -in 400, 404) "HTTP $($r.Status)"
    }
    Remove-Item -LiteralPath $target -Force
} else { Check 'Documents (skipped: no -DocsRoot)' $true 'skipped' }

# =====================================================================================
S 'UI fixes round 4: allotment visibility'
$hodLogin = Q "SELECT user_id FROM user WHERE emp_code='$HodCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$flatRow = Q "SELECT CONCAT(f.flat_name,'|',COALESCE(t.tower_name,''),'|',COALESCE(fl.floor_name,''),'|',COALESCE(sa.sub_accommodation_name,'')) FROM accommodation_allotment al JOIN flat f ON f.flat_pk_id=al.flat_fk_id LEFT JOIN tower t ON t.tower_pk_id=al.tower_fk_id LEFT JOIN floor fl ON fl.floor_pk_id=al.floo_fk_id LEFT JOIN sub_accommodation sa ON sa.sub_accommodation_pk_id=al.sub_accommodation_fk_id WHERE al.emp_code='$EmployeeCode' AND al.flat_fk_id=$($flatA.flatId) ORDER BY al.allotment_pk_id DESC LIMIT 1"
Check "SQL: REQ$A (raised by the Super Admin, booked) has an allotment row" ($flatRow -and $flatRow.Length -gt 3) $flatRow
$expReq = Q "SELECT cc.common_constant_name FROM accom_request a JOIN common_constant cc ON cc.common_constant_id=a.status WHERE a.accom_req_pk_id=$A"
$expAllot = if ((QInt "SELECT COALESCE(is_allocated,0) FROM accommodation_allotment WHERE emp_code='$EmployeeCode' AND flat_fk_id=$($flatA.flatId) ORDER BY allotment_pk_id DESC LIMIT 1") -eq 0) { 'Current allotment' } else { 'Vacated' }
$aStatus = QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$A"
foreach ($role in 'emp', 'hod', 'admin') {
    $d = (Call $S[$role] 'GET' "api/accommodation-requests/$A").Json
    $got = "$($d.allotment.flat)|$($d.allotment.tower)|$($d.allotment.floor)|$($d.allotment.subAccommodation)"
    Check "$role sees flat, tower, floor, sub accommodation and status of REQ$A" ($got -eq $flatRow -and $d.allotment.allotmentStatus -eq $expAllot -and $d.allotment.requestStatus -eq $expReq) "$got / $flatRow / $($d.allotment.allotmentStatus) / $($d.allotment.requestStatus)"
}
$r = Call $S['hod2'] 'GET' "api/accommodation-requests/$A"; Check 'HOD outside the team gets no allotment (404)' ($r.Status -in 403, 404 -and $r.Status -eq 404) (Err $r)
$r = Call $S['hod'] 'GET' "api/accommodation-requests?status=$aStatus&pageSize=100"
Check "Admin-raised request appears in the HOD tab for its status ($aStatus, team scope)" (@($r.Json.rows | Where-Object { $_.id -eq $A }).Count -eq 1) (Err $r)
foreach ($tab in @(@('Pending By HOD', '1'), @('Approved By HOD', '2'), @('Rejected By HOD', '4'), @('Approved By HAC (Final Approved)', '5'), @('Rejected By HAC', '6'), @('Alloted', '8'), @('Vacated', '10,11'))) {
    $r = Call $S['hod'] 'GET' "api/accommodation-requests?status=$($tab[1])&pageSize=100"
    $codes = @($tab[1].Split(',') | ForEach-Object { [int]$_ })
    $teamSql = QInt "SELECT COUNT(*) FROM accom_request a WHERE a.isDeleted=0 AND a.status IN ($($tab[1])) AND (a.hod_name='$hodLogin' OR EXISTS (SELECT 1 FROM user hu WHERE hu.emp_code=CONVERT(a.emp_code USING latin1) AND hu.is_deleted=0 AND hu.hod_emailId='$hodLogin'))"
    Check "HOD tab '$($tab[0])': 200, team only, total = SQL ($teamSql)" ($r.Status -eq 200 -and $r.Json.total -eq $teamSql -and @($r.Json.rows | Where-Object { $codes -notcontains $_.statusCode }).Count -eq 0) "$($r.Json.total) vs $teamSql"
}

# =====================================================================================
S 'UI fixes round 4: Accommodation request Edit + review rules'
$tEmp = Q "SELECT u.emp_code FROM user u WHERE u.is_deleted=0 AND u.hod_emailId='$hodLogin' AND u.emp_code NOT IN ('$HodCode','$EmployeeCode','$AdminCode') AND NOT EXISTS (SELECT 1 FROM accom_request a WHERE a.isDeleted=0 AND a.emp_code=u.emp_code AND a.status IN (1,2,5,8,10)) ORDER BY u.user_pk_id LIMIT 1"
Check 'A team employee without an open request exists (setup)' ([bool]$tEmp) $tEmp
$mk = $raise.Clone(); $mk.employeeCode = $tEmp; $mk.reason = "$tag edit me"
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $mk; Check 'Super Admin raises a Pending By HOD request for that team employee' ($r.Status -eq 200) (Err $r)
$EQ = [int]$r.Json.id
$editData = @{ action = 'edit'; id = $EQ; reason = "$tag edited reason"; currentAddress = "$tag cur2"; permanentAddress = "$tag perm2"; maritalStatus = 'Single'; children = '0'; mobile = '9876501234'; employeeJoin = 'New Joining'; requestedType = 'Double'; nearbyAddress = 'Near market' }
$q = (Call $S['hod'] 'GET' 'api/accommodation-requests?status=1&pageSize=100').Json; $row = @($q.rows | Where-Object { $_.id -eq $EQ })[0]
Check 'HOD list row: canEdit = true and review actions 2,4' ($row.canEdit -eq $true -and (@($row.actions.status) -join ',') -eq '2,4')
$q = (Call $S['admin'] 'GET' 'api/accommodation-requests?status=1&pageSize=100').Json; $row = @($q.rows | Where-Object { $_.id -eq $EQ })[0]
Check 'Admin list row: canEdit = true and exactly the 4 actions 2,4,5,6' ($row.canEdit -eq $true -and (@($row.actions.status) -join ',') -eq '2,4,5,6')
$d = (Call $S['hod'] 'GET' "api/accommodation-requests/$EQ").Json
Check 'HOD detail: canEdit and the same 2 review actions' ($d.canEdit -eq $true -and (@($d.reviewActions.status) -join ',') -eq '2,4')
$d = (Call $S['emp'] 'GET' "api/accommodation-requests/$A").Json; Check 'Employee never gets canEdit' ($d.canEdit -eq $false)
foreach ($role in 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/accommodation-requests' $editData; Check "$role edit -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['hod2'] 'POST' 'api/accommodation-requests' $editData; Check 'HOD outside the team edit -> 403 (scope)' ($r.Status -eq 403) (Err $r)
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $editData -NoCsrf; Check 'Edit without the CSRF header -> 403' ($r.Status -eq 403)
$bad = $editData.Clone(); $bad.reason = ''; $r = Call $S['hod'] 'POST' 'api/accommodation-requests' $bad; Check 'Edit with empty reason -> 400' ($r.Status -eq 400) (Err $r)
$bad = $editData.Clone(); $bad.reason = 'x' * 300; $r = Call $S['hod'] 'POST' 'api/accommodation-requests' $bad; Check 'Edit with over-length reason -> 400' ($r.Status -eq 400) (Err $r)
$bad = $editData.Clone(); $bad.mobile = 'abc'; $r = Call $S['hod'] 'POST' 'api/accommodation-requests' $bad; Check 'Edit with invalid contact number -> 400' ($r.Status -eq 400) (Err $r)
$bad = $editData.Clone(); $bad.children = '123'; $r = Call $S['hod'] 'POST' 'api/accommodation-requests' $bad; Check 'Edit with invalid children -> 400' ($r.Status -eq 400) (Err $r)
$bad = $editData.Clone(); $bad.id = 999999999; $r = Call $S['admin'] 'POST' 'api/accommodation-requests' $bad; Check 'Edit of an unknown request -> 404' ($r.Status -eq 404) (Err $r)
$r = Call $S['hod'] 'POST' 'api/accommodation-requests' $editData; Check 'HOD of the team edits the Pending By HOD request' ($r.Status -eq 200) (Err $r)
$st = Q "SELECT CONCAT(status,'|',reason,'|',current_addr,'|',permanent_addr,'|',marital_status,'|',COALESCE(no_of_children,''),'|',mobile,'|',employee_join,'|',types_of_quater,'|',nearBy_addr,'|',emp_code,'|',hod_name) FROM accom_request WHERE accom_req_pk_id=$EQ"
Check 'Stored values updated; status, employee and HOD untouched' ($st -eq "1|$tag edited reason|$tag cur2|$tag perm2|Single|0|9876501234|New Joining|Double|Near market|$tEmp|$hodLogin") $st
$editData.reason = "$tag edited by admin"; $r = Call $S['admin'] 'POST' 'api/accommodation-requests' $editData; Check 'Super Admin edits the same request' ($r.Status -eq 200 -and (Q "SELECT reason FROM accom_request WHERE accom_req_pk_id=$EQ") -eq "$tag edited by admin") (Err $r)
# Duplicate-open-request rule: another open request for the same employee blocks the edit (same rule as submit).
$null = Sql "INSERT INTO accom_request (req_date,status,req_by,isDeleted,reason,emp_code,hod_name) SELECT req_date,2,req_by,0,'$tag duplicate',emp_code,hod_name FROM accom_request WHERE accom_req_pk_id=$EQ" $Database
$dupId = QInt "SELECT MAX(accom_req_pk_id) FROM accom_request WHERE reason='$tag duplicate'"
$r = Call $S['hod'] 'POST' 'api/accommodation-requests' $editData; Check 'Edit while the employee has another open request -> 409' ($r.Status -eq 409) (Err $r)
$null = Sql "UPDATE accom_request SET isDeleted=1 WHERE accom_req_pk_id=$dupId" $Database
$r = & $rev 'hod2' $EQ 2; Check 'Review action by HOD outside the team -> 403' ($r.Status -eq 403) (Err $r)
$r = & $rev 'hod' $EQ 5; Check 'HOD cannot take the HAC action Approved By HAC -> 403' ($r.Status -eq 403) (Err $r)
$r = & $rev 'hod' $EQ 2; Check 'HOD: Revised Approval By HOD -> 200' ($r.Status -eq 200) (Err $r)
$r = Call $S['hod'] 'POST' 'api/accommodation-requests' $editData; Check 'Edit after approval (no longer Pending By HOD) -> 409' ($r.Status -eq 409) (Err $r)
$r = & $rev 'hod' $EQ 2; Check 'Same action again (status changed) -> 409' ($r.Status -eq 409) (Err $r)
$d = (Call $S['hod'] 'GET' "api/accommodation-requests/$EQ").Json; Check 'canEdit is false once approved' ($d.canEdit -eq $false)
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' @{ action = 'edit'; id = $ownId; reason = 'x'; currentAddress = 'x'; permanentAddress = 'y'; maritalStatus = 'Single' }; Check 'Admin cannot edit own request -> 403' ($r.Status -eq 403) (Err $r)
$ps = QInt "SELECT COALESCE(MIN(shift_req_pk_id),0) FROM shift_request WHERE isDeleted=0 AND status=1 AND emp_code NOT IN ('$AdminCode')"
if ($ps -gt 0) {
    $sd = @{ action = 'edit'; id = $ps; requestedQuarterType = "$tag type"; reason = "$tag shift reason"; nearbyAddress = 'Gate 2' }
    $r = Call $S['emp'] 'POST' 'api/shifting-requests' $sd; Check 'Shifting: employee edit -> 403' ($r.Status -eq 403) (Err $r)
    $bad = $sd.Clone(); $bad.reason = ''; $r = Call $S['admin'] 'POST' 'api/shifting-requests' $bad; Check 'Shifting: empty reason -> 400' ($r.Status -eq 400) (Err $r)
    $r = Call $S['admin'] 'POST' 'api/shifting-requests' $sd; Check "Shifting: Super Admin edits SFTREQ$ps (Pending By HOD)" ($r.Status -eq 200 -and (Q "SELECT reason_for_change FROM shift_request WHERE shift_req_pk_id=$ps") -eq "$tag shift reason") (Err $r)
} else { Check 'Shifting edit (skipped: no pending shifting request)' $true 'skipped' }

# =====================================================================================
S 'UI fixes round 4: Manage User / Manage Accommodation / Asset Details edit'
$orig = Q "SELECT CONCAT_WS('|',COALESCE(name,''),COALESCE(first_name,''),COALESCE(last_name,''),COALESCE(designation,''),COALESCE(designation_fk_id,''),COALESCE(department,''),COALESCE(department_fk_id,''),COALESCE(mobile,''),COALESCE(hod_emailId,''),COALESCE(hod_name,''),user_status,emp_code,user_id) FROM user WHERE user_pk_id=$empUser"
$ids = Q "SELECT CONCAT(emp_code,'|',user_id) FROM user WHERE user_pk_id=$empUser"
$otherHodLogin = Q "SELECT user_id FROM user WHERE emp_code='$OtherHodCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$dgA = Q "SELECT MIN(desg_name) FROM designation WHERE COALESCE(is_deleted,0)=0 AND TRIM(desg_name)<>''"; $dpA = Q "SELECT MIN(dept_name) FROM department WHERE COALESCE(is_deleted,0)=0 AND TRIM(dept_name)<>''"
$ue = @{ action = 'edit'; id = $empUser; name = 'QA Edited Person'; designation = $dgA; department = $dpA; mobile = '9876543210'; hodLoginId = $otherHodLogin; userStatus = '0' }
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/users' $ue; Check "Manage User edit by $role -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'POST' 'api/users' $ue -NoCsrf; Check 'Manage User edit without CSRF header -> 403' ($r.Status -eq 403)
foreach ($case in @(@('empty name', 'name', ''), @('name with markup', 'name', '<b>x</b>'), @('name too long', 'name', ('A' * 101)), @('empty designation', 'designation', ''), @('designation too long', 'designation', ('D' * 101)),
        @('empty department', 'department', ''), @('invalid mobile', 'mobile', 'abc'), @('unknown HOD login id', 'hodLoginId', 'no.such.login@example.com'), @('invalid status', 'userStatus', '5'))) {
    $bad = $ue.Clone(); $bad[$case[1]] = $case[2]; $r = Call $S['admin'] 'POST' 'api/users' $bad; Check "Manage User edit: $($case[0]) -> 400" ($r.Status -eq 400) (Err $r)
}
$bad = $ue.Clone(); $bad.hodLoginId = $empLogin; $r = Call $S['admin'] 'POST' 'api/users' $bad; Check 'Employee as their own HOD -> 400' ($r.Status -eq 400) (Err $r)
$bad = $ue.Clone(); $bad.id = 999999999; $r = Call $S['admin'] 'POST' 'api/users' $bad; Check 'Unknown employee -> 404' ($r.Status -eq 404) (Err $r)
$self = $ue.Clone(); $self.id = $adminUser; $self.userStatus = '1'; $r = Call $S['admin'] 'POST' 'api/users' $self; Check 'Admin cannot deactivate own account -> 409' ($r.Status -eq 409) (Err $r)
Check 'Rejected edits changed nothing' ((Q "SELECT CONCAT_WS('|',COALESCE(name,''),COALESCE(first_name,''),COALESCE(last_name,''),COALESCE(designation,''),COALESCE(designation_fk_id,''),COALESCE(department,''),COALESCE(department_fk_id,''),COALESCE(mobile,''),COALESCE(hod_emailId,''),COALESCE(hod_name,''),user_status,emp_code,user_id) FROM user WHERE user_pk_id=$empUser") -eq $orig)
$r = Call $S['admin'] 'POST' 'api/users' $ue; Check 'Super Admin edits name, designation, department, mobile, HOD login id, status' ($r.Status -eq 200) (Err $r)
$now = Q "SELECT CONCAT_WS('|',name,first_name,last_name,designation,department,mobile,hod_emailId,user_status) FROM user WHERE user_pk_id=$empUser"
Check 'Stored values updated (name split into first / last)' ($now -eq "QA Edited Person|QA|Edited Person|$dgA|$dpA|9876543210|$otherHodLogin|0") $now
Check 'emp_code and login id (user_id) unchanged' ((Q "SELECT CONCAT(emp_code,'|',user_id) FROM user WHERE user_pk_id=$empUser") -eq $ids)
Check 'HOD name follows the HOD login id' ((Q "SELECT hod_name FROM user WHERE user_pk_id=$empUser") -eq (Q "SELECT COALESCE(NULLIF(TRIM(CONCAT_WS(' ',first_name,last_name)),''),name) FROM user WHERE user_id='$otherHodLogin' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"))
$u2 = (Call $S['hod2'] 'GET' 'api/users?pageSize=100').Json; Check 'Employee now appears in the new HOD team list' (@($u2.rows | Where-Object { $_.id -eq $empUser }).Count -eq 1)
$ue.userStatus = '1'; $r = Call $S['admin'] 'POST' 'api/users' $ue; Check 'Status set to Deactivated' ($r.Status -eq 200 -and (QInt "SELECT user_status FROM user WHERE user_pk_id=$empUser") -eq 1) (Err $r)
$p0 = $orig -split '\|'
$null = Sql "UPDATE user SET name='$(Esc $p0[0])', first_name='$(Esc $p0[1])', last_name='$(Esc $p0[2])', designation='$(Esc $p0[3])', designation_fk_id=NULLIF('$($p0[4])',''), department='$(Esc $p0[5])', department_fk_id=NULLIF('$($p0[6])',''), mobile='$(Esc $p0[7])', hod_emailId='$(Esc $p0[8])', hod_name='$(Esc $p0[9])', user_status=$($p0[10]) WHERE user_pk_id=$empUser" $Database
Check 'Test employee restored (test copy)' ((Q "SELECT CONCAT_WS('|',COALESCE(name,''),COALESCE(first_name,''),COALESCE(last_name,''),COALESCE(designation,''),COALESCE(designation_fk_id,''),COALESCE(department,''),COALESCE(department_fk_id,''),COALESCE(mobile,''),COALESCE(hod_emailId,''),COALESCE(hod_name,''),user_status,emp_code,user_id) FROM user WHERE user_pk_id=$empUser") -eq $orig)
$flatId = QInt "SELECT MIN(flat_pk_id) FROM flat WHERE isDeleted=0"
$flatOrig = Q "SELECT CONCAT_WS('|',COALESCE(description,''),COALESCE(rent,''),COALESCE(buildup_area,''),COALESCE(year_costruction,''),COALESCE(incharge_civil,'')) FROM flat WHERE flat_pk_id=$flatId"
$fe = @{ id = $flatId; description = "$tag flat"; rent = '1500.50'; builtUpArea = '850'; yearOfConstruction = '2004'; civilIncharge = 'QA Civil' }
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/registers/flat' $fe; Check "Manage Accommodation edit by $role -> 403" ($r.Status -eq 403) (Err $r) }
foreach ($case in @(@('rent', 'abc'), @('builtUpArea', '-5'), @('yearOfConstruction', '20x4'))) { $bad = $fe.Clone(); $bad[$case[0]] = $case[1]; $r = Call $S['admin'] 'POST' 'api/registers/flat' $bad; Check "Manage Accommodation: invalid $($case[0]) -> 400" ($r.Status -eq 400) (Err $r) }
$r = Call $S['admin'] 'POST' 'api/registers/flat' $fe; Check 'Super Admin edits a quarter' ($r.Status -eq 200 -and (Q "SELECT CONCAT_WS('|',description,rent,buildup_area,year_costruction,incharge_civil) FROM flat WHERE flat_pk_id=$flatId") -eq "$tag flat|1500.50|850|2004|QA Civil") (Err $r)
$null = Sql "UPDATE flat SET description=NULLIF('$(Esc ($flatOrig -split '\|')[0])',''), rent=NULLIF('$(($flatOrig -split '\|')[1])',''), buildup_area=NULLIF('$(($flatOrig -split '\|')[2])',''), year_costruction=NULLIF('$(($flatOrig -split '\|')[3])',''), incharge_civil=NULLIF('$(Esc ($flatOrig -split '\|')[4])','') WHERE flat_pk_id=$flatId" $Database
$assetId = QInt "SELECT MIN(asset_Pk_Id) FROM asset WHERE COALESCE(is_deleted,0)=0"
$assetOrig = Q "SELECT CONCAT_WS('|',asset_name,COALESCE(description,''),COALESCE(asset_UnitType,''),COALESCE(asset_code,'')) FROM asset WHERE asset_Pk_Id=$assetId"
$ae = @{ id = $assetId; name = "$tag asset"; description = 'QA description'; unitType = 'Nos' }
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/registers/asset' $ae; Check "Asset edit by $role -> 403" ($r.Status -eq 403) (Err $r) }
$bad = $ae.Clone(); $bad.name = ''; $r = Call $S['admin'] 'POST' 'api/registers/asset' $bad; Check 'Asset edit: empty name -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['admin'] 'POST' 'api/registers/asset' $ae; Check 'Super Admin edits an asset (code unchanged)' ($r.Status -eq 200 -and (Q "SELECT CONCAT_WS('|',asset_name,description,asset_UnitType,COALESCE(asset_code,'')) FROM asset WHERE asset_Pk_Id=$assetId") -eq "$tag asset|QA description|Nos|$(($assetOrig -split '\|')[3])") (Err $r)
$ao = $assetOrig -split '\|'; $null = Sql "UPDATE asset SET asset_name='$(Esc $ao[0])', description=NULLIF('$(Esc $ao[1])',''), asset_UnitType=NULLIF('$(Esc $ao[2])','') WHERE asset_Pk_Id=$assetId" $Database

# =====================================================================================
S 'Dashboards v4: role rules (new employee / employee with quarter / HOD)'
$known = "'$AdminCode','$HodCode','$EmployeeCode','$HelpdeskCode','$OtherHodCode'"
$onlyUser = "NOT EXISTS (SELECT 1 FROM user_roles ur2 JOIN role r2 ON r2.role_pk_id=CAST(ur2.role_fk_id AS UNSIGNED) WHERE ur2.user_fk_id=CAST(u.user_pk_id AS CHAR) AND r2.role_name<>'ROLE_USER')"
$isUser = "EXISTS (SELECT 1 FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id=CAST(u.user_pk_id AS CHAR) AND r.role_name='ROLE_USER')"
$inForce = "EXISTS (SELECT 1 FROM accommodation_allotment a WHERE a.emp_code=u.emp_code AND COALESCE(a.is_deleted,0)=0 AND COALESCE(a.is_allocated,0)=0)"
function PickUser([bool]$withQuarter) {
    $q = if ($withQuarter) { $inForce } else { "NOT $inForce" }
    $base = "u.is_deleted=0 AND u.emp_code NOT IN ($known) AND $isUser AND $onlyUser AND $q"
    $r = Q "SELECT u.emp_code FROM user u JOIN (SELECT DISTINCT CONVERT(emp_code USING latin1) ec FROM complaint WHERE isDeleted=0) cc ON cc.ec=u.emp_code WHERE $base LIMIT 1"
    if (-not $r) { $r = Q "SELECT u.emp_code FROM user u WHERE $base LIMIT 1" }
    return $r
}
$newCode = PickUser $false
$qCode = PickUser $true
Check "Test accounts found: new employee '$newCode', employee with a quarter '$qCode'" ([bool]$newCode -and [bool]$qCode)
Set-TestPassword "u.emp_code IN ('$newCode','$qCode')"
$S['new'] = (Login $newCode $Password).Client; $S['qemp'] = (Login $qCode $Password).Client
$nh = (Call $S['new'] 'GET' 'api/home').Json
Check 'New employee: hasQuarter = false, canRequestQuarter = true' ($nh.hasQuarter -eq $false -and $nh.canRequestQuarter -eq $true)
Check 'New employee: menu = home, news, profile (no My requests)' ((@($nh.menu) -join ',') -eq 'home,news,profile') (@($nh.menu) -join ',')
Check 'New employee: items = at most the latest accommodation request; no complaint or shifting items' (@($nh.items).Count -le 1 -and @($nh.items | Where-Object { $_.kind -ne 'accommodation' }).Count -eq 0) ("kinds: " + ((@($nh.items) | ForEach-Object { $_.kind }) -join ','))
$latest = Q "SELECT COALESCE(MAX(accom_req_pk_id),0) FROM accom_request WHERE isDeleted=0 AND emp_code='$newCode'"
if ([int]$latest -gt 0) { Check 'New employee: the item is their LATEST accommodation request' (@($nh.items)[0].id -eq [int]$latest) "$(@($nh.items)[0].id) vs $latest" }
$cm = QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND CONVERT(emp_code USING latin1)='$newCode'"
Check "New employee has $cm complaint(s) in the database, none are returned by /api/home" (@($nh.items | Where-Object { $_.kind -eq 'complaint' }).Count -eq 0)
$r = Call $S['new'] 'GET' 'portal.jsp?page=home'; Check 'New employee home page renders in the band layout' ($r.Status -eq 200 -and $r.Body -match 'cp-band')

$qh = (Call $S['qemp'] 'GET' 'api/home').Json
Check 'Employee with a quarter: hasQuarter = true, canRequestQuarter = false' ($qh.hasQuarter -eq $true -and $qh.canRequestQuarter -eq $false)
Check 'Employee with a quarter: menu = home, requests, news, profile' ((@($qh.menu) -join ',') -eq 'home,requests,news,profile') (@($qh.menu) -join ',')
Check 'Employee with a quarter: quarter name returned (booking date is shown when the legacy row has one)' ([bool]$qh.quarter.flat) "$($qh.quarter.flat) / $($qh.quarter.bookingDate)"
$cq = [Math]::Min(20, (QInt "SELECT COUNT(*) FROM complaint WHERE isDeleted=0 AND CONVERT(emp_code USING latin1)='$qCode'"))
Check "Employee with a quarter: complaints returned = SQL ($cq)" (@($qh.items | Where-Object { $_.kind -eq 'complaint' }).Count -eq $cq)
$req = @{ action = 'submit'; reason = 'x'; currentAddress = 'x'; permanentAddress = 'y'; maritalStatus = 'Single' }
$aq0 = QInt "SELECT COUNT(*) FROM accom_request WHERE emp_code='$qCode'"
$r = Call $S['qemp'] 'POST' 'api/accommodation-requests' $req; Check 'Employee with a quarter: POST a new accommodation request -> 403' ($r.Status -eq 403) (Err $r)
$r = Call $S['qemp'] 'GET' 'api/accommodation-requests/form'; Check 'Employee with a quarter: new-request form -> 403' ($r.Status -eq 403) (Err $r)
Check 'Employee with a quarter: no new accommodation request was stored' ((QInt "SELECT COUNT(*) FROM accom_request WHERE emp_code='$qCode'") -eq $aq0) "before $aq0"
$r = Call $S['new'] 'GET' 'api/accommodation-requests/form'; Check 'New employee: the request form still loads (200)' ($r.Status -eq 200) (Err $r)

# ---- HOD: queue, decision once, second decision 409, outside the team 403 ----
$logReady = (QInt "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='accom_request' AND COLUMN_NAME IN ('hod_decision_reason','hod_decided_by','hod_decided_date')") -eq 3
Check "Decision-log columns present on the test copy: $logReady (the code must work either way)" $true
$hh = (Call $S['hod'] 'GET' 'api/home').Json
Check 'HOD: home returns the HOD block and the two extra menu entries' ($hh.isHod -eq $true -and (@($hh.menu) -contains 'queue') -and (@($hh.menu) -contains 'decided') -and $hh.hod.waiting -ge 0)
$hodTeamSql = "SELECT COUNT(*) FROM accom_request a WHERE a.isDeleted=0 AND a.status=1 AND (a.hod_name='$hodLogin' OR EXISTS (SELECT 1 FROM user hu WHERE hu.emp_code=CONVERT(a.emp_code USING latin1) AND hu.is_deleted=0 AND hu.hod_emailId='$hodLogin'))"
Check 'HOD: waiting count = SQL (team scope via the HOD login id)' ($hh.hod.waiting -eq (QInt $hodTeamSql)) "$($hh.hod.waiting) vs $(QInt $hodTeamSql)"
$tEmp2 = Q "SELECT u.emp_code FROM user u WHERE u.is_deleted=0 AND u.hod_emailId='$hodLogin' AND u.emp_code NOT IN ($known) AND NOT EXISTS (SELECT 1 FROM accom_request a WHERE a.isDeleted=0 AND a.emp_code=u.emp_code AND a.status IN (1,2,5,8,10)) ORDER BY u.user_pk_id DESC LIMIT 1"
$mk1 = $raise.Clone(); $mk1.employeeCode = $tEmp2; $mk1.reason = "$tag v4 approve"
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $mk1; Check 'Setup: request raised for a team employee' ($r.Status -eq 200) (Err $r); $D1 = [int]$r.Json.id
$q = (Call $S['hod'] 'GET' 'api/accommodation-requests?view=team&status=1&sort=date&dir=asc&pageSize=100').Json
$dates = @($q.rows | ForEach-Object { $dt = [datetime]::MinValue; if ([datetime]::TryParseExact($_.requestDate, 'dd/MM/yyyy', [Globalization.CultureInfo]::InvariantCulture, 'None', [ref]$dt)) { $dt } else { [datetime]::MaxValue } })
$sqlTeam = QInt $hodTeamSql
Check 'HOD queue: every row is Pending By HOD (status 1)' (@($q.rows | Where-Object { $_.statusCode -ne 1 }).Count -eq 0) "statuses: $((@($q.rows) | ForEach-Object { $_.statusCode }) -join ',')"
Check 'HOD queue: total = SQL count for the team' ($q.total -eq $sqlTeam) "$($q.total) vs $sqlTeam"
$ticks = @($dates | ForEach-Object { [long]$_.Ticks }); $sortedTicks = @($ticks | Sort-Object)
Check 'HOD queue: oldest first' (($ticks -join ',') -eq ($sortedTicks -join ',')) (($q.rows | ForEach-Object { $_.requestDate }) -join ',')
Check 'HOD queue: contains the request just raised' (@($q.rows | Where-Object { $_.id -eq $D1 }).Count -eq 1) "ids: $((@($q.rows) | ForEach-Object { $_.id }) -join ',') vs $D1"
$dec = { param($role, $id, $d, $why) Call $S[$role] 'POST' 'api/accommodation-requests' @{ action = 'decide'; id = $id; decision = $d; reason = $why } }
foreach ($role in 'emp', 'qemp', 'hd') { $r = & $dec $role $D1 'approve' ''; Check "$role cannot decide -> 403" ($r.Status -eq 403) (Err $r) }
$r = & $dec 'hod2' $D1 'approve' ''; Check 'HOD outside the team decides -> 403' ($r.Status -eq 403) (Err $r)
$r = & $dec 'hod' 999999999 'approve' ''; Check 'Decision on an unknown request -> 404' ($r.Status -eq 404) (Err $r)
$r = & $dec 'hod' $D1 'maybe' ''; Check 'Unknown decision -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['hod'] 'POST' 'api/accommodation-requests' @{ action = 'decide'; id = $D1; decision = 'approve' } -NoCsrf; Check 'Decision without the CSRF header -> 403' ($r.Status -eq 403)
$r = & $dec 'hod' $D1 'approve' ''; Check 'HOD approves once -> 200, status 2 (Approved By HOD)' ($r.Status -eq 200 -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$D1") -eq 2) (Err $r)
$r = & $dec 'hod' $D1 'approve' ''; Check 'Second decision on the same request -> 409' ($r.Status -eq 409) (Err $r)
$r = & $dec 'hod' $D1 'reject' 'late'; Check 'Reject after approval (no longer Pending By HOD) -> 409' ($r.Status -eq 409) (Err $r)
Check 'Approved request left the queue' (@((Call $S['hod'] 'GET' 'api/accommodation-requests?view=team&status=1&pageSize=100').Json.rows | Where-Object { $_.id -eq $D1 }).Count -eq 0)
# reject
$mk2 = $raise.Clone(); $mk2.employeeCode = (Q "SELECT u.emp_code FROM user u WHERE u.is_deleted=0 AND u.hod_emailId='$hodLogin' AND $isUser AND COALESCE(u.user_status,0)=0 AND u.emp_code NOT IN ($known,'$tEmp2') AND NOT EXISTS (SELECT 1 FROM accom_request a WHERE a.isDeleted=0 AND a.emp_code=u.emp_code AND a.status IN (1,2,5,8,10)) ORDER BY u.user_pk_id DESC LIMIT 1"); $mk2.reason = "$tag v4 reject"
$r = Call $S['admin'] 'POST' 'api/accommodation-requests' $mk2; Check 'Setup: second request raised' ($r.Status -eq 200) (Err $r); $D2 = [int]$r.Json.id
if ($logReady) {
    $r = & $dec 'hod' $D2 'reject' ''; Check 'Reject without a reason -> 400 (log columns present)' ($r.Status -eq 400) (Err $r)
    $r = & $dec 'hod' $D2 'reject' 'Incomplete information'
    Check 'Reject with a reason -> 200, status 4, reason / by / date stored' ($r.Status -eq 200 -and (Q "SELECT CONCAT(status,'|',hod_decision_reason,'|',hod_decided_by,'|',IF(hod_decided_date IS NULL,'nodate','date')) FROM accom_request WHERE accom_req_pk_id=$D2") -eq "4|Incomplete information|$hodLogin|date") (Err $r)
    $hh2 = (Call $S['hod'] 'GET' 'api/home').Json
    Check 'HOD home: monthly approved / rejected counts are present (log columns)' ($hh2.decisionLog -eq $true -and $hh2.hod.approvedMonth -ge 1 -and $hh2.hod.rejectedMonth -ge 1) "approved=$($hh2.hod.approvedMonth) rejected=$($hh2.hod.rejectedMonth)"
    Check 'Approval stores by / date and no reason' ((Q "SELECT CONCAT(COALESCE(hod_decision_reason,'NULL'),'|',hod_decided_by,'|',IF(hod_decided_date IS NULL,'nodate','date')) FROM accom_request WHERE accom_req_pk_id=$D1") -eq "NULL|$hodLogin|date")
    $rejEmp = $mk2.employeeCode
    Set-TestPassword "u.emp_code='$rejEmp'"
    $rh = (Call (Login $rejEmp $Password).Client 'GET' 'api/home').Json
    $card = @($rh.items | Where-Object { $_.id -eq $D2 })[0]
    Check 'The rejected employee sees the HOD reason on the request (status 4)' ($card -and $card.statusCode -eq 4 -and $card.decisionReason -eq 'Incomplete information') "$($card.statusCode) / $($card.decisionReason)"
    $dd = (Call $S['hod'] 'GET' 'api/home/decisions').Json
    Check 'My decisions lists both decisions of this HOD' ($dd.logReady -eq $true -and @($dd.rows | Where-Object { $_.id -in $D1, $D2 }).Count -eq 2)
} else {
    $r = & $dec 'hod' $D2 'reject' ''
    Check 'Reject without log columns: saved without reason, no error (200, status 4)' ($r.Status -eq 200 -and (QInt "SELECT status FROM accom_request WHERE accom_req_pk_id=$D2") -eq 4) (Err $r)
    $dd = Call $S['hod'] 'GET' 'api/home/decisions'
    Check 'My decisions without log columns: 200 with a flag, not an error' ($dd.Status -eq 200 -and $dd.Json.logReady -eq $false)
    Check 'Home reports decisionLog = false and hides the monthly counts' ((Call $S['hod'] 'GET' 'api/home').Json.decisionLog -eq $false -and $null -eq (Call $S['hod'] 'GET' 'api/home').Json.hod.approvedMonth)
}
# HOD and ROLE_USER (existing rule: raising requests / complaints needs ROLE_USER; the original shows those items only to ROLE_USER)
$hodUid = QInt "SELECT MAX(user_pk_id) FROM user WHERE emp_code='$HodCode' AND is_deleted=0"
$hodHasUser = (QInt "SELECT COUNT(*) FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id=CAST($hodUid AS CHAR) AND r.role_name='ROLE_USER'") -gt 0
if (-not $hodHasUser) {
    Check 'HOD without ROLE_USER: home reports isEmployee = false (no complaint / request tiles)' ((Call $S['hod'] 'GET' 'api/home').Json.isEmployee -eq $false)
    $r = Call $S['hod'] 'GET' 'api/accommodation-requests/form'; Check 'HOD without ROLE_USER: the request form is refused (403)' ($r.Status -eq 403) (Err $r)
    $r = Call $S['admin'] 'POST' 'api/users' @{ action = 'assign-role'; id = $hodUid; role = 'USER' }; Check 'Super Admin assigns ROLE_USER to the HOD through Manage User (no code change)' ($r.Status -eq 200) (Err $r)
    $hhU = (Call $S['hod'] 'GET' 'api/home').Json
    Check 'HOD with ROLE_USER: isEmployee = true, same-session' ($hhU.isEmployee -eq $true -and $hhU.hasQuarter -is [bool]) 
    if (-not $hhU.hasQuarter) { $r = Call $S['hod'] 'GET' 'api/accommodation-requests/form'; Check 'HOD with ROLE_USER and no quarter can open the request form' ($r.Status -eq 200) (Err $r) }
    $r = Call $S['admin'] 'POST' 'api/users' @{ action = 'revoke-role'; id = $hodUid; role = 'USER' }; Check 'ROLE_USER revoked again (test copy restored)' ($r.Status -eq 200) (Err $r)
}$r = Call $S['emp'] 'GET' 'api/home/decisions'; Check 'Employee cannot read My decisions -> 403' ($r.Status -eq 403) (Err $r)
$r = Call $S['emp'] 'GET' 'api/home/queue'; Check 'The removed /api/home/queue endpoint is gone (404)' ($r.Status -eq 404)
$er = (Call $S['emp'] 'GET' 'api/home').Json
$rej = @($er.items | Where-Object { $_.statusCode -eq 4 })[0]
if ($rej) { Check 'Rejected request card data carries status 4 (the page shows status and reason only)' ($rej.kind -eq 'accommodation') }

# ---- Profile: mobile, email, photo ----
S 'Dashboards v4: profile edit (mobile, email, photo)'
$empUid = QInt "SELECT MAX(user_pk_id) FROM user WHERE emp_code='$EmployeeCode' AND is_deleted=0"
$orig = Q "SELECT CONCAT_WS('|',COALESCE(name,''),COALESCE(designation,''),COALESCE(emp_code,''),COALESCE(user_id,''),COALESCE(mobile,''),COALESCE(email,''),COALESCE(image_path,'')) FROM user WHERE user_pk_id=$empUid"
$r = Call $S['emp'] 'POST' 'api/profile' @{ mobile = 'abc' }; Check 'Invalid mobile -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['emp'] 'POST' 'api/profile' @{ email = 'not-an-email' }; Check 'Invalid email -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['emp'] 'POST' 'api/profile' @{ }; Check 'Nothing to save -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['emp'] 'POST' 'api/profile' @{ mobile = '9000000001' } -NoCsrf; Check 'Profile save without the CSRF header -> 403' ($r.Status -eq 403)
$r = Call $anon 'POST' 'api/profile' @{ mobile = '9000000001' }; Check 'Profile save without a session -> 401' ($r.Status -eq 401)
$r = Call $S['emp'] 'POST' 'api/profile' @{ mobile = '9000000001'; email = 'qa.profile@example.com'; name = 'Hacker'; designation = 'CEO'; empCode = '1'; emp_code = '1'; userId = '1' }
Check 'Employee saves mobile and email' ($r.Status -eq 200 -and (Q "SELECT CONCAT(mobile,'|',email) FROM user WHERE user_pk_id=$empUid") -eq '9000000001|qa.profile@example.com') (Err $r)
$now = (Q "SELECT CONCAT_WS('|',COALESCE(name,''),COALESCE(designation,''),COALESCE(emp_code,''),COALESCE(user_id,'')) FROM user WHERE user_pk_id=$empUid"); $was = ($orig -split '\|')[0..3] -join '|'
Check 'Name, designation, employee code and login id are admin-only: unchanged' ($now -eq $was) "$now vs $was"
$png = [Convert]::FromBase64String('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==')
$r = CallPhoto $S['emp'] $png 'me.png' 'image/png' @{ mobile = '9000000001' }
Check 'Photo (PNG) accepted -> 200; image_path = relative YYYYMM/<file> like the original app' ($r.Status -eq 200 -and (Q "SELECT image_path FROM user WHERE user_pk_id=$empUid") -match '^\d{6}/[A-Za-z0-9_-]+-\d+\.png$') (Err $r)
$g = Call $S['emp'] 'GET' 'api/profile/photo'; Check 'Own photo is served (image/png)' ($g.Status -eq 200 -and $g.Type -match 'image/png') "HTTP $($g.Status) $($g.Type)"
$r = Call $S['hod'] 'GET' 'api/profile/photo'; Check 'Another user without a photo gets 404 (a photo is only served to its owner)' ($r.Status -eq 404)
$r = CallPhoto $S['emp'] ([Text.Encoding]::UTF8.GetBytes('<html>not an image</html>')) 'evil.png' 'image/png' @{ }; Check 'A non-image named .png -> 400' ($r.Status -eq 400) (Err $r)
$r = CallPhoto $S['emp'] ([Text.Encoding]::UTF8.GetBytes('GIF89a....')) 'x.gif' 'image/gif' @{ }; Check 'GIF -> 400 (JPG or PNG only)' ($r.Status -eq 400) (Err $r)
$big = New-Object byte[] (2500000); $big[0] = 0x89; $big[1] = 0x50; $big[2] = 0x4E; $big[3] = 0x47
$r = CallPhoto $S['emp'] $big 'big.png' 'image/png' @{ }; Check 'Photo over 2 MB -> 400' ($r.Status -eq 400) (Err $r)
$p0 = $orig -split '\|'
$null = Sql "UPDATE user SET mobile=NULLIF('$($p0[4])',''), email=NULLIF('$(Esc $p0[5])',''), image_path=NULLIF('$($p0[6])','') WHERE user_pk_id=$empUid" $Database
Check 'Test employee profile restored (test copy)' ((Q "SELECT CONCAT_WS('|',COALESCE(name,''),COALESCE(designation,''),COALESCE(emp_code,''),COALESCE(user_id,''),COALESCE(mobile,''),COALESCE(email,''),COALESCE(image_path,'')) FROM user WHERE user_pk_id=$empUid") -eq $orig)
$nw = (Call $S['emp'] 'GET' 'api/news?pageSize=50'); Check 'Colony news reads the existing news table through /api/news' ($nw.Status -eq 200 -and $nw.Json.total -eq (QInt "SELECT COUNT(*) FROM news WHERE COALESCE(is_deleted,0)=0")) (Err $nw)
# =====================================================================================
S 'Super Admin fixes: Allotment Screen summary'
$sm = Call $S['admin'] 'GET' 'api/allotments/summary'
$sqlTotal = QInt "SELECT COUNT(*) FROM flat WHERE isDeleted=0"
$sqlOcc = QInt "SELECT COUNT(DISTINCT x.flat_fk_id) FROM accommodation_allotment x JOIN flat f ON f.flat_pk_id=x.flat_fk_id AND f.isDeleted=0 WHERE COALESCE(x.is_deleted,0)=0 AND COALESCE(x.is_allocated,0)=0"
$sqlVac = QInt "SELECT COUNT(*) FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0 AND is_allocated=1"
Check "Summary: total / occupied / vacant / vacated = SQL ($sqlTotal / $sqlOcc / $($sqlTotal - $sqlOcc) / $sqlVac)" ($sm.Status -eq 200 -and $sm.Json.total -eq $sqlTotal -and $sm.Json.occupied -eq $sqlOcc -and $sm.Json.vacant -eq ($sqlTotal - $sqlOcc) -and $sm.Json.vacated -eq $sqlVac) "$($sm.Body)"
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'GET' 'api/allotments/summary'; Check "Summary for $role -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'POST' 'api/registers/flat' @{ id = 0 }; Check 'Flat edit with no id -> 400' ($r.Status -eq 400) (Err $r)
# =====================================================================================
S 'Manage Accommodation: construction done, last painted date, photo (editable); name, tower, floor, booked flag (read-only)'
$flId = QInt "SELECT MIN(f.flat_pk_id) FROM flat f JOIN floor_flat_map m ON m.flat_fk_id=CAST(f.flat_pk_id AS CHAR) WHERE f.isDeleted=0 AND f.rent<>'' AND f.buildup_area<>''"
$flRow = "SELECT CONCAT_WS('|',COALESCE(flat_name,''),COALESCE(description,''),COALESCE(rent,''),COALESCE(buildup_area,''),COALESCE(year_costruction,''),COALESCE(incharge_civil,''),COALESCE(costruction_done,''),COALESCE(isBooked,''),COALESCE(flat_image_path,''),COALESCE(flat_file_name,''),COALESCE(last_painted_date,'')) FROM flat WHERE flat_pk_id=$flId"
$flOrig = Q $flRow
$five = @{ id = $flId; description = (Q "SELECT COALESCE(description,'') FROM flat WHERE flat_pk_id=$flId"); rent = (Q "SELECT COALESCE(rent,'') FROM flat WHERE flat_pk_id=$flId"); builtUpArea = (Q "SELECT COALESCE(buildup_area,'') FROM flat WHERE flat_pk_id=$flId"); yearOfConstruction = (Q "SELECT COALESCE(year_costruction,'') FROM flat WHERE flat_pk_id=$flId"); civilIncharge = (Q "SELECT COALESCE(incharge_civil,'') FROM flat WHERE flat_pk_id=$flId") }
function FlatWith($extra) { $x = $five.Clone(); foreach ($k in $extra.Keys) { $x[$k] = $extra[$k] }; return $x }
$r = Call $S['admin'] 'POST' 'api/registers/flat' (FlatWith @{ constructionDone = 'Yes 2012' }); Check 'Construction done saves' ($r.Status -eq 200 -and (Q "SELECT costruction_done FROM flat WHERE flat_pk_id=$flId") -eq 'Yes 2012') (Err $r)
Check 'Construction done reads back (detail)' ((Call $S['admin'] 'GET' "api/registers/flat?id=$flId").Json.constructionDone -eq 'Yes 2012')
$r = Call $S['admin'] 'POST' 'api/registers/flat' (FlatWith @{ lastPainted = '2025-03-04' }); Check 'Last painted date saves' ($r.Status -eq 200 -and (Q "SELECT last_painted_date FROM flat WHERE flat_pk_id=$flId") -eq '2025-03-04 00:00:00') (Err $r)
Check 'Last painted date reads back (detail)' (([string](Call $S['admin'] 'GET' "api/registers/flat?id=$flId").Json.lastPainted) -like '2025-03-04*')
$pngF = [Convert]::FromBase64String('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==')
$r = CallPhoto $S['admin'] $pngF 'quarter photo.png' 'image/png' (FlatWith @{ constructionDone = 'Yes 2012' }) 'api/registers/flat'
Check 'Photo (PNG) saves: path under documents.basePath as YYYYMM/flat-<id>-<time>.png (path only, no binary in the DB)' ($r.Status -eq 200 -and (Q "SELECT flat_image_path FROM flat WHERE flat_pk_id=$flId") -match "^\d{6}/flat-$flId-\d+\.png$" -and (Q "SELECT flat_file_name FROM flat WHERE flat_pk_id=$flId") -eq 'quarter photo.png') (Err $r)
Check 'Photo reads back: detail says hasPhoto, flat-photo serves image/png' (((Call $S['admin'] 'GET' "api/registers/flat?id=$flId").Json.hasPhoto -eq 1) -and ($g = Call $S['admin'] 'GET' "api/registers/flat-photo?id=$flId").Status -eq 200 -and $g.Type -match 'image/png') "HTTP $($g.Status) $($g.Type)"
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'GET' "api/registers/flat-photo?id=$flId"; Check "Quarter photo for $role -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'GET' 'api/registers/flat-photo?id=999999999'; Check 'Photo of an unknown quarter -> 404' ($r.Status -eq 404)
$keep = Q "SELECT CONCAT_WS('|',COALESCE(costruction_done,''),COALESCE(flat_image_path,''),COALESCE(last_painted_date,'')) FROM flat WHERE flat_pk_id=$flId"
$r = Call $S['admin'] 'POST' 'api/registers/flat' (FlatWith @{ rent = '4321' }); Check 'An edit of the five older fields leaves construction done, last painted date and photo unchanged' ($r.Status -eq 200 -and (Q "SELECT CONCAT_WS('|',COALESCE(costruction_done,''),COALESCE(flat_image_path,''),COALESCE(last_painted_date,'')) FROM flat WHERE flat_pk_id=$flId") -eq $keep) (Err $r)
foreach ($case in @(@('last painted not a date', @{ lastPainted = 'abc' }), @('last painted in the future', @{ lastPainted = '2999-01-01' }), @('construction done with markup', @{ constructionDone = '<b>x</b>' }), @('construction done too long', @{ constructionDone = ('A' * 101) }))) {
    $r = Call $S['admin'] 'POST' 'api/registers/flat' (FlatWith $case[1]); Check "Flat edit: $($case[0]) -> 400" ($r.Status -eq 400) (Err $r) }
$r = CallPhoto $S['admin'] ([Text.Encoding]::UTF8.GetBytes('<html>not an image</html>')) 'evil.png' 'image/png' $five 'api/registers/flat'; Check 'Quarter photo: a non-image named .png -> 400' ($r.Status -eq 400) (Err $r)
$r = CallPhoto $S['admin'] ([Text.Encoding]::UTF8.GetBytes('GIF89a....')) 'x.gif' 'image/gif' $five 'api/registers/flat'; Check 'Quarter photo: GIF -> 400' ($r.Status -eq 400) (Err $r)
$bigF = New-Object byte[] (2500000); $bigF[0] = 0x89; $bigF[1] = 0x50; $bigF[2] = 0x4E; $bigF[3] = 0x47
$r = CallPhoto $S['admin'] $bigF 'big.png' 'image/png' $five 'api/registers/flat'; Check 'Quarter photo over 2 MB -> 400' ($r.Status -eq 400) (Err $r)
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/registers/flat' (FlatWith @{ constructionDone = 'x' }); Check "Quarter edit by $role -> 403" ($r.Status -eq 403) (Err $r) }
# read-only and unknown fields: 400 with the field name, nothing changed, never 200
$beforeRO = Q $flRow
foreach ($ro in 'name', 'flat', 'flatName', 'flat_name', 'tower', 'towerId', 'floor', 'floorId', 'booked', 'isBooked', 'foo') {
    $r = Call $S['admin'] 'POST' 'api/registers/flat' (FlatWith @{ $ro = '1' })
    Check "Read-only / unknown field '$ro' -> 400 naming the field (never 200)" ($r.Status -eq 400 -and $r.Json.error -match [regex]::Escape("'$ro'")) (Err $r)
}
$r = CallPhoto $S['admin'] $pngF 'x.png' 'image/png' @{ id = $flId; name = 'X' } 'api/registers/flat'; Check 'A read-only field sent together with a photo -> 400 and the photo is not stored' ($r.Status -eq 400 -and (Q $flRow) -eq $beforeRO) (Err $r)
Check 'Rejected requests changed nothing (name, tower / floor mapping, booked flag, other columns)' ((Q $flRow) -eq $beforeRO)
# restore the quarter (test copy)
$o = $flOrig -split '\|'; $null = Sql "UPDATE flat SET flat_name=NULLIF('$(Esc $o[0])',''), description=NULLIF('$(Esc $o[1])',''), rent=NULLIF('$($o[2])',''), buildup_area=NULLIF('$($o[3])',''), year_costruction=NULLIF('$($o[4])',''), incharge_civil=NULLIF('$(Esc $o[5])',''), costruction_done=NULLIF('$(Esc $o[6])',''), isBooked=NULLIF('$($o[7])',''), flat_image_path=NULLIF('$($o[8])',''), flat_file_name=NULLIF('$(Esc $o[9])',''), last_painted_date=NULLIF('$($o[10])','') WHERE flat_pk_id=$flId" $Database
Check 'Test quarter restored (test copy)' ((Q $flRow) -eq $flOrig)
# =====================================================================================
S 'Part B step 1: Add New user, full edit, status and roles, CSV, read-only reports'
function CallCsv($client, [string]$text, [string]$fname, [string]$action, [string]$path = 'api/user-admin') {
    $mp = New-Object System.Net.Http.MultipartFormDataContent
    $mp.Add((New-Object System.Net.Http.StringContent($action)), 'action')
    if ($null -ne $text) { $bc = New-Object System.Net.Http.ByteArrayContent(, [Text.Encoding]::UTF8.GetBytes($text)); $bc.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse('text/csv'); $mp.Add($bc, 'file', $fname) }
    $msg = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$BaseUrl/$path")
    $msg.Headers.Add('Accept', 'application/json'); $msg.Headers.Add('X-Portal-Request', '1'); $msg.Content = $mp
    $task = $client.SendAsync($msg); $null = $task.Wait(); return Read-Response $task.Result
}
$pre = 'QB' + (Get-Date -Format 'MMddHHmmss')
$dg = Q "SELECT MIN(desg_name) FROM designation WHERE COALESCE(is_deleted,0)=0 AND TRIM(desg_name)<>''"
$dp = Q "SELECT MIN(dept_name) FROM department WHERE COALESCE(is_deleted,0)=0 AND TRIM(dept_name)<>''"
$nu = @{ action = 'add'; employeeCode = "${pre}A"; firstName = 'Qa'; lastName = 'Added'; email = "$pre.a@example.com"; mobile = '+91 9876543210'; phone = ''; extension = '123'; designation = $dg; department = $dp; dateOfJoining = '2026-01-15'; gender = 'Female'; maritalStatus = 'Single'; hodLoginId = $otherHodLogin; role = 'USER' }
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/user-admin' $nu; Check "Add New by $role -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'POST' 'api/user-admin' $nu -NoCsrf; Check 'Add New without CSRF header -> 403' ($r.Status -eq 403)
$bads = @(@('duplicate employee code (existing user)', 'employeeCode', $EmployeeCode, 409), @('duplicate login id (email of an existing user)', 'email', $empLogin, 409), @('bad email', 'email', 'not-an-email', 400), @('bad email 2', 'email', 'a@b', 400),
    @('missing HOD login id', 'hodLoginId', '', 400), @('unknown HOD login id', 'hodLoginId', 'no.such.login@example.com', 400), @('missing first name', 'firstName', '', 400), @('missing mobile', 'mobile', '', 400),
    @('designation not in master', 'designation', 'Not A Real Designation', 400), @('department not in master', 'department', 'Not A Real Department', 400), @('future joining date', 'dateOfJoining', '2999-01-01', 400),
    @('markup in name', 'firstName', '<b>x</b>', 400), @('unknown role through Add New', 'role', 'NOT_A_ROLE', 400), @('missing employee code', 'employeeCode', '', 400))
$usersBefore = QInt "SELECT COUNT(*) FROM user"
foreach ($b in $bads) { $bad = $nu.Clone(); $bad[$b[1]] = $b[2]; if ($b[1] -ne 'employeeCode') { $bad.employeeCode = "${pre}Z" }; $r = Call $S['admin'] 'POST' 'api/user-admin' $bad; Check "Add New: $($b[0]) -> $($b[3])" ($r.Status -eq $b[3]) (Err $r) }
Check 'Rejected Add New requests created no row' ((QInt "SELECT COUNT(*) FROM user") -eq $usersBefore)
$r = Call $S['admin'] 'POST' 'api/user-admin' $nu; Check 'Add New happy path -> 200 with a temporary password shown once' ($r.Status -eq 200 -and $r.Json.tempPassword.Length -eq 10 -and $r.Json.loginId -eq "$pre.a@example.com") (Err $r)
$tmpA = $r.Json.tempPassword; $idA = [int]$r.Json.id
$row = Q "SELECT CONCAT_WS('|',emp_code,user_id,name,first_name,last_name,email,mobile,ext_no,designation,department,DOJ,gender,marital_status,hod_emailId,user_status,is_deleted,IF(password LIKE '`$2a`$%','bcrypt','other'),IF(designation_fk_id IS NULL OR department_fk_id IS NULL OR company_fk_id IS NULL OR location_fk_id IS NULL,'nofk','fk')) FROM user WHERE user_pk_id=$idA"
Check 'Stored: login id = email, split name, master values and keys, DOJ ISO, active, BCrypt hash' ($row -eq "${pre}A|$pre.a@example.com|Qa Added|Qa|Added|$pre.a@example.com|+91 9876543210|123|$dg|$dp|2026-01-15|Female|Single|$otherHodLogin|0|0|bcrypt|fk") $row
Check 'HOD name stored from the HOD login id' ((Q "SELECT hod_name FROM user WHERE user_pk_id=$idA") -eq (Q "SELECT COALESCE(NULLIF(TRIM(CONCAT_WS(' ',first_name,last_name)),''),name) FROM user WHERE user_id='$otherHodLogin' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"))
Check 'One ROLE_USER row inserted in user_roles' ((Q "SELECT GROUP_CONCAT(r.role_name) FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id='$idA'") -eq 'ROLE_USER')
Check 'Temporary password is not stored in clear text' ((QInt "SELECT COUNT(*) FROM user WHERE user_pk_id=$idA AND password='$tmpA'") -eq 0)
$r = Call $S['admin'] 'POST' 'api/user-admin' $nu; Check 'Adding the same employee code again -> 409' ($r.Status -eq 409) (Err $r)
$nb = $nu.Clone(); $nb.employeeCode = "${pre}B"; $nb.email = ''; $nb.mobile = '9876500001'; $nb.role = 'HELPDESK'
$r = Call $S['admin'] 'POST' 'api/user-admin' $nb; Check 'Add New without email: login id = employee code, role Helpdesk' ($r.Status -eq 200 -and $r.Json.loginId -eq "${pre}B" -and (Q "SELECT CONCAT(user_id,'|',COALESCE(email,'NULL')) FROM user WHERE user_pk_id=$($r.Json.id)") -eq "${pre}B|NULL") (Err $r)
$tmpB = $r.Json.tempPassword; $idB = [int]$r.Json.id
Check 'Role Helpdesk stored' ((Q "SELECT GROUP_CONCAT(r.role_name) FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id='$idB'") -eq 'ROLE_HELPDESK')

# ---- Add New (round 6): password typed twice, Company / Location, Super Admin role, HOD lookup, profile picture
S 'Add New: password, company / location, roles, HOD lookup, photo'
$pre6 = 'QG' + (Get-Date -Format 'MMddHHmmss')   # own prefix: the CSV tests above search by $pre
function CallMulti($client, [hashtable]$fields, [byte[]]$photo, [string]$photoName) {
    $mp = New-Object System.Net.Http.MultipartFormDataContent
    foreach ($k in $fields.Keys) { $mp.Add((New-Object System.Net.Http.StringContent([string]$fields[$k])), $k) }
    if ($null -ne $photo) { $bc = New-Object System.Net.Http.ByteArrayContent(, $photo); $bc.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse('application/octet-stream'); $mp.Add($bc, 'photo', $photoName) }
    $msg = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$BaseUrl/api/user-admin")
    $msg.Headers.Add('Accept', 'application/json'); $msg.Headers.Add('X-Portal-Request', '1'); $msg.Content = $mp
    $task = $client.SendAsync($msg); $null = $task.Wait(); return Read-Response $task.Result
}
$lk = Call $S['admin'] 'GET' 'api/user-admin/lookups'
Check 'Lookups offer all four Add New roles with database names' ($lk.Status -eq 200 -and (($lk.Json.addRoles | ForEach-Object { $_.label }) -join ',') -eq 'ROLE_USER,ROLE_SUPERADMIN,ROLE_HOD_APPROVER,ROLE_HELPDESK') (Err $lk)
$dgAll = QInt "SELECT COUNT(DISTINCT TRIM(desg_name)) FROM designation WHERE COALESCE(is_deleted,0)=0 AND desg_name IS NOT NULL AND TRIM(desg_name)<>''"
$dpAll = QInt "SELECT COUNT(DISTINCT TRIM(dept_name)) FROM department WHERE COALESCE(is_deleted,0)=0 AND dept_name IS NOT NULL AND TRIM(dept_name)<>''"
Check 'Designation lookup = every live designation in the database' (@($lk.Json.designations).Count -eq $dgAll) "$(@($lk.Json.designations).Count) vs $dgAll"
Check 'Department lookup = every live department in the database' (@($lk.Json.departments).Count -eq $dpAll) "$(@($lk.Json.departments).Count) vs $dpAll"
Check 'Company list contains JSPL' (@($lk.Json.companies | Where-Object { $_.name -match 'JSPL' }).Count -ge 1)
$jsplId = [int](@($lk.Json.companies | Where-Object { $_.name -match 'JSPL' })[0].id); $locId = [int]$lk.Json.locations[0].id
$r = Call $S['admin'] 'GET' "api/user-admin/hod?login=$([uri]::EscapeDataString($otherHodLogin))"; Check 'HOD lookup returns the HOD name' ($r.Status -eq 200 -and $r.Json.name.Length -gt 1) (Err $r)
$r = Call $S['admin'] 'GET' 'api/user-admin/hod?login=no.such.login@example.com'; Check 'HOD lookup: unknown login -> 404' ($r.Status -eq 404)
$r = Call $S['emp'] 'GET' "api/user-admin/hod?login=$([uri]::EscapeDataString($otherHodLogin))"; Check 'HOD lookup for emp -> 403' ($r.Status -eq 403)
$n6 = $nu.Clone(); $n6.employeeCode = "${pre6}C"; $n6.email = "$pre6.c@example.com"; $n6.mobile = '9876500003'
$x = $n6.Clone(); $x.password = 'Abcdef12'; $x.repeatPassword = 'Abcdef13'; $r = Call $S['admin'] 'POST' 'api/user-admin' $x; Check 'Password and Repeat Password differ -> 400' ($r.Status -eq 400) (Err $r)
$x = $n6.Clone(); $x.password = 'Abc12'; $x.repeatPassword = 'Abc12'; $r = Call $S['admin'] 'POST' 'api/user-admin' $x; Check 'Password shorter than 8 -> 400' ($r.Status -eq 400) (Err $r)
$x = $n6.Clone(); $x.companyId = '99999'; $r = Call $S['admin'] 'POST' 'api/user-admin' $x; Check 'Unknown company -> 400' ($r.Status -eq 400) (Err $r)
$x = $n6.Clone(); $x.locationId = '99999'; $r = Call $S['admin'] 'POST' 'api/user-admin' $x; Check 'Unknown location -> 400' ($r.Status -eq 400) (Err $r)
Check 'Rejected requests created no row (round 6)' ((QInt "SELECT COUNT(*) FROM user WHERE emp_code IN ('${pre6}C')") -eq 0)
$n6.password = 'Abcdef12'; $n6.repeatPassword = 'Abcdef12'; $n6.companyId = "$jsplId"; $n6.locationId = "$locId"; $n6.role = 'USER_ADMIN'
$r = Call $S['admin'] 'POST' 'api/user-admin' $n6
Check 'Add New with typed password, company, location and Super Admin role -> 200, no temporary password returned' ($r.Status -eq 200 -and $r.Json.passwordSet -eq $true -and -not $r.Json.tempPassword) (Err $r)
$idC = [int]$r.Json.id
Check 'Stored: company and location keys, BCrypt hash, Super Admin role' ((Q "SELECT CONCAT(company_fk_id,'|',location_fk_id,'|',IF(password LIKE '`$2a`$%','bcrypt','other')) FROM user WHERE user_pk_id=$idC") -eq "$jsplId|$locId|bcrypt" -and (Q "SELECT GROUP_CONCAT(r.role_name) FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id='$idC'") -eq 'ROLE_SUPERADMIN')
Check 'The typed password is not stored in clear text' ((QInt "SELECT COUNT(*) FROM user WHERE user_pk_id=$idC AND password='Abcdef12'") -eq 0)
$lgC = Login "${pre6}C" 'Abcdef12'; Check 'Login works with the password typed in the form' ($lgC.Response.Status -eq 302 -and $lgC.Response.Location -match 'portal\.jsp')
$png = [byte[]](0x89,0x50,0x4E,0x47,0x0D,0x0A,0x1A,0x0A,0,0,0,0,0,0,0,0,0,0)
$n7 = $nu.Clone(); $n7.employeeCode = "${pre6}D"; $n7.email = "$pre6.d@example.com"; $n7.mobile = '9876500004'
$r = CallMulti $S['admin'] $n7 ([Text.Encoding]::ASCII.GetBytes('not an image at all')) 'x.png'; Check 'Add New with a non-image photo -> 400' ($r.Status -eq 400) (Err $r)
Check 'Rejected photo created no row' ((QInt "SELECT COUNT(*) FROM user WHERE emp_code='${pre6}D'") -eq 0)
$r = CallMulti $S['admin'] $n7 $png 'photo.png'
Check 'Add New with a PNG photo -> 200 (user created; photo stored or a clear note when storage is not configured)' ($r.Status -eq 200 -and ($r.Json.photoSaved -eq $true -or $r.Json.photoNote)) (Err $r)
if ($r.Json.photoSaved -eq $true) { Check 'image_path saved for the new user' ((Q "SELECT image_path FROM user WHERE user_pk_id=$($r.Json.id)") -match '^\d{6}/') }

# ---- login: BCrypt user, plain-text stored password refused, wrong password, rate limit
$lg = Login "${pre}A" $tmpA; Check 'Login works for the new BCrypt user (employee code + temporary password)' ($lg.Response.Status -eq 302 -and $lg.Response.Location -match 'portal\.jsp')
$lgBad = Login "${pre}A" 'wrong-password'; Check 'Wrong password for the BCrypt user is refused' ($lgBad.Response.Status -ne 302)
$null = Sql "UPDATE user SET password='$(Esc $Password)' WHERE emp_code='$EmployeeCode' AND is_deleted=0" $Database
$lgPlain = Login $EmployeeCode $Password; Check 'A password stored as plain text is refused (BCrypt only)' ($lgPlain.Response.Status -ne 302)
Set-TestPassword "u.emp_code='$EmployeeCode'"
$lgHash = Login $EmployeeCode $Password; Check 'The same password works once stored as BCrypt' ($lgHash.Response.Status -eq 302 -and $lgHash.Response.Location -match 'portal\.jsp')
$probeCode = "rl$tag"
1..5 | ForEach-Object { $null = Login $probeCode 'wrong-password' }
$lgLocked = Login $probeCode 'wrong-password'; Check 'Sixth sign-in after 5 wrong passwords -> 429 (rate limit)' ($lgLocked.Response.Status -eq 429)
$r = Call $lg.Client 'GET' 'api/dashboard'; Check 'New user session works' ($r.Status -eq 200) (Err $r)

# ---- full edit: status + role; employee code and password fixed
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'GET' "api/users/edit-data?id=$idA"; Check "Edit data by $role -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'GET' "api/users/edit-data?id=$idA"; Check 'Super Admin loads the edit form data (names, dates, status, roles)' ($r.Status -eq 200 -and $r.Json.first_name -eq 'Qa' -and $r.Json.employee_code -eq "${pre}A" -and $r.Json.user_status -eq 0 -and $r.Json.date_of_joining -eq '2026-01-15') (Err $r)
$pwBefore = Q "SELECT password FROM user WHERE user_pk_id=$idA"
$dg2 = Q "SELECT MAX(desg_name) FROM designation WHERE COALESCE(is_deleted,0)=0 AND TRIM(desg_name)<>''"
$ed = @{ action = 'edit'; id = $idA; firstName = 'Qab'; lastName = 'Edited'; email = "$pre.a2@example.com"; mobile = '+91 9876500002'; designation = $dg2; dateOfJoining = '2026-02-01'; gender = 'Male'; maritalStatus = 'Married'; userStatus = '0'; roles = 'USER,HELPDESK'; employeeCode = 'IGNORED'; password = 'IGNORED' }
$r = Call $S['admin'] 'POST' 'api/users' $ed; Check 'Full edit saves names, email, mobile, designation, dates, gender, marital status and roles' ($r.Status -eq 200) (Err $r)
$row = Q "SELECT CONCAT_WS('|',emp_code,user_id,name,email,mobile,designation,DOJ,gender,marital_status,user_status) FROM user WHERE user_pk_id=$idA"
Check 'Stored edit values; employee code and login id unchanged; unsent fields (department, HOD) untouched' ($row -eq "${pre}A|$pre.a@example.com|Qab Edited|$pre.a2@example.com|+91 9876500002|$dg2|2026-02-01|Male|Married|0" -and (Q "SELECT CONCAT(department,'|',hod_emailId) FROM user WHERE user_pk_id=$idA") -eq "$dp|$otherHodLogin") $row
Check 'Password hash untouched by edit (and the posted "password" / "employeeCode" fields were ignored)' ((Q "SELECT password FROM user WHERE user_pk_id=$idA") -eq $pwBefore)
Check 'Roles now Employee + Helpdesk' ((Q "SELECT GROUP_CONCAT(r.role_name ORDER BY r.role_pk_id) FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id='$idA'") -eq 'ROLE_USER,ROLE_HELPDESK')
$r = Call $lg.Client 'GET' 'api/dashboard'; Check 'Edited user keeps working (roles re-read each request)' ($r.Status -eq 200)
foreach ($case in @(@('no role left', 'roles', ''), @('unknown role', 'roles', 'FOO'), @('bad email', 'email', 'nope'), @('bad gender', 'gender', 'X'), @('bad date', 'dateOfJoining', '31-31-2026'), @('designation outside master', 'designation', 'Nope Nope'))) {
    $bad = $ed.Clone(); $bad[$case[1]] = $case[2]; $r = Call $S['admin'] 'POST' 'api/users' $bad; Check "Edit: $($case[0]) -> 400" ($r.Status -eq 400) (Err $r) }
$self = @{ action = 'edit'; id = $adminUser; roles = 'USER' }; $r = Call $S['admin'] 'POST' 'api/users' $self; Check 'Admin cannot remove own Super Admin role through edit -> 409' ($r.Status -eq 409) (Err $r)
$ed.userStatus = '1'; $r = Call $S['admin'] 'POST' 'api/users' $ed; Check 'Edit sets status Deactivated' ($r.Status -eq 200 -and (QInt "SELECT user_status FROM user WHERE user_pk_id=$idA") -eq 1) (Err $r)
$lgD = Login "${pre}A" $tmpA; Check 'Deactivated user cannot log in (correct password refused, clear message)' ($lgD.Response.Status -ne 302 -and $lgD.Response.Body -match 'deactivated') "HTTP $($lgD.Response.Status)"
$r = Call $lg.Client 'GET' 'api/dashboard'; Check 'Session of a user deactivated meanwhile is refused (403)' ($r.Status -eq 403) (Err $r)
$ed.userStatus = '0'; $ed.roles = 'USER'; $r = Call $S['admin'] 'POST' 'api/users' $ed; $lgR = Login "${pre}A" $tmpA; Check 'Reactivated user (role Employee only) can log in again' ($r.Status -eq 200 -and $lgR.Response.Status -eq 302) (Err $r)
Check 'Role removed again' ((Q "SELECT GROUP_CONCAT(r.role_name) FROM user_roles ur JOIN role r ON r.role_pk_id=CAST(ur.role_fk_id AS UNSIGNED) WHERE ur.user_fk_id='$idA'") -eq 'ROLE_USER')

# ---- CSV download / template / upload
$r = Call $S['admin'] 'GET' 'api/user-admin/template'; Check 'CSV template downloads with the column header' ($r.Status -eq 200 -and $r.Type -match 'text/csv' -and $r.Body -match 'employee_code,first_name,last_name,email,mobile,phone,ext_no,designation,department,date_of_joining,date_of_grade,gender,marital_status,hod_login_id,role')
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'GET' 'api/user-admin/export'; Check "CSV download by $role -> 403" ($r.Status -eq 403) }
$r = Call $S['admin'] 'GET' "api/user-admin/export?q=$pre"; $csv = $r.Body.TrimStart([char]0xFEFF)
Check 'CSV download (filtered by search) has the 2 new employees, no password column' ($r.Status -eq 200 -and @($csv -split "`r?`n" | Where-Object { $_ -match "^$pre" }).Count -eq 2 -and $csv -notmatch 'password')
Check 'Formula guard: a mobile starting with + is exported with a leading quote' ($csv -match "'\+91 9876500002")
$r = CallCsv $S['admin'] $csv 'users.csv' 'csv-preview'
Check 'CSV round trip: re-uploading the download shows only "unchanged" (nothing to add, update or reject)' ($r.Status -eq 200 -and $r.Json.counts.unchanged -eq 2 -and $r.Json.counts.add -eq 0 -and $r.Json.counts.update -eq 0 -and $r.Json.counts.reject -eq 0) ($r.Body)
$hdr = ($csv -split "`r?`n")[0]
$lines = @($hdr,
    "${pre}A,Qac,Edited,,,,,,,,,,,,",                                                      # update: first name only, blank = unchanged
    "${pre}C,Csv,Added,$pre.c@example.com,9876500003,,,$dg,$dp,2026-03-01,,Male,Single,$otherHodLogin,USER",  # add
    "${pre}D,Bad,Email,not-an-email,9876500004,,,$dg,$dp,2026-03-01,,Male,Single,$otherHodLogin,USER",       # reject: email
    "${pre}E,No,Hod,$pre.e@example.com,9876500005,,,$dg,$dp,2026-03-01,,Male,Single,nobody.here@example.com,USER", # reject: HOD
    "${pre}C,Dup,InFile,$pre.c2@example.com,9876500006,,,$dg,$dp,2026-03-01,,Male,Single,$otherHodLogin,USER",     # reject: repeated in file
    "$EmployeeCode,Dup,Existing,$pre.x@example.com,9876500007,,,$dg,$dp,2026-03-01,,Male,Single,$otherHodLogin,USER") # existing user (update) - first name change only matters in preview
$body = ($lines -join "`r`n") + "`r`n"
$usersBefore = QInt "SELECT COUNT(*) FROM user"; $nameBefore = Q "SELECT name FROM user WHERE user_pk_id=$idA"
$r = CallCsv $S['admin'] $body 'users.csv' 'csv-preview'
$byLine = @{}; if ($r.Json) { foreach ($x in $r.Json.rows) { $byLine[$x.employeeCode + '#' + $x.line] = $x.action } }
Check 'Preview classifies rows: 1 add, 2 update, 3 rejected (bad email, unknown HOD, repeated code)' ($r.Status -eq 200 -and $r.Json.counts.add -eq 1 -and $r.Json.counts.update -eq 2 -and $r.Json.counts.reject -eq 3) ($r.Body)
Check 'Preview wrote nothing' ((QInt "SELECT COUNT(*) FROM user") -eq $usersBefore -and (Q "SELECT name FROM user WHERE user_pk_id=$idA") -eq $nameBefore)
$ex = $EmployeeCode; $exName = Q "SELECT CONCAT_WS('|',name,email,mobile,designation,department,hod_emailId) FROM user WHERE emp_code='$ex' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$pwEx = Q "SELECT password FROM user WHERE emp_code='$ex' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$lines = $lines[0..5]; $body = ($lines -join "`r`n") + "`r`n"      # leave the shared test employee out of the confirm
$r = CallCsv $S['admin'] $body 'users.csv' 'csv-confirm'
Check 'Confirm applies the valid rows: 1 added, 1 updated, 3 skipped; one temporary password returned' ($r.Status -eq 200 -and $r.Json.counts.add -eq 1 -and $r.Json.counts.update -eq 1 -and $r.Json.counts.reject -eq 3 -and @($r.Json.credentials).Count -eq 1) ($r.Body)
Check 'CSV update changed only the first name (blank cells left unchanged); the added user is BCrypt, active, ROLE_USER' ((Q "SELECT CONCAT_WS('|',name,email,mobile) FROM user WHERE user_pk_id=$idA") -eq "Qac Edited|$pre.a2@example.com|+91 9876500002" -and (Q "SELECT CONCAT_WS('|',user_id,IF(password LIKE '`$2a`$%','bcrypt','other'),user_status) FROM user WHERE emp_code='${pre}C' AND is_deleted=0") -eq "$pre.c@example.com|bcrypt|0")
Check 'Rejected CSV rows created nothing (bad email, unknown HOD, repeated code)' ((QInt "SELECT COUNT(*) FROM user WHERE emp_code IN ('${pre}D','${pre}E') AND is_deleted=0") -eq 0 -and (QInt "SELECT COUNT(*) FROM user WHERE emp_code='${pre}C' AND is_deleted=0") -eq 1)
Check 'CSV never touched an existing password' ((Q "SELECT password FROM user WHERE emp_code='$ex' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1") -eq $pwEx -and (Q "SELECT CONCAT_WS('|',name,email,mobile,designation,department,hod_emailId) FROM user WHERE emp_code='$ex' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1") -eq $exName)
$cr = CallCsv $S['admin'] "employee_code,password`r`nX1,secret`r`n" 'u.csv' 'csv-preview'; Check 'A password column is refused (400 unknown column)' ($cr.Status -eq 400 -and $cr.Json.error -match 'password')
$cr = CallCsv $S['admin'] "first_name`r`nA`r`n" 'u.csv' 'csv-preview'; Check 'CSV without employee_code header -> 400' ($cr.Status -eq 400)
$cr = CallCsv $S['admin'] 'a' 'u.txt' 'csv-preview'; Check 'Non-CSV file name -> 400' ($cr.Status -eq 400)
$cr = CallCsv $S['admin'] $null 'u.csv' 'csv-preview'; Check 'No file -> 400' ($cr.Status -eq 400)
foreach ($role in 'hod', 'emp', 'hd') { $cr = CallCsv $S[$role] $body 'u.csv' 'csv-confirm'; Check "CSV upload by $role -> 403" ($cr.Status -eq 403) }

# ---- read-only reports
$emailNullBefore = QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND (email IS NULL OR TRIM(email)='')"
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'GET' 'api/user-admin/duplicates'; Check "Duplicate report by $role -> 403" ($r.Status -eq 403); $r = Call $S[$role] 'GET' 'api/user-admin/email-preview'; Check "Email preview by $role -> 403" ($r.Status -eq 403) }
$dupSql = QInt "SELECT COUNT(*) FROM (SELECT emp_code FROM user WHERE is_deleted=0 AND emp_code IS NOT NULL AND TRIM(emp_code)<>'' GROUP BY emp_code HAVING COUNT(*)>1) d"
$r = Call $S['admin'] 'GET' 'api/user-admin/duplicates'; Check 'Duplicate employee-code report = SQL count, read-only' ($r.Status -eq 200 -and $r.Json.readOnly -eq $true -and $r.Json.duplicateCodes -eq $dupSql -and @($r.Json.rows).Count -eq $dupSql) "$($r.Json.duplicateCodes) vs $dupSql"
$r = Call $S['admin'] 'GET' 'api/user-admin/duplicates?format=csv'; Check 'Duplicate report downloads as CSV' ($r.Status -eq 200 -and $r.Type -match 'text/csv' -and $r.Body -match 'employee_code,records')
$rx = "'^[^ @]+@[^ @]+[.][^ @]+`$'"
$tot = QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0"; $nul = QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND (email IS NULL OR TRIM(email)='')"
$phc = QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND email IS NOT NULL AND TRIM(email)<>'' AND NOT (email REGEXP $rx)"
$nfix = QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND (email IS NULL OR TRIM(email)='') AND user_id REGEXP $rx"
$pfix = QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND email IS NOT NULL AND TRIM(email)<>'' AND NOT (email REGEXP $rx) AND user_id REGEXP $rx"
$r = Call $S['admin'] 'GET' 'api/user-admin/email-preview'; $j = $r.Json
Check 'Email fill preview counts = SQL (total, empty, placeholder, login id is an email)' ($r.Status -eq 200 -and $j.readOnly -eq $true -and $j.totalUsers -eq $tot -and $j.emailNull -eq $nul -and $j.emailPlaceholder -eq $phc -and $j.nullWithLoginEmail -eq $nfix -and $j.placeholderWithLoginEmail -eq $pfix -and $j.noUsableEmail -eq ($nul + $phc)) "$($j.totalUsers)/$tot $($j.emailNull)/$nul $($j.emailPlaceholder)/$phc $($j.nullWithLoginEmail)/$nfix"
Check 'Email preview samples: at most 20 each, login id shown as the proposed email, placeholders separate' (@($j.sampleNull).Count -le 20 -and @($j.samplePlaceholder).Count -le 20 -and (@($j.sampleNull | Where-Object { $_.loginId -ne $_.proposedEmail }).Count -eq 0) -and (@($j.sampleNull | Where-Object { $_.currentEmail }).Count -eq 0))
Check 'Reports changed no data (empty-email count unchanged)' ((QInt "SELECT COUNT(*) FROM user WHERE is_deleted=0 AND (email IS NULL OR TRIM(email)='')") -eq $emailNullBefore)

# ---- cleanup: the QA users exist only on the disposable test copy
$null = Sql "DELETE FROM user_roles WHERE user_fk_id IN (SELECT CAST(user_pk_id AS CHAR) FROM user WHERE emp_code LIKE '$pre%'); DELETE FROM user WHERE emp_code LIKE '$pre%'" $Database
Check 'QA users removed from the test copy' ((QInt "SELECT COUNT(*) FROM user WHERE emp_code LIKE '$pre%'") -eq 0)
# =====================================================================================
S 'Round 5b: complaints CSV, Edit User company/location, status e-mails'
# CSV export / template / import (Super Admin only, existing complaints only)
foreach ($role in 'emp', 'hd', 'hod') { $r = Call $S[$role] 'GET' 'api/complaints/export'; Check "Complaints CSV export by $role -> 403" ($r.Status -eq 403) }
$r = Call $S['admin'] 'GET' "api/complaints/export?q=CMP$C2"; Check 'Admin exports complaints CSV' ($r.Status -eq 200 -and $r.Type -match 'text/csv' -and $r.Body -match 'complaint_no,employee_code' -and $r.Body -match "CMP$C2")
$r = Call $S['admin'] 'GET' 'api/complaints/template'; Check 'Complaints CSV template downloads' ($r.Status -eq 200 -and $r.Body -match 'complaint_no,engineer,work_progress,expected_date')
$before = QInt "SELECT COUNT(*) FROM complaint"
$due2 = (Get-Date).AddDays(9).ToString('yyyy-MM-dd')
$csv = "complaint_no,engineer,work_progress,expected_date,comments,mark_solved`r`nCMP$C2,,Under Observation,$due2,$tag csv note,`r`nCMP99999999,,In Process,,,`r`nCMP$C,,In Process,,,`r`nCMP$C2,,In Process,,,`r`n"
$r = CallCsv $S['admin'] $csv 'c.csv' 'csv-preview' 'api/complaints'; $j = $r.Json
Check 'Preview: 1 update, 3 rejected (missing, closed, duplicate row)' ($r.Status -eq 200 -and $j.counts.update -eq 1 -and $j.counts.reject -eq 3) ($r.Body.Substring(0, [Math]::Min(300, $r.Body.Length)))
Check 'Preview saved nothing' ((Q "SELECT complaint_status FROM complaint WHERE complaint_pk_id=$C2") -eq '27')
$r = CallCsv $S['admin'] "complaint_no,password`r`nCMP$C2,secret`r`n" 'c.csv' 'csv-preview' 'api/complaints'; Check 'Import refuses a column it does not know -> 400' ($r.Status -eq 400)
$r = CallCsv $S['admin'] "complaint_no,work_progress`r`nCMP$C2,Under Observation`r`n" 'c.csv' 'csv-preview' 'api/complaints'; Check 'Preview: Under Observation without a date reuses the stored date, or is rejected when none is stored' ($r.Status -eq 200 -and $r.Json.counts.reject -eq $(if ($hasCol) { 0 } else { 1 }))
$r = CallCsv $S['emp'] $csv 'c.csv' 'csv-confirm' 'api/complaints'; Check 'Employee cannot import complaints -> 403' ($r.Status -eq 403)
$r = CallCsv $S['admin'] $csv 'c.csv' 'csv-confirm' 'api/complaints'; Check 'Confirm applies the update' ($r.Status -eq 200 -and $r.Json.counts.applied -eq 1 -and $r.Json.counts.failed -eq 0) ($r.Body.Substring(0, [Math]::Min(300, $r.Body.Length)))
Check 'Imported: progress 25 and comment stored' ((Q "SELECT CONCAT(complaint_status,'|',comments) FROM complaint WHERE complaint_pk_id=$C2") -match "^25\|.*$tag csv note")
if ($hasCol) { Check 'Imported expected date stored' ((Q "SELECT expected_date FROM complaint WHERE complaint_pk_id=$C2") -eq $due2) }
Check 'Import never created a complaint' ((QInt "SELECT COUNT(*) FROM complaint") -eq $before)
$r = CallCsv $S['admin'] "complaint_no,mark_solved`r`nCMP$C2,Yes`r`n" 'c.csv' 'csv-confirm' 'api/complaints'; Check 'Import mark_solved completes the complaint' ($r.Status -eq 200 -and (Q "SELECT status FROM complaint WHERE complaint_pk_id=$C2") -eq '3') (Err $r)
# Edit User: company and location (master lists), HOD name shown, bad ids refused
$lk = (Call $S['admin'] 'GET' 'api/user-admin/lookups').Json; Check 'User lookups list companies and locations' (@($lk.companies).Count -ge 1 -and @($lk.locations).Count -ge 1)
$eu = QInt "SELECT user_pk_id FROM user WHERE emp_code='$EmployeeCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1"
$ed = (Call $S['admin'] 'GET' "api/users/edit-data?id=$eu").Json; Check 'Edit data carries company_id, location_id and hod_name' ($ed.PSObject.Properties.Name -contains 'company_id' -and $ed.PSObject.Properties.Name -contains 'location_id' -and $ed.PSObject.Properties.Name -contains 'hod_name')
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'edit'; id = $eu; companyId = '99999' }; Check 'Edit with an unknown company -> 400' ($r.Status -eq 400) (Err $r)
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'edit'; id = $eu; locationId = 'x' }; Check 'Edit with a bad location -> 400' ($r.Status -eq 400) (Err $r)
$cid = [string]$lk.companies[0].id; $lid = [string]$lk.locations[0].id
$r = Call $S['admin'] 'POST' 'api/users' @{ action = 'edit'; id = $eu; companyId = $cid; locationId = $lid }; Check 'Edit with valid company and location -> 200' ($r.Status -eq 200) (Err $r)
Check 'Company and location stored' ((Q "SELECT CONCAT(company_fk_id,'|',location_fk_id) FROM user WHERE user_pk_id=$eu") -eq "$cid|$lid")
# Status e-mails (the test Tomcat is started with a mail settings file pointing at the fake SMTP sink)
if ($SmtpLog) {
    Start-Sleep -Seconds 4
    $log = if (Test-Path $SmtpLog) { Get-Content $SmtpLog -Raw } else { '' }
    Check 'SMTP sink received complaint mails (registered, engineer, work update, completed)' ($log -match "CMP$C2" -or ((QInt "SELECT COUNT(*) FROM notification_log WHERE ref='CMP$C2' AND status='sent'") -ge 4)) "log chars=$($log.Length)"
    Check 'notification_log has sent rows for the complaint' ((QInt "SELECT COUNT(*) FROM notification_log WHERE ref='CMP$C2' AND status='sent'") -ge 4) "rows=$(QInt "SELECT COUNT(*) FROM notification_log WHERE ref='CMP$C2'")"
    $r = (Call $S['admin'] 'GET' "api/complaints/$C2").Json; Check 'Complaint detail lists the e-mail updates' (@($r.notifications).Count -ge 4)
    Check 'Accommodation mails were sent for the earlier request steps' ((QInt "SELECT COUNT(*) FROM notification_log WHERE ref LIKE 'REQ%' AND status='sent'") -ge 3)
}

# =====================================================================================
S 'Round 6: Add asset, allotment CSV (template / export / upload), CSV removed from Complaints UI data'
$assetCode = 'QA-' + (Get-Date -Format 'MMddHHmmss')
$cat = [int](Q "SELECT MIN(asset_category_pk_id) FROM asset_category WHERE COALESCE(is_deleted,0)=0")
$ab = @{ action = 'add'; code = $assetCode; name = 'QA test asset'; description = 'added by the test'; unitType = 'Nos'; categoryId = "$cat" }
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'POST' 'api/registers/asset' $ab; Check "Add asset by $role -> 403" ($r.Status -eq 403) (Err $r) }
$r = Call $S['admin'] 'POST' 'api/registers/asset' $ab -NoCsrf; Check 'Add asset without CSRF header -> 403' ($r.Status -eq 403)
$assetsBefore = QInt "SELECT COUNT(*) FROM asset"
$x = $ab.Clone(); $x.categoryId = '99999'; $r = Call $S['admin'] 'POST' 'api/registers/asset' $x; Check 'Add asset: unknown category -> 400' ($r.Status -eq 400) (Err $r)
$x = $ab.Clone(); $x.name = ''; $r = Call $S['admin'] 'POST' 'api/registers/asset' $x; Check 'Add asset: missing name -> 400' ($r.Status -eq 400) (Err $r)
$x = $ab.Clone(); $x.code = "bad'code;"; $r = Call $S['admin'] 'POST' 'api/registers/asset' $x; Check 'Add asset: code with quote / semicolon -> 400' ($r.Status -eq 400) (Err $r)
Check 'Rejected Add asset requests created no row' ((QInt "SELECT COUNT(*) FROM asset") -eq $assetsBefore)
$r = Call $S['admin'] 'POST' 'api/registers/asset' $ab; Check 'Add asset happy path -> 200' ($r.Status -eq 200 -and $r.Json.id -gt 0) (Err $r)
$newAsset = [int]$r.Json.id
Check 'Stored: code, name, live flag and one category mapping' ((Q "SELECT CONCAT(asset_code,'|',asset_name,'|',asset_UnitType,'|',is_deleted) FROM asset WHERE asset_Pk_Id=$newAsset") -eq "$assetCode|QA test asset|Nos|0" -and (QInt "SELECT COUNT(*) FROM asset_category_map WHERE asset_fk_id='$newAsset' AND asset_category_fk_id='$cat'") -eq 1)
$r = Call $S['admin'] 'POST' 'api/registers/asset' $ab; Check 'Add asset: same code again -> 409' ($r.Status -eq 409) (Err $r)
$r = Call $S['admin'] 'GET' "api/registers/assets?q=$assetCode"; Check 'The new asset shows in Asset Details with its category' ($r.Status -eq 200 -and $r.Json.total -eq 1 -and $r.Json.rows[0].code -eq $assetCode -and $r.Json.rows[0].category)

# allotment CSV
foreach ($role in 'hod', 'emp', 'hd') { $r = Call $S[$role] 'GET' 'api/allotments/template'; Check "Allotment CSV template for $role -> 403" ($r.Status -eq 403) }
$r = Call $S['admin'] 'GET' 'api/allotments/template'; Check 'Allotment CSV template downloads with the three columns' ($r.Status -eq 200 -and $r.Body -match 'employee_code,flat_name,booking_date')
$r = Call $S['admin'] 'GET' 'api/allotments/export?view=current'; Check 'Allotment CSV export (current) downloads' ($r.Status -eq 200 -and $r.Body -match '^employee_code,employee_name,flat_name' -and $r.Body -match 'Current')
$curN = QInt "SELECT COUNT(*) FROM accommodation_allotment WHERE COALESCE(is_deleted,0)=0 AND COALESCE(is_allocated,0)=0"
Check 'Export (current) has one line per allotment in force' ((@($r.Body -split "`n" | Where-Object { $_.Trim() }).Count - 1) -eq [Math]::Min($curN, 50000)) "$curN"
$r = Call $S['admin'] 'GET' 'api/allotments/export?view=vacated'; Check 'Allotment CSV export (vacated) downloads' ($r.Status -eq 200 -and $r.Body -notmatch 'Current')
foreach ($role in 'hod', 'emp', 'hd') { $r = CallCsv $S[$role] "employee_code,flat_name,booking_date`r`n" 'a.csv' 'csv-preview' 'api/allotments'; Check "Allotment CSV preview for $role -> 403" ($r.Status -eq 403) }
$r = CallCsv $S['admin'] "x,y`r`n1,2`r`n" 'a.csv' 'csv-preview' 'api/allotments'; Check 'Allotment CSV with the wrong header -> 400' ($r.Status -eq 400) (Err $r)
$r = CallCsv $S['admin'] "employee_code,flat_name,booking_date`r`n" 'a.csv' 'csv-preview' 'api/allotments'; Check 'Allotment CSV without data rows -> 400' ($r.Status -eq 400) (Err $r)
$r = CallCsv $S['admin'] 'x' 'a.txt' 'csv-preview' 'api/allotments'; Check 'Allotment CSV: a non-.csv file -> 400' ($r.Status -eq 400) (Err $r)
$cand = Call $S['admin'] 'GET' 'api/allotments/candidates'
$plc = Call $S['admin'] 'GET' 'api/allotments/placements?pageSize=3'
$bad = "employee_code,flat_name,booking_date`r`nNOSUCHEMP1,NOSUCHFLAT,15/01/2026`r`n$EmployeeCode,NOSUCHFLAT,15/01/2026`r`nNOSUCHEMP1,NOSUCHFLAT,31/02/2026`r`n"
$allotsBefore = QInt "SELECT COUNT(*) FROM accommodation_allotment"
$r = CallCsv $S['admin'] $bad 'a.csv' 'csv-preview' 'api/allotments'
Check 'Preview reports row errors (unknown employee / flat, bad date) and writes nothing' ($r.Status -eq 200 -and $r.Json.ok -eq 0 -and $r.Json.failed -eq 3 -and (QInt "SELECT COUNT(*) FROM accommodation_allotment") -eq $allotsBefore) (Err $r)
$r = CallCsv $S['admin'] $bad 'a.csv' 'csv-confirm' 'api/allotments'
Check 'Confirm skips every bad row and writes nothing' ($r.Status -eq 200 -and $r.Json.ok -eq 0 -and (QInt "SELECT COUNT(*) FROM accommodation_allotment") -eq $allotsBefore) (Err $r)
if ($cand.Json.rows.Count -ge 1 -and $plc.Json.rows.Count -ge 2) {
    $ce = $cand.Json.rows[0].employeeCode; $fl = $plc.Json.rows[0].flat
    $csvOk = "employee_code,flat_name,booking_date`r`n$ce,$fl,16/11/2026`r`n$ce,$($plc.Json.rows[1].flat),16/11/2026`r`n"
    $r = CallCsv $S['admin'] $csvOk 'a.csv' 'csv-preview' 'api/allotments'
    Check 'Preview: a valid row is ready, the same employee twice is flagged, nothing is written' ($r.Status -eq 200 -and $r.Json.ok -eq 1 -and $r.Json.failed -eq 1 -and (QInt "SELECT COUNT(*) FROM accommodation_allotment") -eq $allotsBefore) (Err $r)
    $r = CallCsv $S['admin'] $csvOk 'a.csv' 'csv-confirm' 'api/allotments'
    Check 'Confirm books the vacant flat to the Final Approved request (same rules as Allot)' ($r.Status -eq 200 -and $r.Json.ok -eq 1 -and (QInt "SELECT COUNT(*) FROM accommodation_allotment a JOIN flat f ON f.flat_pk_id=a.flat_fk_id WHERE a.emp_code='$ce' AND f.flat_name='$fl' AND COALESCE(a.is_allocated,0)=0 AND COALESCE(a.is_deleted,0)=0") -eq 1) (Err $r)
    $r = CallCsv $S['admin'] $csvOk 'a.csv' 'csv-confirm' 'api/allotments'
    Check 'Uploading the same file again books nothing (no Final Approved request left / flat taken)' ($r.Status -eq 200 -and $r.Json.ok -eq 0) (Err $r)
} else { Check 'Allotment CSV positive path skipped (no candidate or no vacant flat in the test copy)' $true }
$r = Call $S['admin'] 'GET' 'api/complaints/template'; Check 'Complaints CSV endpoints are still served (only the buttons moved)' ($r.Status -eq 200)
# =====================================================================================
S 'Helpdesk lookup search'
$r = (Call $S['emp'] 'GET' "api/search?q=REQ$A").Json; Check 'Employee finds own REQ by number' (@($r.requests | Where-Object { $_.id -eq $A }).Count -eq 1)
$r = (Call $S['emp'] 'GET' "api/search?q=REQ$otherAccom").Json; Check "Employee search does not reveal REQ$otherAccom" (@($r.requests | Where-Object { $_.id -eq $otherAccom }).Count -eq 0)
$r = (Call $S['hd'] 'GET' "api/search?q=CMP$C").Json; Check 'Helpdesk finds complaint in mapped category' (@($r.requests | Where-Object { $_.id -eq $C }).Count -eq 1)
$r = (Call $S['admin'] 'GET' 'api/search?q=10002089').Json; Check 'Admin finds employee by code' (@($r.employees | Where-Object { $_.employeeCode -eq '10002089' }).Count -ge 1)

DashChecks 'after:'

# =====================================================================================
S 'Logout'
$r = Call $S['emp'] 'GET' 'logout'; $r = Call $S['emp'] 'GET' 'api/dashboard'; Check 'After logout the API returns 401' ($r.Status -eq 401)

# =====================================================================================
$pass = @($Results | Where-Object Ok).Count; $fail = @($Results | Where-Object { -not $_.Ok }).Count
Write-Host "`nRESULT: $pass passed, $fail failed" -ForegroundColor $(if ($fail) { 'Red' } else { 'Green' })
$out = Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) ("results-" + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.md')
$md = @("# API test results", "", "Target: $BaseUrl (database $Database) - $(Get-Date -Format 'yyyy-MM-dd HH:mm')", "", "**$pass passed, $fail failed**", "",
    "Records created on the disposable copy: REQ$A, REQ$B (booked/vacated), SFTREQ$S1, SFTREQ$S2, CMP$C, news $N, engineer $E", "")
foreach ($g in ($Results | Group-Object Section)) {
    $md += "## $($g.Name)"; $md += ''; $md += '| Result | Check | Detail |'; $md += '|---|---|---|'
    foreach ($x in $g.Group) { $md += "| $(if ($x.Ok) { 'PASS' } else { '**FAIL**' }) | $($x.Check.Replace('|', '/')) | $($x.Detail.Replace('|', '/').Replace("`n", ' ')) |" }
    $md += ''
}
$md | Out-File -Encoding utf8 $out
Write-Host "Report: $out"
if ($fail) { exit 1 }
