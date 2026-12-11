param([Parameter(Mandatory)][string]$Csv, [Parameter(Mandatory)][string]$Out, [string]$SubName = 'Apartments A1-F2')
# Builds one SQL transaction that replaces the colony structure / allotments / assets with the 3 Excel sheets (CSV exports).
# Keeps: accommodation master, old sub_accommodation masters, requests, complaints. Writes SQL only; run it yourself on the DB.
$ErrorActionPreference = 'Stop'
function Q([string]$s){ if($null -eq $s -or $s.Trim() -eq ''){ return 'NULL' }; $s=($s -replace '[^\x20-\x7E]','').Trim() -replace '\s+',' '; "'" + ($s -replace "\\","\\\\" -replace "'","''") + "'" }
function Flat([string]$s){ ($s -replace '\s','').ToUpper() }
function Dt([string]$s){
  $s=$s.Trim(); if(-not $s){ return $null }
  if($s -match '^\d{5}$'){ return [DateTime]::FromOADate([double]$s).ToString('dd/MM/yyyy') }
  if($s -match '^(\d{1,2})[./](\d{1,2})[./](\d{4})$'){ return ('{0:00}/{1:00}/{2}' -f [int]$Matches[1],[int]$Matches[2],$Matches[3]) }
  if($s -match '^(\d{1,2})[./](\d{1,2})[./](\d{2})$'){ return ('{0:00}/{1:00}/20{2}' -f [int]$Matches[1],[int]$Matches[2],$Matches[3]) }
  $script:badDates += $s; return $null
}
$script:badDates=@(); $log=@()
$q=Import-Csv "$Csv\1_Quarters_Import_Template__Structure.csv" | ?{ $_.Tower.Trim() }
$a=Import-Csv "$Csv\2_Accommodation_Import_Template__Accommodation.csv" | ?{ $_.'Flat Name'.Trim() }
$s=Import-Csv "$Csv\3_Assets_Import_Template__Assets.csv" | ?{ $_.'Asset Name'.Trim() }
$o=New-Object Text.StringBuilder
function L($t){ [void]$o.AppendLine($t) }
L 'SET NAMES latin1; START TRANSACTION;'
foreach($t in 'flat_asset_map','asset_category_map','asset','accommodation_allotment','floor_flat_map','tower_floor_map','sub_acco_tower_map','flat','floor','tower'){ L "DELETE FROM $t;" }
L "DELETE FROM acco_sub_acco_map WHERE sub_accommodation_fk_id IN (SELECT CAST(sub_accommodation_pk_id AS CHAR) FROM sub_accommodation WHERE sub_accommodation_name = $(Q $SubName)); DELETE FROM sub_accommodation WHERE sub_accommodation_name = $(Q $SubName);"
L "INSERT INTO sub_accommodation (description, sub_accommodation_name, is_deleted) VALUES ($(Q $SubName), $(Q $SubName), 0); SET @sub = LAST_INSERT_ID();"
L "INSERT INTO acco_sub_acco_map (accommodation_fk_id, sub_accommodation_fk_id) VALUES ('1', CAST(@sub AS CHAR));"
$occ=@{}; foreach($r in $a){ $k=Flat $r.'Flat Name'; if(-not $occ[$k]){ $occ[$k]=@() }; $occ[$k]+=$r }
$towers=$q | Group Tower | %{ $_.Name.Trim() }
$ti=0; foreach($t in $towers){ $ti++
  L "INSERT INTO tower (description, isDeleted, tower_name) VALUES ($(Q $t), 0, $(Q $t)); SET @t$ti = LAST_INSERT_ID();"
  L "INSERT INTO sub_acco_tower_map (sub_accommodation_fk_id, tower_fk_id) VALUES (CAST(@sub AS CHAR), CAST(@t$ti AS CHAR));" }
$tix=@{}; $i=0; foreach($t in $towers){ $i++; $tix[$t]=$i }
$fi=0; $fkey=@{}
foreach($g in $q | Group { $_.Tower.Trim() + '|' + $_.Floor.Trim() }){
  $fi++; $fkey[$g.Name]=$fi; $tw,$fl=$g.Name -split '\|'
  L "INSERT INTO floor (description, floor_name, isDeleted) VALUES ($(Q "$tw-$fl"), $(Q "$tw-$fl"), 0); SET @f$fi = LAST_INSERT_ID();"
  L "INSERT INTO tower_floor_map (floor_fk_id, tower_fk_id) VALUES (CAST(@f$fi AS CHAR), CAST(@t$($tix[$tw]) AS CHAR));" }
