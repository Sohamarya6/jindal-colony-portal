<#
.SYNOPSIS  Field-by-field audit of "Manage Accommodation" (quarter) edit on the TEST copy, with the expected result of each field.
.DESCRIPTION Tries every column of the flat table and the hierarchy (tower, floor) through POST /api/registers/flat as Super Admin and compares the
 database before and after. Expected: description, rent, built-up area, year, civil in-charge, construction done, last painted date and photo SAVE (HTTP 200);
 quarter name, tower, floor and the booked flag are READ-ONLY (HTTP 400 naming the field, database unchanged). Restores every value. Exit code 1 on any mismatch.
 Refuses to run unless -Database ends in _test.
#>
param([Parameter(Mandatory = $true)][string]$BaseUrl, [Parameter(Mandatory = $true)][string]$PasswordFile, [Parameter(Mandatory = $true)][string]$DbHelper, [string]$Database = 'cmpdb_anguldb_test', [string]$AdminCode = '3000')
$ErrorActionPreference = 'Stop'
if ($Database -notmatch '_test$') { throw 'Refusing to run against a non-test database.' }
. $DbHelper
Add-Type -AssemblyName System.Net.Http
$pw = (Get-Content $PasswordFile -Raw).Trim()
$h = New-Object System.Net.Http.HttpClientHandler; $h.AllowAutoRedirect = $false; $h.CookieContainer = New-Object System.Net.CookieContainer
$c = New-Object System.Net.Http.HttpClient($h); $null = $c.GetAsync("$BaseUrl/login.jsp").Result
$d = New-Object 'System.Collections.Generic.Dictionary[string,string]'; $d['empCode'] = $AdminCode; $d['password'] = $pw
$null = $c.PostAsync("$BaseUrl/login", (New-Object System.Net.Http.FormUrlEncodedContent($d))).Result
function Post($fields, $photo) {
    $m = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$BaseUrl/api/registers/flat"); $m.Headers.Add('X-Portal-Request', '1'); $m.Headers.Add('Accept', 'application/json')
    if ($photo) { $mp = New-Object System.Net.Http.MultipartFormDataContent; foreach ($k in $fields.Keys) { $mp.Add((New-Object System.Net.Http.StringContent([string]$fields[$k])), [string]$k) }
        $bc = New-Object System.Net.Http.ByteArrayContent(, $photo); $bc.Headers.ContentType = [System.Net.Http.Headers.MediaTypeHeaderValue]::Parse('image/png'); $mp.Add($bc, 'photo', 'audit.png'); $m.Content = $mp }
    else { $dict = New-Object 'System.Collections.Generic.Dictionary[string,string]'; foreach ($k in $fields.Keys) { $dict[$k] = [string]$fields[$k] }; $m.Content = New-Object System.Net.Http.FormUrlEncodedContent($dict) }
    $r = $c.SendAsync($m).Result; $b = $r.Content.ReadAsStringAsync().Result; $msg = ''
    try { $j = $b | ConvertFrom-Json; if ($j.error) { $msg = $j.error } elseif ($j.success) { $msg = 'success' } } catch { $msg = $b.Substring(0, [Math]::Min(80, $b.Length)) }
    return [pscustomobject]@{ Status = [int]$r.StatusCode; Msg = $msg } }
function Q($sql) { $r = @(Sql $sql $Database -Raw); if ($r.Count) { return [string]$r[0] } return '' }
$flat = [int](Q "SELECT MIN(f.flat_pk_id) FROM flat f JOIN floor_flat_map m ON m.flat_fk_id=CAST(f.flat_pk_id AS CHAR) WHERE f.isDeleted=0 AND f.rent<>'' AND f.buildup_area<>''")
$rowSql = "SELECT CONCAT_WS('|',COALESCE(flat_name,''),COALESCE(description,''),COALESCE(rent,''),COALESCE(buildup_area,''),COALESCE(year_costruction,''),COALESCE(incharge_civil,''),COALESCE(costruction_done,''),COALESCE(isBooked,''),COALESCE(flat_image_path,''),COALESCE(flat_file_name,''),COALESCE(last_painted_date,'')) FROM flat WHERE flat_pk_id=$flat"
$orig = Q $rowSql
$floorSql = "SELECT CONCAT(COALESCE((SELECT floor_fk_id FROM floor_flat_map WHERE flat_fk_id=CAST($flat AS CHAR) ORDER BY floor_flat_map_pk_id LIMIT 1),''),'/',(SELECT COUNT(*) FROM floor_flat_map WHERE flat_fk_id=CAST($flat AS CHAR)))"
$towerSql = "SELECT GROUP_CONCAT(CONCAT(tower_fk_id,'-',floor_fk_id) ORDER BY tower_floor_map_pk_id) FROM tower_floor_map"
$png = [Convert]::FromBase64String('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==')
$base = @{ id = $flat; description = (Q "SELECT COALESCE(description,'') FROM flat WHERE flat_pk_id=$flat"); rent = (Q "SELECT COALESCE(rent,'') FROM flat WHERE flat_pk_id=$flat"); builtUpArea = (Q "SELECT COALESCE(buildup_area,'') FROM flat WHERE flat_pk_id=$flat"); yearOfConstruction = (Q "SELECT COALESCE(year_costruction,'') FROM flat WHERE flat_pk_id=$flat"); civilIncharge = (Q "SELECT COALESCE(incharge_civil,'') FROM flat WHERE flat_pk_id=$flat") }
function With($k, $v) { $x = $base.Clone(); $x[$k] = $v; return $x }
$rows = @()
function Edit-Field($label, $screen, $expect, $params, $sqlExpr, $newValue, $photoBytes) {
    $before = Q $sqlExpr; $r = Post $params $photoBytes; $after = Q $sqlExpr
    $saved = if ($newValue -is [regex]) { $after -match $newValue } else { $after -eq [string]$newValue }
    $ok = if ($expect -eq 'saves') { ($r.Status -eq 200 -and $saved) } else { ($r.Status -eq 400 -and $r.Msg -match "'$([regex]::Escape($label))'" -and $after -eq $before) }
    $script:rows += [pscustomobject]@{ Field = $label; InScreen = $screen; Expected = $expect; Status = $r.Status; Message = $(if ($r.Msg.Length -gt 60) { $r.Msg.Substring(0, 60) + '...' } else { $r.Msg }); Saved = $saved; Match = $ok } }
