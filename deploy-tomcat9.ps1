<#
.SYNOPSIS
    Build and deploy the Jindal Colony Portal WAR to Apache Tomcat 9 on Windows.

.DESCRIPTION
    1. Checks Java 11 and write access to Tomcat's webapps folder (run elevated for Program Files).
    2. Runs "mvn -B clean package" (skip with -SkipBuild).
    3. Backs up the currently deployed jindal-portal.war and exploded folder to backups\deploy-<timestamp>\.
    4. Stops Tomcat (Windows service Tomcat9* if one exists for this CATALINA_BASE, otherwise bin\shutdown.bat)
       and waits until the HTTP port is free.
    5. Deletes ONLY webapps\jindal-portal.war, webapps\jindal-portal\ and work\Catalina\localhost\jindal-portal\.
    6. Copies target\jindal-portal.war and verifies the SHA-256 of the deployed copy.
    7. Starts Tomcat, waits for http://localhost:<Port>/jindal-portal/login.jsp to return 200,
       and reports SEVERE / Exception lines written to the newest catalina.*.log and localhost.*.log.

    Database credentials are never read or printed by this script. Before replacing the WAR it copies the
    MySQL driver into <CATALINA_HOME>\lib and, when .secrets\jindal-portal.xml exists, installs it as
    <CATALINA_BASE>\conf\Catalina\localhost\jindal-portal.xml (the JNDI pool jdbc/portal) readable only by
    Administrators, SYSTEM and the Tomcat account.

.PARAMETER CatalinaHome  Tomcat 9 installation folder (bin\, lib\).
.PARAMETER CatalinaBase  Instance folder (conf\, webapps\, logs\, work\). Defaults to CatalinaHome.
.PARAMETER Port          HTTP connector port of that instance (used for the health check).
.PARAMETER JavaHome      JDK 11 used for Maven and Tomcat. Defaults to $env:JAVA_HOME.
.PARAMETER SkipBuild     Deploy the existing target\jindal-portal.war without rebuilding.
.PARAMETER WhatIf        Show what would happen without changing anything.

.EXAMPLE
    # Real Tomcat (Administrator PowerShell, because it lives under Program Files):
    powershell -ExecutionPolicy Bypass -File .\deploy-tomcat9.ps1

.EXAMPLE
    # Separate test instance on port 8090 (no elevation needed):
    .\deploy-tomcat9.ps1 -CatalinaBase .\.tools\tomcat-test-base -Port 8090 -SkipBuild
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [string]$CatalinaHome = 'C:\Program Files\apache-tomcat-9.0.123',
    [string]$CatalinaBase = '',
    [int]$Port = 8080,
    [string]$JavaHome = $env:JAVA_HOME,
    [switch]$SkipBuild,
    [int]$StartTimeoutSeconds = 120
)

$ErrorActionPreference = 'Stop'
$AppName = 'jindal-portal'
$ProjectDir = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $CatalinaBase) { $CatalinaBase = $CatalinaHome }
$CatalinaHome = (Resolve-Path -LiteralPath $CatalinaHome).Path
$CatalinaBase = (Resolve-Path -LiteralPath $CatalinaBase).Path
$Webapps = Join-Path $CatalinaBase 'webapps'
$WorkDir = Join-Path $CatalinaBase "work\Catalina\localhost\$AppName"
$DeployedWar = Join-Path $Webapps "$AppName.war"
$DeployedDir = Join-Path $Webapps $AppName
$BuiltWar = Join-Path $ProjectDir "target\$AppName.war"
$Stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$BackupDir = Join-Path $ProjectDir "backups\deploy-$Stamp"
$HealthUrl = "http://localhost:$Port/$AppName/login.jsp"

function Step([string]$text) { Write-Host "==> $text" -ForegroundColor Cyan }
function Fail([string]$text) { Write-Host "ERROR: $text" -ForegroundColor Red; exit 1 }

function Test-PortListening([int]$p) {
    return [bool](Get-NetTCPConnection -State Listen -LocalPort $p -ErrorAction SilentlyContinue)
}