$n=0; $flatVar=@{}; $seen=@{}; $allot=0; $skipped=0; $blocked=0
foreach($r in $q){
  $name=Flat $r.'Flat Name'; if($seen[$name]){ $log+="duplicate flat in Quarters sheet skipped: $name"; continue }; $seen[$name]=1
  $n++; $flatVar[$name]=$n; $rows=@($occ[$name]); $emp=@(); $note=''; $booked=0; $type=''
  foreach($x in $rows){
    $code=$x.'Employee Code'.Trim(); $st=$x.Status.Trim(); $nm=$x.'Employee Name'.Trim(); if(-not $type){ $type=$x.'Sub Accommodation'.Trim() }
    if($code -match '^\d{6,10}$'){ $emp+=$x }
    elseif(($st + $nm) -ne '' -and $st -notmatch '^vacant' -and $nm -notmatch '^vacant'){ $booked=1; $note = $(if($st){$st}else{$nm}) }
  }
  if($emp | ?{ -not $_.'Vacant Date'.Trim() }){ $booked=1 }
  if($booked -and -not ($emp | ?{ -not $_.'Vacant Date'.Trim() })){ $blocked++ }
  $desc = ($type, $note | ?{ $_ } ) -join ' - '; if(-not $desc){ $desc=$SubName }
  L "INSERT INTO flat (description, flat_name, isDeleted, rent, buildup_area, isBooked, year_costruction, incharge_civil) VALUES ($(Q $desc), $(Q $name), 0, $(Q $r.Rent), $(Q $r.'Built-up Area'), $booked, $(Q $r.'Year of Construction'), $(Q $r.'Civil In-charge')); SET @fl$n = LAST_INSERT_ID();"
  $fk=$fkey[$r.Tower.Trim()+'|'+$r.Floor.Trim()]
  L "INSERT INTO floor_flat_map (flat_fk_id, floor_fk_id) VALUES (CAST(@fl$n AS CHAR), CAST(@f$fk AS CHAR));"
  foreach($x in $emp){
    $bd=Dt $x.'Booking Date'; $vd=Dt $x.'Vacant Date'; $rel = $(if($x.'Vacant Date'.Trim()){1}else{0}); $allot++
    L "INSERT INTO accommodation_allotment (booked_by, booking_date, flat_fk_id, user_fk_id, accommodation_fk_id, floo_fk_id, is_deleted, sub_accommodation_fk_id, tower_fk_id, emp_code, is_allocated, vacant_date) VALUES (NULL, $(Q $bd), @fl$n, NULL, 1, @f$fk, 0, @sub, @t$($tix[$r.Tower.Trim()]), $(Q $x.'Employee Code'), $rel, $(Q $vd));"
  } }
foreach($x in $a){ if(-not $seen[(Flat $x.'Flat Name')]){ $log+="allotment row for unknown flat skipped: $($x.'Flat Name')" } }
$ai=0; $codes=@{}
foreach($r in $s){
  $ai++; $code=$r.'Asset Code'.Trim(); if(-not $code){ $code='AST-{0:000}' -f $ai }
  $unit=$r.'Unit Type'.Trim(); if(-not $unit){ $unit='Nos' }
  L "INSERT INTO asset (description, asset_name, asset_code, is_deleted, asset_UnitType) VALUES ($(Q $r.Description), $(Q $r.'Asset Name'), $(Q $code), 0, $(Q $unit)); SET @a$ai = LAST_INSERT_ID();"
  $fl=Flat $r.'Flat Name'; $qty=0; foreach($p in ($r.Quantity -split '\+')){ if($p.Trim() -match '^\d+$'){ $qty+=[int]$p } }
  if($fl -and $flatVar[$fl] -and $qty -gt 0){ L "INSERT INTO flat_asset_map (asset_fk_id, flat_fk_id, asset_cat_fk_id, asset_quantity) VALUES (CAST(@a$ai AS CHAR), CAST(@fl$($flatVar[$fl]) AS CHAR), NULL, $qty);" } }
L 'COMMIT;'
[IO.File]::WriteAllText($Out,$o.ToString(),(New-Object Text.UTF8Encoding($false)))
"flats=$n allotments=$allot blocked-flats(no allotment)=$blocked assets=$ai"; "unparseable dates: " + ($script:badDates -join ' | '); $log


