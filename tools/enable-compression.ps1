# Run as Administrator. Turns on gzip for the 8080 connector (HTML/CSS/JS/JSON/CSV), keeps a backup of server.xml, restarts Tomcat9.
param([string]$Conf = 'C:\Program Files\apache-tomcat-9.0.123\conf\server.xml', [string]$Service = 'Tomcat9', [string]$Log = "$env:TEMP\enable-compression.log")
$ErrorActionPreference = 'Stop'
Start-Transcript -Path $Log -Force | Out-Null
try {
    $backup = "$Conf.before-compression-" + (Get-Date -Format yyyyMMdd)
    if (-not (Test-Path $backup)) { Copy-Item $Conf $backup }
    $xml = [IO.File]::ReadAllText($Conf)
    if ($xml -match 'compression="on"' -and $xml -match 'useSendfile="false"') { 'compression already on'; return }
    if ($xml -match 'compression="on"') {   # compression was added earlier; files over 48 KB are sent with sendfile, which skips it, so switch sendfile off
        $new = [regex]::Replace($xml, '(compression="on")', 'useSendfile="false" $1', 1)
        [xml]$null = $new
        [IO.File]::WriteAllText($Conf, $new, (New-Object Text.UTF8Encoding $false))
        Restart-Service $Service; Start-Sleep 8; 'restarted: ' + (Get-Service $Service).Status; return
    }
    $attrs = "`r`n               useSendfile=`"false`" compression=`"on`" compressionMinSize=`"1024`"`r`n               compressibleMimeType=`"text/html,text/css,text/plain,text/xml,text/csv,application/javascript,text/javascript,application/json,image/svg+xml`""
    $new = [regex]::Replace($xml, '(<Connector port="8080" protocol="HTTP/1.1"\s+connectionTimeout="20000")', ('$1' + $attrs), 1)
    if ($new -eq $xml) { throw 'The 8080 connector was not found; nothing changed.' }
    [xml]$null = $new   # must still be well-formed
    [IO.File]::WriteAllText($Conf, $new, (New-Object Text.UTF8Encoding $false))
    Restart-Service $Service
    Start-Sleep 8
    "restarted: " + (Get-Service $Service).Status
} catch {
    "FAILED: $($_.Exception.Message)"
    if ($backup -and (Test-Path $backup)) { Copy-Item $backup $Conf -Force; 'server.xml restored from backup' }
    try { Start-Service $Service } catch { }
} finally { Stop-Transcript | Out-Null }