function Get-TomcatService {
    Get-CimInstance Win32_Service -Filter "Name like 'Tomcat9%'" -ErrorAction SilentlyContinue |
        Where-Object { $_.PathName -like "*$CatalinaHome*" -or $_.PathName -like "*$CatalinaBase*" } |
        Select-Object -First 1
}

function Set-TomcatEnvironment {
    $env:JAVA_HOME = $JavaHome
    $env:JRE_HOME = ''
    $env:CATALINA_HOME = $CatalinaHome
    $env:CATALINA_BASE = $CatalinaBase
}

# ----------------------------------------------------------------- checks
Step "Project:        $ProjectDir"
Step "CATALINA_HOME:  $CatalinaHome"
Step "CATALINA_BASE:  $CatalinaBase"
Step "Port:           $Port"
if (-not (Test-Path -LiteralPath (Join-Path $CatalinaHome 'bin\catalina.bat'))) { Fail "Not a Tomcat installation: $CatalinaHome" }
if (-not (Test-Path -LiteralPath $Webapps)) { Fail "webapps folder not found: $Webapps" }
$versionLine = (& cmd /c "`"$CatalinaHome\bin\version.bat`"" 2>$null | Select-String 'Server version') -join ''
if ($versionLine -and $versionLine -notmatch 'Tomcat/9\.') { Fail "This script targets Tomcat 9 ($versionLine)" }
if (-not $JavaHome -or -not (Test-Path -LiteralPath (Join-Path $JavaHome 'bin\java.exe'))) { Fail "JAVA_HOME is not a JDK: '$JavaHome'" }
$javaVersion = (& cmd /c "`"$JavaHome\bin\java.exe`" -version 2>&1") -join ' '
if ($javaVersion -notmatch 'version "11\.') { Fail "Java 11 is required; found: $javaVersion" }
Step "Java:           $JavaHome (Java 11)"

$probe = Join-Path $Webapps ".deploy-probe-$Stamp"
try { [IO.File]::WriteAllText($probe, 'probe'); Remove-Item -LiteralPath $probe -Force }
catch { Fail "No write access to $Webapps. Run this script from an Administrator PowerShell." }

# The WAR has no DB credentials and no MySQL driver: Tomcat provides the pooled connection (JNDI jdbc/portal).
$DriverJar = 'mysql-connector-j-8.0.33.jar'
$DriverSrc = Join-Path $env:USERPROFILE ".m2\repository\com\mysql\mysql-connector-j\8.0.33\$DriverJar"
$DriverDst = Join-Path $CatalinaHome "lib\$DriverJar"
$ContextSrc = Join-Path $ProjectDir ".secrets\$AppName.xml"
$ContextDst = Join-Path $CatalinaBase "conf\Catalina\localhost\$AppName.xml"
if (-not (Test-Path -LiteralPath $DriverDst) -and -not (Test-Path -LiteralPath $DriverSrc)) { Fail "MySQL driver not found: $DriverSrc (run 'mvn package' once to download it)." }
if (-not (Test-Path -LiteralPath $ContextDst) -and -not (Test-Path -LiteralPath $ContextSrc)) {
    Fail "No DB pool config. Copy deploy\jindal-portal.context.xml.example to $ContextSrc and fill in the limited DB user's password."
}

# ----------------------------------------------------------------- build
if (-not $SkipBuild) {
    Step 'Building: mvn -B clean package'
    if ($PSCmdlet.ShouldProcess($ProjectDir, 'mvn clean package')) {
        $env:JAVA_HOME = $JavaHome
        Push-Location $ProjectDir
        try { & mvn -B clean package; if ($LASTEXITCODE -ne 0) { Fail "Maven build failed (exit $LASTEXITCODE)." } }
        finally { Pop-Location }
    }
}
if (-not (Test-Path -LiteralPath $BuiltWar)) { Fail "Built WAR not found: $BuiltWar" }
$builtHash = (Get-FileHash -LiteralPath $BuiltWar -Algorithm SHA256).Hash
Step "Built WAR SHA-256: $builtHash"

# ----------------------------------------------------------------- backup
Step "Backing up current deployment to $BackupDir"
if ($PSCmdlet.ShouldProcess($BackupDir, 'Back up deployed WAR and exploded app')) {
    New-Item -ItemType Directory -Force -Path $BackupDir | Out-Null
    if (Test-Path -LiteralPath $DeployedWar) { Copy-Item -LiteralPath $DeployedWar -Destination $BackupDir }
    if (Test-Path -LiteralPath $DeployedDir) { Copy-Item -LiteralPath $DeployedDir -Destination (Join-Path $BackupDir $AppName) -Recurse }
    if (-not (Get-ChildItem -LiteralPath $BackupDir -Force)) { 'No previous deployment existed.' | Out-File -Encoding utf8 (Join-Path $BackupDir 'EMPTY.txt') }
}

# ----------------------------------------------------------------- stop
if (-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw "Not running as Administrator: right-click PowerShell > Run as administrator, then re-run."
}
$service = Get-TomcatService
Step 'Stopping Tomcat'
if ($PSCmdlet.ShouldProcess($CatalinaBase, 'Stop Tomcat')) {
    if ($service) {
        Step "Windows service: $($service.Name)"
        if ((Get-Service -Name $service.Name).Status -ne 'Stopped') { Stop-Service -Name $service.Name -Force }
    } elseif (Test-PortListening $Port) {
        Set-TomcatEnvironment
        # -PassThru + WaitForExit: Windows PowerShell's "Start-Process -Wait" can hang on batch files.
        $stopper = Start-Process -FilePath (Join-Path $CatalinaHome 'bin\shutdown.bat') -WorkingDirectory (Join-Path $CatalinaHome 'bin') -WindowStyle Hidden -PassThru
        $null = $stopper.WaitForExit(60000)
    } else {
        Write-Host '    Tomcat is not running.'
    }
    $deadline = (Get-Date).AddSeconds(60)
    while ((Test-PortListening $Port) -and (Get-Date) -lt $deadline) { Start-Sleep -Seconds 2 }
    if (Test-PortListening $Port) { Fail "Port $Port is still in use 60 s after the stop request. Stop Tomcat manually, then re-run." }
}

# ----------------------------------------------------------------- DB pool
if ($PSCmdlet.ShouldProcess($CatalinaBase, 'Install MySQL driver and DB pool context')) {
    if (-not (Test-Path -LiteralPath $DriverDst)) { Step "Copying MySQL driver to $DriverDst"; Copy-Item -LiteralPath $DriverSrc -Destination $DriverDst }
    if (Test-Path -LiteralPath $ContextSrc) {
        Step "Installing DB pool context: $ContextDst"
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $ContextDst) | Out-Null
        Copy-Item -LiteralPath $ContextSrc -Destination $ContextDst -Force
        # Holds the DB password: readable only by Administrators, SYSTEM and the account Tomcat runs as.
        $tomcatAccount = if ($service) {
            switch -Regex ($service.StartName) { 'LocalService' { '*S-1-5-19' } 'NetworkService' { '*S-1-5-20' } 'LocalSystem' { '*S-1-5-18' } default { $service.StartName } }
        } else { "$env:USERDOMAIN\$env:USERNAME" }
        & icacls $ContextDst /inheritance:r /grant:r '*S-1-5-32-544:F' '*S-1-5-18:F' "${tomcatAccount}:R" | Out-Null
        if ($LASTEXITCODE -ne 0) { Fail "Could not restrict access to $ContextDst (icacls exit $LASTEXITCODE)." }
    } else {
        Step "Keeping existing DB pool context: $ContextDst"
    }
}

