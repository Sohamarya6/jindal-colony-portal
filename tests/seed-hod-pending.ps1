<#
.SYNOPSIS
    Test-copy setup for tests\browser-check.ps1: makes sure HOD -HodCode has at least one Pending By HOD request in
    its team, so the browser check can verify the HOD's Action dropdown. The Super Admin raises the request through
    the portal API (action submit-for) for a team member without an open request. Refuses non-test databases.
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseUrl,
    [Parameter(Mandatory = $true)][string]$PasswordFile,
    [Parameter(Mandatory = $true)][string]$DbHelper,
    [string]$Database = 'cmpdb_anguldb_test',
    [string]$AdminCode = '3000', [string]$HodCode = '10002055'
)
$ErrorActionPreference = 'Stop'
if ($Database -notmatch '_test$') { throw "Refusing to seed '$Database' (must end in _test)." }
. $DbHelper
Add-Type -AssemblyName System.Net.Http
$key = @(Sql "SELECT user_id FROM user WHERE emp_code='$HodCode' AND is_deleted=0 ORDER BY user_pk_id DESC LIMIT 1" $Database -Raw)[0]
$member = @(Sql "SELECT u.emp_code FROM user u WHERE u.is_deleted=0 AND u.hod_emailId='$key' AND u.emp_code<>'$HodCode' AND NOT EXISTS (SELECT 1 FROM accom_request a WHERE a.emp_code=u.emp_code AND a.isDeleted=0 AND a.status IN (1,2,5,8,10)) ORDER BY u.emp_code LIMIT 1" $Database -Raw)[0]
if (-not $member) { throw 'No team member without an open request.' }
$h = New-Object System.Net.Http.HttpClientHandler; $h.AllowAutoRedirect = $false; $h.CookieContainer = New-Object System.Net.CookieContainer
$c = New-Object System.Net.Http.HttpClient($h)
$null = $c.GetAsync("$BaseUrl/login.jsp").Result
$login = New-Object 'System.Collections.Generic.Dictionary[string,string]'; $login['empCode'] = $AdminCode; $login['password'] = (Get-Content -LiteralPath $PasswordFile -Raw).Trim()
$null = $c.PostAsync("$BaseUrl/login", (New-Object System.Net.Http.FormUrlEncodedContent($login))).Result
$form = New-Object 'System.Collections.Generic.Dictionary[string,string]'
foreach ($kv in @{ action = 'submit-for'; employeeCode = $member; reason = 'Browser-check seed (test copy)'; currentAddress = 'Test'; permanentAddress = 'Test'; maritalStatus = 'Married' }.GetEnumerator()) { $form[$kv.Key] = $kv.Value }
$msg = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$BaseUrl/api/accommodation-requests")
$msg.Headers.Add('X-Portal-Request', '1'); $msg.Content = New-Object System.Net.Http.FormUrlEncodedContent($form)
$res = $c.SendAsync($msg).Result
Write-Host "Seeded Pending By HOD request for team member $member of HOD ${HodCode}: HTTP $([int]$res.StatusCode) $($res.Content.ReadAsStringAsync().Result)"
if ([int]$res.StatusCode -ne 200) { exit 1 }