Edit-Field 'description' 'yes' 'saves' (With 'description' 'AUDIT description') "SELECT COALESCE(description,'') FROM flat WHERE flat_pk_id=$flat" 'AUDIT description'
Edit-Field 'rent' 'yes' 'saves' (With 'rent' '1234.50') "SELECT COALESCE(rent,'') FROM flat WHERE flat_pk_id=$flat" '1234.50'
Edit-Field 'builtUpArea' 'yes' 'saves' (With 'builtUpArea' '777.5') "SELECT COALESCE(buildup_area,'') FROM flat WHERE flat_pk_id=$flat" '777.5'
Edit-Field 'yearOfConstruction' 'yes' 'saves' (With 'yearOfConstruction' '2011') "SELECT COALESCE(year_costruction,'') FROM flat WHERE flat_pk_id=$flat" '2011'
Edit-Field 'civilIncharge' 'yes' 'saves' (With 'civilIncharge' 'AUDIT Civil') "SELECT COALESCE(incharge_civil,'') FROM flat WHERE flat_pk_id=$flat" 'AUDIT Civil'
Edit-Field 'constructionDone' 'yes' 'saves' (With 'constructionDone' 'AUDIT done') "SELECT COALESCE(costruction_done,'') FROM flat WHERE flat_pk_id=$flat" 'AUDIT done'
Edit-Field 'lastPainted' 'yes' 'saves' (With 'lastPainted' '2026-01-01') "SELECT COALESCE(last_painted_date,'') FROM flat WHERE flat_pk_id=$flat" '2026-01-01 00:00:00'
Edit-Field 'photo' 'yes' 'saves' $base.Clone() "SELECT COALESCE(flat_image_path,'') FROM flat WHERE flat_pk_id=$flat" ([regex]"^\d{6}/flat-$flat-\d+\.png$") $png
Edit-Field 'name' 'no' 'rejected' (With 'name' 'AUDIT-NAME') "SELECT COALESCE(flat_name,'') FROM flat WHERE flat_pk_id=$flat" 'AUDIT-NAME'
Edit-Field 'flatName' 'no' 'rejected' (With 'flatName' 'AUDIT-NAME') "SELECT COALESCE(flat_name,'') FROM flat WHERE flat_pk_id=$flat" 'AUDIT-NAME'
Edit-Field 'towerId' 'no' 'rejected' (With 'towerId' '1') $towerSql '1'
Edit-Field 'floorId' 'no' 'rejected' (With 'floorId' '1') $floorSql '1'
$nb = if ((Q "SELECT COALESCE(isBooked,0) FROM flat WHERE flat_pk_id=$flat") -eq '1') { '0' } else { '1' }
Edit-Field 'isBooked' 'no' 'rejected' (With 'isBooked' $nb) "SELECT COALESCE(isBooked,'') FROM flat WHERE flat_pk_id=$flat" $nb
$v = @((Post (With 'rent' 'abc')), (Post (With 'builtUpArea' '-5')), (Post (With 'yearOfConstruction' '20x4')), (Post (With 'lastPainted' '2999-01-01')), (Post (With 'lastPainted' 'abc')), (Post (With 'description' ('x' * 300))))
$p = $orig -split '\|'; $null = Sql "UPDATE flat SET flat_name=NULLIF('$($p[0].Replace("'","''"))',''), description=NULLIF('$($p[1].Replace("'","''"))',''), rent=NULLIF('$($p[2])',''), buildup_area=NULLIF('$($p[3])',''), year_costruction=NULLIF('$($p[4])',''), incharge_civil=NULLIF('$($p[5].Replace("'","''"))',''), costruction_done=NULLIF('$($p[6].Replace("'","''"))',''), isBooked=NULLIF('$($p[7])',''), flat_image_path=NULLIF('$($p[8])',''), flat_file_name=NULLIF('$($p[9].Replace("'","''"))',''), last_painted_date=NULLIF('$($p[10])','') WHERE flat_pk_id=$flat" $Database
$restored = (Q $rowSql) -eq $orig
"Flat used: $flat ($(Q "SELECT flat_name FROM flat WHERE flat_pk_id=$flat")) on $Database; restored: $restored"
$rows | Format-Table Field, InScreen, Expected, Status, Message, Saved, Match -AutoSize | Out-String -Width 240
"Validation answers: rent 'abc' -> $($v[0].Status) '$($v[0].Msg)'; area '-5' -> $($v[1].Status) '$($v[1].Msg)'; year '20x4' -> $($v[2].Status) '$($v[2].Msg)'; last painted future -> $($v[3].Status) '$($v[3].Msg)'; last painted 'abc' -> $($v[4].Status) '$($v[4].Msg)'; description 300 chars -> $($v[5].Status) '$($v[5].Msg)'"
$bad = @($rows | Where-Object { -not $_.Match }).Count
"AUDIT RESULT: $(($rows | Where-Object Match).Count) of $($rows.Count) fields behave as expected; restored=$restored"
if ($bad -or -not $restored) { exit 1 }