# ----------------------------------------------------------------- replace
Step 'Removing old application files (WAR, exploded folder, compiled JSPs only)'
if ($PSCmdlet.ShouldProcess($Webapps, "Remove $AppName.war, $AppName\ and work\Catalina\localhost\$AppName\")) {
    foreach ($target in @($DeployedWar, $DeployedDir, $WorkDir)) {
        if (Test-Path -LiteralPath $target) {
            # The folder itself may be held open (an editor watching it), so empty it instead of deleting it.
            try { if (Test-Path -LiteralPath $target -PathType Container) { Get-ChildItem -LiteralPath $target -Force | Remove-Item -Recurse -Force -Confirm:$false } else { Remove-Item -LiteralPath $target -Force -Confirm:$false } }
            catch { Fail "Could not remove $target (file locked?). Make sure Tomcat is fully stopped. $_" }
        }
    }
    Copy-Item -LiteralPath $BuiltWar -Destination $DeployedWar
    # The DB pool context file claims the path, and Tomcat then serves the folder, not the WAR: unpack into the (emptied) folder.
    if (Test-Path -LiteralPath $DeployedDir -PathType Container) {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        [IO.Compression.ZipFile]::ExtractToDirectory($DeployedWar, $DeployedDir)
    }
    $deployedHash = (Get-FileHash -LiteralPath $DeployedWar -Algorithm SHA256).Hash
    if ($deployedHash -ne $builtHash) { Fail "SHA-256 mismatch: built $builtHash, deployed $deployedHash" }
    Step "Deployed WAR SHA-256 matches: $deployedHash"
}

# ----------------------------------------------------------------- start
$logDir = Join-Path $CatalinaBase 'logs'
$linesBefore = @{}
Get-ChildItem -LiteralPath $logDir -Include 'catalina.*.log', 'localhost.*.log' -File -Recurse -ErrorAction SilentlyContinue |
    ForEach-Object { $linesBefore[$_.FullName] = @(Get-Content -LiteralPath $_.FullName).Count }
Step 'Starting Tomcat'
if ($PSCmdlet.ShouldProcess($CatalinaBase, 'Start Tomcat')) {
    if ($service) { Start-Service -Name $service.Name }
    else {
        # Start-Process (not "& startup.bat"): Tomcat's JVM must not inherit this console's output pipes,
        # otherwise the caller waits for Tomcat to exit. Hidden window: output goes to logs\; stop with
        # this script or bin\shutdown.bat (a minimized window hangs in non-interactive sessions).
        Set-TomcatEnvironment
        $null = Start-Process -FilePath (Join-Path $CatalinaHome 'bin\startup.bat') -WorkingDirectory (Join-Path $CatalinaHome 'bin') -WindowStyle Hidden -PassThru
    }

    Step "Waiting for $HealthUrl"
    $status = 0
    $deadline = (Get-Date).AddSeconds($StartTimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $status = (Invoke-WebRequest -Uri $HealthUrl -UseBasicParsing -TimeoutSec 10 -MaximumRedirection 0).StatusCode
            if ($status -eq 200) { break }
        } catch { $status = 0 }
        Start-Sleep -Seconds 3
    }

    # ------------------------------------------------------------- logs
    Start-Sleep -Seconds 2
    $problems = @()
    $checkedLogs = @()
    foreach ($pattern in 'catalina.*.log', 'localhost.*.log') {
        $log = Get-ChildItem -LiteralPath $logDir -Filter $pattern -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if ($log) {
            $checkedLogs += $log.Name
            $skip = if ($linesBefore.ContainsKey($log.FullName)) { $linesBefore[$log.FullName] } else { 0 }
            $problems += @(Get-Content -LiteralPath $log.FullName) | Select-Object -Skip $skip |
                Where-Object { $_ -match 'SEVERE|Exception' } | ForEach-Object { "$($log.Name): $_" }
        }
    }

    Write-Host ''
    Write-Host '------------------------------------------------------------------'
    Write-Host "Health check : $HealthUrl -> HTTP $status"
    Write-Host "WAR SHA-256  : $builtHash"
    Write-Host "Backup       : $BackupDir"
    Write-Host "Logs checked : $($checkedLogs -join ', ') (lines written by this start only)"
    if ($problems.Count) {
        Write-Host "Log warnings : $($problems.Count) SEVERE/Exception line(s):" -ForegroundColor Yellow
        $problems | Select-Object -Last 40 | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
    } else {
        Write-Host 'Log check    : no SEVERE or Exception lines.'
    }
    Write-Host '------------------------------------------------------------------'
    Write-Host "Rollback     : stop Tomcat, copy $BackupDir\$AppName.war into $Webapps, delete $DeployedDir, start Tomcat."
    if ($status -ne 200) { Fail "The portal did not answer HTTP 200 within $StartTimeoutSeconds s." }
    Write-Host 'DEPLOYMENT OK' -ForegroundColor Green
}
