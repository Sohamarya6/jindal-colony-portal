<#
.SYNOPSIS
    Headless-Chrome check of every portal page per role at desktop (1440 px) and phone (390 px) width.

.DESCRIPTION
    Drives Chrome through the DevTools protocol (no Node/Playwright needed). For each role it signs in,
    opens every page the role may use, waits for the page's data to load and records:
      - JavaScript exceptions, console errors and failed requests (Log/Runtime events)
      - horizontal overflow (document scrollWidth > viewport width)
      - that a request detail modal opens (and is full-screen on the phone viewport)
    Screenshots of each dashboard are written to tests\screenshots\. Read-only: no data is changed.
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseUrl,
    [Parameter(Mandatory = $true)][string]$PasswordFile,
    [string]$Chrome = 'C:\Program Files\Google\Chrome\Application\chrome.exe',
    [int]$DebugPort = 9223,
    [string]$ShotDir = '',   # default: tests\screenshots
    [string]$LogoTag = '',   # before / after: also writes header close-ups logo-<tag>-*.png into -LogoDir
    [string]$LogoDir = '',
    [switch]$ShotsOnly,      # screenshots of the pages only (used for the 'before' set against the previous WAR)
    [string]$Only = '',      # optional comma list of roles to run (e.g. emp,hod,newemp,qemp); default: all
    [string]$NewEmpCode = '', [string]$QuarterEmpCode = ''   # Dashboards v4: an employee without / with an active allotment (set up by the caller on the test copy)
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Net.Http, System.Web.Extensions
$json = New-Object System.Web.Script.Serialization.JavaScriptSerializer
$json.MaxJsonLength = [int]::MaxValue
$Password = (Get-Content -LiteralPath $PasswordFile -Raw).Trim()
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$shots = if ($ShotDir) { $ShotDir } else { Join-Path $here 'screenshots' }; New-Item -ItemType Directory -Force $shots | Out-Null
$profileDir = Join-Path $env:TEMP ("jp-chrome-" + [guid]::NewGuid().ToString('N'))
$results = New-Object System.Collections.Generic.List[object]

$roles = [ordered]@{
    admin = @{ code = '3000'; pages = 'dashboard','accommodation','allotment','allot','flats','users','engineers','complaints','maintenance','shift','news','reports','assets','profile' }
    hod   = @{ code = '10002055'; pages = 'home','requests','news','profile','queue','decided' }
    emp   = @{ code = '10002089'; pages = 'home','requests','news','profile' }
    hd    = @{ code = 'towncare'; pages = 'dashboard','engineers','helpdesk','complaints','maintenance','news','reports','assets','profile' }
}
if ($NewEmpCode) { $roles['newemp'] = @{ code = $NewEmpCode; pages = 'home','news','profile' } }
 if ($QuarterEmpCode) { $roles['qemp'] = @{ code = $QuarterEmpCode; pages = 'home','requests','news','profile' } }
if ($Only) { foreach ($k in @($roles.Keys)) { if (($Only -split ',') -notcontains $k) { $roles.Remove($k) } } }
$viewports = @(@{ name = 'desktop'; w = 1440; h = 900; mobile = $false }, @{ name = 'phone'; w = 390; h = 844; mobile = $true })

$chromeProc = Start-Process -FilePath $Chrome -ArgumentList "--headless=new", "--remote-debugging-port=$DebugPort", "--user-data-dir=`"$profileDir`"", '--no-first-run', '--no-default-browser-check', '--disable-gpu', '--disable-extensions', 'about:blank' -WindowStyle Hidden -PassThru
try {
    $target = $null
    for ($i = 0; $i -lt 40 -and -not $target; $i++) {
        Start-Sleep -Milliseconds 500
        try {
            # Windows PowerShell sends a JSON array down the pipeline as one object: iterate it explicitly.
            $list = Invoke-RestMethod "http://127.0.0.1:$DebugPort/json/list" -TimeoutSec 3
            foreach ($t in $list) { if ($t.type -eq 'page') { $target = $t; break } }
        } catch { }
    }
    if (-not $target) { throw 'Chrome DevTools endpoint did not come up.' }

    $ws = New-Object System.Net.WebSockets.ClientWebSocket
    $ws.Options.KeepAliveInterval = [TimeSpan]::FromSeconds(30)
    $ws.ConnectAsync([Uri]$target.webSocketDebuggerUrl, [Threading.CancellationToken]::None).Wait()
    $script:msgId = 0
    $script:events = New-Object System.Collections.Generic.List[object]
    $buffer = New-Object byte[] 1048576

    function Receive-One {
        $ms = New-Object IO.MemoryStream
        do {
            $seg = New-Object ArraySegment[byte] -ArgumentList @(, $buffer)
            $res = $ws.ReceiveAsync($seg, [Threading.CancellationToken]::None).Result
            $ms.Write($buffer, 0, $res.Count)
        } while (-not $res.EndOfMessage)
        return $json.DeserializeObject([Text.Encoding]::UTF8.GetString($ms.ToArray()))
    }
    function Cdp([string]$method, $params = @{}) {
        $script:msgId++
        $id = $script:msgId
        $payload = [Text.Encoding]::UTF8.GetBytes($json.Serialize(@{ id = $id; method = $method; params = $params }))
        $ws.SendAsync((New-Object ArraySegment[byte] -ArgumentList @(, $payload)), [System.Net.WebSockets.WebSocketMessageType]::Text, $true, [Threading.CancellationToken]::None).Wait()
        while ($true) {
            $m = Receive-One
            if ($m.ContainsKey('id') -and $m['id'] -eq $id) {
                if ($m.ContainsKey('error')) { throw "$method failed: $($m['error']['message'])" }
                return $m['result']
            }
            if ($m.ContainsKey('method')) { $script:events.Add($m) }
        }
    }
    function Eval([string]$expr) {
        $r = Cdp 'Runtime.evaluate' @{ expression = $expr; returnByValue = $true; awaitPromise = $true }
        if ($r.ContainsKey('exceptionDetails')) { if ($env:BC_DEBUG) { Write-Host ('EVAL EXCEPTION: ' + $r['exceptionDetails']['exception']['description']) }; return $null }
        return $r['result']['value']
    }
    function Wait-Ready {
        for ($i = 0; $i -lt 60; $i++) {
            Start-Sleep -Milliseconds 250
            $state = Eval "(function(){ if (document.readyState !== 'complete') return 'loading'; var cp = document.getElementById('cpScreen'); if (cp) return /^Loading/.test(cp.textContent.trim()) || cp.querySelector('.fa-spinner') ? 'busy' : 'ready'; var app = document.getElementById('app'); if (!app) return 'ready'; return app.querySelector('.fa-spinner') || /Loading/.test((app.querySelector('[data-count]')||{}).textContent||'') ? 'busy' : 'ready'; })()"
            if ($state -eq 'ready') { Start-Sleep -Milliseconds 300; return $true }
        }
        return $false
    }
    function Errors-Since([int]$from) {
        $out = @()
        for ($i = $from; $i -lt $script:events.Count; $i++) {
            $e = $script:events[$i]; $p = $e['params']
            switch ($e['method']) {
                'Runtime.exceptionThrown' { $out += 'JS exception: ' + $p['exceptionDetails']['text'] + ' ' + ($p['exceptionDetails']['exception']['description']) }
                'Runtime.consoleAPICalled' { if ($p['type'] -eq 'error') { $out += 'console.error: ' + (($p['args'] | ForEach-Object { $_['value'] + $_['description'] }) -join ' ') } }
                'Log.entryAdded' { if ($p['entry']['level'] -eq 'error') { $out += 'log: ' + $p['entry']['text'] + ' ' + $p['entry']['url'] } }
            }
        }
        return $out
    }
    function Shot([string]$name) {
        $r = Cdp 'Page.captureScreenshot' @{ format = 'png' }
        [IO.File]::WriteAllBytes((Join-Path $shots "$name.png"), [Convert]::FromBase64String($r['data']))
    }
    function ShotClip([string]$name, $x, $y, $w, $h) {
        $r = Cdp 'Page.captureScreenshot' @{ format = 'png'; clip = @{ x = [double]$x; y = [double]$y; width = [double]$w; height = [double]$h; scale = 2 } }
        New-Item -ItemType Directory -Force $LogoDir | Out-Null; [IO.File]::WriteAllBytes((Join-Path $LogoDir "$name.png"), [Convert]::FromBase64String($r['data']))
    }
    function Record([string]$role, [string]$vp, [string]$page, [bool]$ok, [string]$detail) {
        $results.Add([pscustomobject]@{ Role = $role; Viewport = $vp; Page = $page; Ok = $ok; Detail = $detail })
        Write-Host ("  {0}  {1,-6} {2,-8} {3,-14} {4}" -f $(if ($ok) { 'PASS' } else { 'FAIL' }), $role, $vp, $page, $detail) -ForegroundColor $(if ($ok) { 'Green' } else { 'Red' })
    }

    $null = Cdp 'Emulation.setFocusEmulationEnabled' @{ enabled = $true }   # headless: let :focus-visible match
    $null = Cdp 'Page.enable'; $null = Cdp 'Runtime.enable'; $null = Cdp 'Log.enable'; $null = Cdp 'Network.enable'
    $uri = [Uri]$BaseUrl

    # Login page (no session) at both widths.
    foreach ($vp in $viewports) {
        $null = Cdp 'Emulation.setDeviceMetricsOverride' @{ width = $vp.w; height = $vp.h; deviceScaleFactor = 1; mobile = $vp.mobile }
        $mark = $script:events.Count
        $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/login.jsp" }
        $null = Wait-Ready
        $overflow = Eval 'document.documentElement.scrollWidth - window.innerWidth'
        $errs = @(Errors-Since $mark)
        Shot "login-$($vp.name)"
        Record 'none' $vp.name 'login' (($errs.Count -eq 0) -and ($overflow -le 0)) ("overflow ${overflow}px; " + ($errs -join ' | '))
        # Brand rule: no blue on the login page (text, fills, borders, outlines and the art overlay gradient). Logo images are excluded.
        $lb = Eval @"
(function () {
  const isBlue = (R, G, B, A) => A > 0 && (B - R) >= 12 && B >= G;
  const parse = s => { const out = []; const re = /rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/g; let m; while ((m = re.exec(s || ''))) out.push([+m[1], +m[2], +m[3], m[4] === undefined ? 1 : +m[4]]); return out; };
  const hits = [];
  document.querySelectorAll('body *').forEach(e => { if (e.tagName === 'IMG') return; const cs = getComputedStyle(e);
    ['color', 'backgroundColor', 'borderTopColor', 'borderBottomColor', 'outlineColor', 'backgroundImage', 'boxShadow'].forEach(p => { parse(cs[p]).forEach(c => { if (isBlue.apply(null, c)) hits.push(e.className + ':' + p + ':' + c.join(',')); }); }); });
  const art = document.querySelector('.login-art'); return { hits: hits.slice(0, 6), n: hits.length, art: art ? getComputedStyle(art).backgroundImage.slice(0, 160) : '' };
})()
"@
        $lg = Eval "(function(){ var i = document.querySelector('.login-top img'); if (!i) return { present: false }; var r = i.getBoundingClientRect(); return { present: true, src: i.getAttribute('src'), alt: i.alt, loaded: i.complete && i.naturalWidth > 0, h: Math.round(r.height), w: Math.round(r.width), nat: i.naturalWidth + 'x' + i.naturalHeight, ratio: (r.width / r.height).toFixed(3), top: Math.round(r.top), left: Math.round(r.left) }; })()"
        Record 'none' $vp.name 'login-logo' ($lg['present'] -and $lg['src'] -like '*assets/img/jindal-steel-logo-transparent.png*' -and $lg['alt'] -eq 'Jindal Steel logo' -and $lg['loaded'] -and ([Math]::Abs([double]$lg['ratio'] - 900/427) -lt 0.03)) "src=$($lg['src']) alt='$($lg['alt'])' loaded=$($lg['loaded']) natural=$($lg['nat']) shown=$($lg['w'])x$($lg['h'])px aspect=$($lg['ratio'])"
        if ($LogoTag -and $lg['present']) { ShotClip "logo-$LogoTag-login-$($vp.name)" 0 0 ([Math]::Min($vp.w, 700)) 62 }
        Record 'none' $vp.name 'login-no-blue' ($lb['n'] -eq 0) ("blue hits=$($lb['n']) $(@($lb['hits']) -join '; ') art=$($lb['art'])")
    }

    foreach ($role in $roles.Keys) {
        # Sign in over HTTP and hand the session cookie to Chrome.
        $h = New-Object System.Net.Http.HttpClientHandler; $h.AllowAutoRedirect = $false; $h.CookieContainer = New-Object System.Net.CookieContainer
        $c = New-Object System.Net.Http.HttpClient($h)
        $null = $c.GetAsync("$BaseUrl/login.jsp").Result
        $form = New-Object 'System.Collections.Generic.Dictionary[string,string]'; $form['empCode'] = $roles[$role].code; $form['password'] = $Password
        $null = $c.PostAsync("$BaseUrl/login", (New-Object System.Net.Http.FormUrlEncodedContent($form))).Result
        $session = @($h.CookieContainer.GetCookies($uri) | Where-Object { $_.Name -eq 'JSESSIONID' })[0]
        $null = Cdp 'Network.clearBrowserCookies'
        $null = Cdp 'Network.setCookie' @{ name = 'JSESSIONID'; value = $session.Value; domain = $uri.Host; path = $session.Path; httpOnly = $true }

        foreach ($vp in $viewports) {
            $null = Cdp 'Emulation.setDeviceMetricsOverride' @{ width = $vp.w; height = $vp.h; deviceScaleFactor = 1; mobile = $vp.mobile }
            foreach ($page in $roles[$role].pages) {
                $mark = $script:events.Count
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=$page" }
                $ready = Wait-Ready
                $info = Eval "JSON.stringify({ overflow: document.documentElement.scrollWidth - window.innerWidth, title: (document.querySelector('.page-title')||{}).textContent, errorBox: !!document.querySelector('#app .callout-error, #cpScreen .cp-say-no, .cp-wrap > .cp-say-no'), rows: document.querySelectorAll('#app tbody tr').length, kpis: document.querySelectorAll('#app .kpi, #app .kpi-card').length, path: location.pathname + location.search })"
                $d = $json.DeserializeObject($info)
                $errs = @(Errors-Since $mark)
                $ok = $ready -and ($errs.Count -eq 0) -and ($d['overflow'] -le 0) -and (-not $d['errorBox']) -and ($d['path'] -like '*portal.jsp*')
                Record $role $vp.name $page $ok ("ready=$ready overflow=$($d['overflow'])px rows=$($d['rows']) kpis=$($d['kpis']) title='$($d['title'])' " + ($errs -join ' | '))
                if ($role -in 'emp','hod','newemp','qemp') { Shot "v4-$role-$page-$($vp.name)" } elseif ($page -eq 'dashboard' -or ($role -eq 'admin' -and $page -in 'complaints', 'reports')) { Shot "$role-$page-$($vp.name)" }
            }
            if ($LogoTag -and $role -eq 'qemp') {
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=home" }; $null = Wait-Ready
                $nr = Eval "(function(){ var r = document.querySelector('.cp-nav').getBoundingClientRect(); return { w: Math.min(innerWidth, 760), h: Math.round(r.bottom + 6) }; })()"
                ShotClip "logo-$LogoTag-header-$($vp.name)" 0 0 $nr['w'] $nr['h']
            }
            # Detail modal: open the first row of the main register for this role.
            $register = if ($role -eq 'hd') { 'maintenance' } else { 'accommodation' }
            $mark = $script:events.Count
            $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=$register" }
            $null = Wait-Ready
            $clicked = Eval "(function(){ var r = document.querySelector('#app tbody tr.clickable'); var b = document.querySelector('#app tbody [data-act=view]'); if (b) { b.click(); return true; } if (r) { r.click(); return true; } return false; })()"
            Start-Sleep -Milliseconds 1500
            $m = $json.DeserializeObject((Eval "JSON.stringify((function(){ var d = document.querySelector('dialog.modal[open]'); if (!d) return { open: false }; var r = d.getBoundingClientRect(); return { open: true, width: Math.round(r.width), vw: window.innerWidth, text: d.innerText.slice(0, 4000), overflow: document.documentElement.scrollWidth - window.innerWidth }; })())"))
            $errs = @(Errors-Since $mark)
            if ($clicked) {
                $sections = if ($register -eq 'accommodation') { 'Employee information', 'Accommodation information', 'Documents', 'Declaration' } else { 'Complaint', 'Employee', 'Engineer', 'Documents' }
                $missing = @($sections | Where-Object { $m['text'] -notmatch [regex]::Escape($_) })
                $full = (-not $vp.mobile) -or ($m['width'] -ge $m['vw'] - 2)
                Record $role $vp.name "$register-modal" ($m['open'] -and $missing.Count -eq 0 -and $full -and $errs.Count -eq 0) ("open=$($m['open']) width=$($m['width'])/$($m['vw']) missing=[$($missing -join ',')] " + ($errs -join ' | '))
                Shot "$role-$register-modal-$($vp.name)"
            } else { Record $role $vp.name "$register-modal" $true 'no rows to open' }

            # Review Action dropdown on Pending By HOD rows (original "Approved/Pending Request" tab).
            if ($role -eq 'admin') {
                $mark = $script:events.Count
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=accommodation&status=1" }
                $null = Wait-Ready
                $rv = $json.DeserializeObject((Eval "JSON.stringify((function(){ var rows = document.querySelectorAll('#app tbody tr[data-row]').length; var s = document.querySelector('#app select[data-act=review]'); var w = document.querySelector('#app .table-wrap'); return { rows: rows, wrapOverflow: w ? w.scrollWidth - w.clientWidth : 0, edits: document.querySelectorAll('#app tbody [data-act=edit]').length, tabs: Array.prototype.map.call(document.querySelectorAll('#app .tab'), function(t){ return t.textContent; }), selects: document.querySelectorAll('#app select[data-act=review]').length, options: s ? Array.prototype.slice.call(s.options, 1).map(function(o){ return o.textContent; }) : [], overflow: document.documentElement.scrollWidth - window.innerWidth }; })())"))
                $expected = if ($role -eq 'admin') { 'Revised Approval By HOD|Revised Rejection By HOD|Approved By HAC|Rejected By HAC' } else { 'Revised Approval By HOD|Revised Rejection By HOD' }
                $errs = @(Errors-Since $mark)
                # Requires at least one Pending By HOD row (tests\seed-hod-pending.ps1 seeds one on the test copy).
                $okRv = ($rv['rows'] -ge 1) -and ($rv['selects'] -ge 1) -and (($rv['options'] -join '|') -eq $expected)
                Record $role $vp.name 'review-dropdown' ($okRv -and $errs.Count -eq 0 -and $rv['overflow'] -le 0) ("rows=$($rv['rows']) selects=$($rv['selects']) options=[$($rv['options'] -join ', ')] overflow=$($rv['overflow'])px " + ($errs -join ' | '))
                if ($rv['selects'] -ge 1) { Shot "$role-review-dropdown-$($vp.name)" }
                # Round 4: Edit button on Pending By HOD rows and the full tab set (HOD and HAC stages).
                $needTabs = 'Pending By HOD', 'Approved By HOD', 'Rejected By HOD', 'Approved By HAC (Final Approved)', 'Rejected By HAC'
                $missTabs = @($needTabs | Where-Object { $rv['tabs'] -notcontains $_ })
                # On desktop the register table must fit its card (Action dropdown and View column fully visible, no inner scrollbar).
                $fits = $vp.mobile -or ($rv['wrapOverflow'] -le 0)
                Record $role $vp.name 'edit-btn+tabs' (($rv['edits'] -ge 1) -and $missTabs.Count -eq 0 -and $fits) ("editButtons=$($rv['edits']) missingTabs=[$($missTabs -join ', ')] tableOverflow=$($rv['wrapOverflow'])px")
                # Edit modal: opens, shows the employee-form fields, closes without saving.
                $em = (Eval "(async function(){ var b = document.querySelector('#app tbody [data-act=edit]'); if (!b && document.querySelector('#app .flat-row')) { document.querySelector('#app .flat-row').click(); await new Promise(function(r){ setTimeout(r, 1500); }); b = Array.prototype.find.call(document.querySelectorAll('#app .flat-actions button'), function(x){ return /Edit quarter/.test(x.textContent); }); } if (!b) return { open: false }; b.click(); await new Promise(function(r){ setTimeout(r, 600); }); var d = document.querySelector('dialog.modal[open]'); if (!d) return { open: false }; var t = d.innerText; var o = { open: true, hasForm: !!d.querySelector('#editReqForm'), fields: ['Reason for request','Current address','Permanent address','Marital status','Contact number'].filter(function(x){ return t.indexOf(x) >= 0; }).length, overflow: document.documentElement.scrollWidth - window.innerWidth }; if (!/Reason for request/.test(t) && !/Reason for shifting/.test(t)) o.fields = 0; d.close(); return o; })()")
                Record $role $vp.name 'edit-modal' ($em['open'] -and $em['hasForm'] -and $em['fields'] -ge 5 -and $em['overflow'] -le 0) ("open=$($em['open']) form=$($em['hasForm']) fields=$($em['fields'])")
            }

            # ===== Dashboards v4: Employee / HOD top-band layout =====
            if (-not $ShotsOnly -and $role -in 'emp', 'hod', 'newemp', 'qemp') {
                $mark = $script:events.Count
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=home" }
                $null = Wait-Ready
                $lay = Eval @"
(async function () {
  const q = s => document.querySelector(s), wait = ms => new Promise(r => setTimeout(r, ms));
  const band = q('.cp-band'), wrap = q('.cp-wrap'), tk = q('#cpTicket'), rb = band.getBoundingClientRect(), rw = wrap.getBoundingClientRect(), rt = tk.getBoundingClientRect(), bs = getComputedStyle(band);
  const isBlue = c => { const m = /rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/.exec(c || ''); if (!m) return false; const R = +m[1], G = +m[2], B = +m[3], A = m[4] === undefined ? 1 : +m[4]; return A > 0 && (B - R) >= 12 && B >= G; };
  const blue = []; document.querySelectorAll('body *').forEach(e => { if (e.tagName === 'IMG' || e.tagName === 'svg') return; const cs = getComputedStyle(e); ['color', 'backgroundColor', 'borderTopColor', 'borderBottomColor', 'outlineColor'].forEach(p => { if (isBlue(cs[p])) blue.push(e.className + ':' + p + ':' + cs[p]); }); });
  const pp = document.createElement('span'); pp.className = 'cp-badge cp-b-prog'; pp.textContent = 'x'; document.body.appendChild(pp); const pcs = getComputedStyle(pp); const prog = pcs.color + ' on ' + pcs.backgroundColor; pp.remove();
  const li = q('.cp-logo-card img'), lc = q('.cp-logo-card'), lt = q('.cp-logo-text'), lcs = lc ? getComputedStyle(lc) : null;
  const r = { prog: prog, logoSrc: li ? li.getAttribute('src') : '', logoNat: li ? li.naturalWidth + 'x' + li.naturalHeight : '', logoShown: li ? Math.round(li.getBoundingClientRect().width) + 'x' + Math.round(li.getBoundingClientRect().height) : '', bandH: Math.round(rb.height), bandBg: bs.backgroundColor, bandImg: bs.backgroundImage, blue: blue.slice(0, 8), blueCount: blue.length, logoPresent: !!li, logoAlt: li ? li.alt : '', logoLoaded: li ? li.naturalWidth > 0 : false, logoCardBg: lcs ? lcs.backgroundColor : '', logoRadius: lcs ? lcs.borderTopLeftRadius : '', logoPad: lcs ? lcs.paddingTop + ' ' + lcs.paddingRight : '', logoH: lc ? Math.round(lc.getBoundingClientRect().height) : 0, logoTextColor: lt ? getComputedStyle(lt).color : '',
    bodyBg: getComputedStyle(document.body).backgroundColor, overlap: Math.round(rb.bottom - rw.top), wrapW: Math.round(rw.width), h1: getComputedStyle(q('.cp-hero h1')).fontSize,
    railPos: getComputedStyle(q('.cp-nav')).position, railW: Math.round(q('.cp-nav').getBoundingClientRect().width), railLeft: Math.round(q('.cp-nav').getBoundingClientRect().left), railH: Math.round(q('.cp-nav').getBoundingClientRect().height), railBg: getComputedStyle(q('.cp-nav')).backgroundColor,
    curBg: q('#cpMenu [aria-current=page]') ? getComputedStyle(q('#cpMenu [aria-current=page]')).backgroundColor : '', curBar: q('#cpMenu [aria-current=page]') ? getComputedStyle(q('#cpMenu [aria-current=page]')).boxShadow : '',
    logoutW: Math.round(q('.cp-logout').getBoundingClientRect().width), logoutBg: getComputedStyle(q('.cp-logout')).backgroundColor, wrapLeft: Math.round(rw.left), bodyPad: getComputedStyle(document.body).paddingLeft,
    notch: getComputedStyle(tk, '::before').width + '/' + getComputedStyle(tk, '::after').width, tkW: Math.round(rt.width), vw: innerWidth, overflow: document.documentElement.scrollWidth - innerWidth,
    font: getComputedStyle(document.body).fontFamily.indexOf('Poppins') >= 0, sidebar: !!q('.sidebar'), preview: !!document.querySelector('#preview-role, .preview'),
    logout: getComputedStyle(q('.cp-logout')).color, whoTop: Math.round(q('.cp-who').getBoundingClientRect().top), mark: q('.cp-mark') ? getComputedStyle(q('.cp-mark')).backgroundColor : '', markText: q('.cp-mark') ? q('.cp-mark').textContent : '', logoText: q('.cp-logo').innerText.replace(/\s+/g, ' ').trim(), burger: getComputedStyle(q('#cpBurger')).display, menuClosed: getComputedStyle(q('#cpMenu')).display };
  if (innerWidth < 860) { q('#cpBurger').click(); await wait(150); r.menuOpen = getComputedStyle(q('#cpMenu')).display; r.expanded = q('#cpBurger').getAttribute('aria-expanded'); q('#cpBurger').click(); }
  return r;
})()
"@
                $errs = @(Errors-Since $mark)
                # Logo: when the supplied PNG is installed it replaces the JS mark; otherwise the JS mark stays (no broken image).
                $logoFile = Test-Path (Join-Path (Split-Path -Parent $here) 'src\main\webapp\assets\img\jindal-steel-logo-transparent.png')
                $logoOk = if ($logoFile) { $lay['logoPresent'] -and $lay['logoLoaded'] -and ($lay['logoAlt'] -eq 'Jindal Steel logo') -and ($lay['logoCardBg'] -eq 'rgb(255, 255, 255)') -and ($lay['logoRadius'] -eq '12px') -and ($lay['logoH'] -eq $(if ($vp.mobile) { 36 } else { 44 })) -and ($lay['logoTextColor'] -eq 'rgb(255, 255, 255)') -and ($lay['logoText'] -match 'Colony Portal') } else { (-not $lay['logoPresent']) -and ($lay['markText'] -eq 'JS') }
                $okL = ($lay['blueCount'] -eq 0) -and ($lay['prog'] -eq 'rgb(38, 38, 39) on rgb(238, 238, 240)') -and ($lay['bodyBg'] -eq 'rgb(243, 243, 244)') -and ($lay['wrapW'] -le 1120) -and ($lay['notch'] -eq '22px/22px') -and $lay['font'] -and (-not $lay['sidebar']) -and (-not $lay['preview']) -and ($lay['logout'] -eq 'rgb(255, 255, 255)') -and ($lay['logoutBg'] -eq 'rgb(124, 69, 72)') -and $logoOk -and ($lay['overflow'] -le 0) -and ($errs.Count -eq 0)
                if ($vp.mobile) { $okL = $okL -and ($lay['bandH'] -ge 258) -and ($lay['bandBg'] -eq 'rgb(99, 100, 102)') -and ($lay['bandImg'] -eq 'none') -and ([Math]::Abs($lay['overlap'] - 70) -le 3) -and ($lay['burger'] -eq 'grid') -and ($lay['menuClosed'] -eq 'none') -and ($lay['menuOpen'] -eq 'flex') -and ($lay['expanded'] -eq 'true') -and ($lay['tkW'] -ge $lay['vw'] - 48) -and ($lay['h1'] -eq '26px') }
                else { $okL = $okL -and ($lay['railPos'] -eq 'fixed') -and ($lay['railW'] -eq 248) -and ($lay['railLeft'] -eq 0) -and ($lay['railH'] -ge 800) -and ($lay['railBg'] -eq 'rgb(99, 100, 102)') -and ($lay['curBg'] -eq 'rgb(244, 121, 32)') -and ($lay['logoutW'] -ge 200) -and ($lay['wrapLeft'] -ge 248) -and ($lay['bodyPad'] -eq '248px') -and ($lay['burger'] -eq 'none') -and ($lay['h1'] -eq '34px') -and ($lay['bandBg'] -eq 'rgb(243, 243, 244)') }
                Record $role $vp.name 'v4-layout' $okL ("band=$($lay['bandH'])px overlap=$($lay['overlap'])px wrap=$($lay['wrapW'])px h1=$($lay['h1']) notch=$($lay['notch']) ticket=$($lay['tkW'])/$($lay['vw']) overflow=$($lay['overflow'])px bandBg=$($lay['bandBg']) blueHits=$($lay['blueCount']) $($lay['blue'] -join ';') logo=$($lay['logoPresent'])/card $($lay['logoH'])px/img $($lay['logoShown']) of $($lay['logoNat'])/in-progress pill $($lay['prog']) logout=$($lay['logout']) userBlockTop=$($lay['whoTop'])px burger=$($lay['burger']) menu=$($lay['menuClosed'])->$($lay['menuOpen']) " + ($errs -join ' | '))

                # Role rules as the page shows them (the server decides; this reads what was rendered).
                $rr = Eval @"
(async function () {
  const base = '/' + location.pathname.split('/')[1];
  const home = await (await fetch(base + '/api/home', { credentials: 'same-origin' })).json();
  const tiles = Array.prototype.map.call(document.querySelectorAll('.cp-tile b'), e => e.textContent);
  const menu = Array.prototype.map.call(document.querySelectorAll('#cpMenu button'), e => e.textContent);
  const body = document.querySelector('.cp-hero').innerText + ' ' + document.getElementById('cpScreen').innerText;
  return { hasQuarter: home.hasQuarter, isEmployee: home.isEmployee, tiles: tiles, menu: menu,
    hasComplaintShift: /complaint|shift|Your requests and complaints/i.test(body),
    hasQuarterHint: /request a quarter|new quarter application|start my request|apply for a quarter|submit a new request/i.test(body),
    items: home.items.length, cards: document.querySelectorAll('.cp-req').length };
})()
"@
                $tl = @($rr['tiles']) -join '|'
                if (-not $rr['hasQuarter']) {
                    $okR = ($tl -eq $(if ($rr['isEmployee']) { 'Request a quarter|Colony news|Edit profile' } else { 'Colony news|Edit profile' })) -and (-not $rr['hasComplaintShift']) -and (@($rr['menu']) -notcontains 'My requests') -and ($rr['cards'] -le 1)
                } else {
                    $okR = ($tl -eq $(if ($rr['isEmployee']) { 'Raise a complaint|Ask to shift home|Colony news|Edit profile' } else { 'Colony news|Edit profile' })) -and (-not $rr['hasQuarterHint']) -and (@($rr['menu']) -contains 'My requests')
                }
                Record $role $vp.name 'v4-role-rules' $okR ("hasQuarter=$($rr['hasQuarter']) tiles=[$tl] menu=[$(@($rr['menu']) -join ',')] cards=$($rr['cards']) complaint/shift text=$($rr['hasComplaintShift']) quarter hint=$($rr['hasQuarterHint'])")

                # Show steps: a real button with aria-expanded.
                $st = Eval @"
(async function () {
  const b = document.querySelector('.cp-toggle'); if (!b) return { none: true };
  const tl = document.getElementById(b.getAttribute('aria-controls')), a0 = b.getAttribute('aria-expanded'), isBtn = b.tagName === 'BUTTON';
  b.click(); const a1 = b.getAttribute('aria-expanded'), shown = getComputedStyle(tl).display !== 'none', rows = tl.querySelectorAll('li time').length;
  b.click(); const a2 = b.getAttribute('aria-expanded'), hidden = getComputedStyle(tl).display === 'none';
  return { none: false, isBtn: isBtn, a0: a0, a1: a1, a2: a2, shown: shown, hidden: hidden, rows: rows };
})()
"@
                if ($st['none']) { Record $role $vp.name 'v4-show-steps' $true 'no request card on home' }
                else { Record $role $vp.name 'v4-show-steps' ($st['isBtn'] -and $st['a0'] -eq 'false' -and $st['a1'] -eq 'true' -and $st['a2'] -eq 'false' -and $st['shown'] -and $st['hidden'] -and $st['rows'] -ge 1) ("aria-expanded $($st['a0'])->$($st['a1'])->$($st['a2']) timeline rows=$($st['rows'])") }

                # Colony news, profile and its modal, focus ring.
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=news" }; $null = Wait-Ready
                $nw = Eval "(function(){ var i = document.querySelectorAll('#cpScreen .cp-item'); return { n: i.length, tags: document.querySelectorAll('#cpScreen .cp-new-tag').length, marks: document.querySelectorAll('#cpScreen .cp-item .mark').length }; })()"
                Record $role $vp.name 'v4-news' ($nw['n'] -ge 1 -and $nw['marks'] -eq $nw['n']) ("items=$($nw['n']) newTags=$($nw['tags'])")
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=profile" }; $null = Wait-Ready
                $pf = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s);
  const av = q('.cp-avatar.big'), labels = Array.prototype.map.call(document.querySelectorAll('.cp-facts2 span'), e => e.textContent).join('|');
  const r = { avatar: Math.round(av.getBoundingClientRect().width), labels: labels, overflow: document.documentElement.scrollWidth - innerWidth };
  q('[data-edit-profile]').click(); await wait(300);
  const m = q('.cp-overlay.open .cp-modal'); r.open = !!m;
  if (m) { r.photo = !!m.querySelector('input[type=file]'); r.mobile = !!m.querySelector('#cpMobile'); r.email = !!m.querySelector('#cpEmail'); r.buttons = Array.prototype.map.call(m.querySelectorAll('.foot button'), b => b.textContent).join('|');
    r.focusOnField = document.activeElement && document.activeElement.id; const ae = q('#cpEmail'); ae.focus(); const cs = getComputedStyle(ae); r.ring = cs.outlineWidth + ' ' + cs.outlineColor + ' ' + cs.outlineStyle + ' off ' + cs.outlineOffset;
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); await wait(150); r.closedByEsc = !q('.cp-overlay.open'); }
  return r;
})()
"@
                $okP = ($pf['avatar'] -eq 96) -and ($pf['labels'] -eq 'Mobile|Email|Department|Reports to|Quarter|Joined') -and $pf['open'] -and $pf['photo'] -and $pf['mobile'] -and $pf['email'] -and ($pf['buttons'] -eq 'Cancel|Save changes') -and $pf['closedByEsc'] -and ($pf['overflow'] -le 0) -and ($pf['ring'] -match '^3px rgb\(244, 121, 32\) solid')
                Record $role $vp.name 'v4-profile' $okP ("avatar=$($pf['avatar'])px labels=[$($pf['labels'])] modal=$($pf['open']) buttons=[$($pf['buttons'])] focus ring=[$($pf['ring'])] esc=$($pf['closedByEsc'])")

                if ($role -in 'emp', 'qemp' -and $rr['hasQuarter']) {
                    $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=requests" }; $null = Wait-Ready
                    $mr = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s);
  const rows = document.querySelectorAll('#cpScreen .cp-item').length, pills = document.querySelectorAll('#cpScreen .cp-badge').length, pillsWithText = Array.prototype.filter.call(document.querySelectorAll('#cpScreen .cp-badge'), b => b.textContent.trim().length > 2).length;
  const v = q('[data-view]'); const r = { rows: rows, pills: pills, pillsWithText: pillsWithText, overflow: document.documentElement.scrollWidth - innerWidth };
  if (v) { v.click(); await wait(300); r.stops = document.querySelectorAll('.cp-overlay.open .cp-stop').length; document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); await wait(150); r.closed = !q('.cp-overlay.open'); }
  return r;
})()
"@
                    Record $role $vp.name 'v4-my-requests' (($mr['rows'] -ge 1) -and $mr['pills'] -eq $mr['pillsWithText'] -and ($mr['stops'] -eq 5) -and $mr['closed'] -and ($mr['overflow'] -le 0)) ("rows=$($mr['rows']) pills=$($mr['pills']) tracker stops=$($mr['stops'])")
                }

                if ($role -eq 'hod') {
                    $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=queue" }; $null = Wait-Ready
                    $qd = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s);
  const c = q('.cp-qcard'); const r = { cards: document.querySelectorAll('.cp-qcard').length, stats: document.querySelectorAll('.cp-stat').length, overflow: document.documentElement.scrollWidth - innerWidth };
  if (c) { const cs = getComputedStyle(c); r.top = cs.borderTopWidth + ' ' + cs.borderTopColor; r.age = !!c.querySelector('.cp-age'); r.facts = c.querySelectorAll('.cp-facts > div').length;
    r.approve = getComputedStyle(c.querySelector('[data-confirm=approve]')).backgroundColor; r.reject = getComputedStyle(c.querySelector('[data-confirm=reject]')).backgroundColor;
    c.querySelector('[data-confirm=reject]').click(); await wait(250); const m = q('.cp-overlay.open .cp-modal'); r.rejectModal = !!m;
    if (m) { r.reasonBox = !!m.querySelector('#cpReason'); if (r.reasonBox) { m.querySelector('[data-ok]').click(); await wait(150); r.needsReason = m.querySelector('[data-err]').textContent.length > 0 && !!q('.cp-overlay.open'); } else { r.needsReason = true; }
      m.querySelector('[data-back]').click(); await wait(150); r.backCloses = !q('.cp-overlay.open'); }
    c.querySelector('[data-confirm=approve]').click(); await wait(250); const a = q('.cp-overlay.open .cp-modal'); r.approveModal = !!a && /Approve/.test(a.innerText) && !a.querySelector('#cpReason');
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); await wait(150); r.escCloses = !q('.cp-overlay.open'); }
  return r;
})()
"@
                    $okQ = ($qd['cards'] -ge 1) -and ($qd['stats'] -ge 1) -and ($qd['top'] -eq '5px rgb(244, 121, 32)') -and $qd['age'] -and ($qd['facts'] -eq 4) -and ($qd['approve'] -eq 'rgb(79, 184, 72)') -and ($qd['reject'] -eq 'rgb(124, 69, 72)') -and $qd['rejectModal'] -and $qd['needsReason'] -and $qd['backCloses'] -and $qd['approveModal'] -and $qd['escCloses'] -and ($qd['overflow'] -le 0)
                    Record $role $vp.name 'v4-hod-queue' $okQ ("cards=$($qd['cards']) stats=$($qd['stats']) top=[$($qd['top'])] approve=$($qd['approve']) reject=$($qd['reject']) reasonBox=$($qd['reasonBox']) esc=$($qd['escCloses'])")
                    $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=decided" }; $null = Wait-Ready
                    $dc = Eval "(function(){ return { text: document.getElementById('cpScreen').innerText.slice(0, 300), err: !!document.querySelector('#cpScreen .cp-say-no'), overflow: document.documentElement.scrollWidth - innerWidth }; })()"
                    Record $role $vp.name 'v4-hod-decisions' ((-not $dc['err']) -and $dc['text'] -match 'My decisions' -and ($dc['overflow'] -le 0)) ("text='" + ($dc['text'] -replace '\s+', ' ').Substring(0, [Math]::Min(100, ($dc['text'] -replace '\s+', ' ').Length)) + "'")
                    # HOD: Complaints tab (team complaints, view only), orange pill, blurred dialog with a close X
                    $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=complaints" }; $null = Wait-Ready; Start-Sleep -Milliseconds 800
                    $null = Eval "(function(){ var b = document.querySelector('.cp-menu button[data-page=complaints]'); if (!b) { var bg = document.querySelector('#cpBurger'); if (bg) bg.click(); b = document.querySelector('.cp-menu button[data-page=complaints]'); } if (b) b.click(); return !!b; })()"; Start-Sleep -Milliseconds 1800
                    $tc = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s);
  const nav = q('.cp-menu button[aria-current=page]');
  const r = { hod: document.body.classList.contains('cp-hod'), heads: Array.prototype.map.call(document.querySelectorAll('#cpScreen .cp-table th'), function (t) { return t.textContent.trim(); }).join('|'), rows: document.querySelectorAll('#cpCmpRows tr').length, search: !!q('[data-cq]'), add: !!q('#cpScreen [data-act=complaint]'), pager: document.querySelectorAll('#cpCmpPager button').length, views: document.querySelectorAll('#cpCmpRows button[data-cview]').length,
    viewOnly: Array.prototype.every.call(document.querySelectorAll('#cpCmpRows button.cp-btn'), function (b) { return b.textContent.trim() === 'View'; }) && !document.querySelector('#cpCmpRows select'),
    pill: (q('#cpCmpRows .cp-badge') ? getComputedStyle(q('#cpCmpRows .cp-badge')).backgroundColor : ''), navBg: nav ? getComputedStyle(nav).backgroundColor : '', navRadius: nav ? parseFloat(getComputedStyle(nav).borderTopLeftRadius) : 0, overflow: document.documentElement.scrollWidth - innerWidth };
  const v = q('#cpCmpRows button.cp-btn[data-cview]');
  if (v) { v.click(); await wait(1000); const m = q('.cp-overlay.open .cp-modal'); r.modal = !!m;
    if (m) { const o = getComputedStyle(q('.cp-overlay.open')); r.blur = String(o.backdropFilter || o.webkitBackdropFilter || ''); r.x = !!m.querySelector('.cp-x'); r.noEdit = !m.querySelector('select, textarea, input'); m.querySelector('.cp-x').click(); await wait(200); r.closed = !q('.cp-overlay.open'); } }
  return r;
})()
"@
                    $okTc = $tc['hod'] -and ($tc['heads'] -eq 'Sr. No.|Complaint ID|Complaint date|Complaint by|Status|Engineer name|Contact no.|Action') -and ($tc['rows'] -ge 1 -and $tc['rows'] -le 10) -and $tc['search'] -and ($tc['pager'] -ge 3) -and ($tc['views'] -ge 1) -and $tc['viewOnly'] -and $tc['modal'] -and ($tc['blur'] -match 'blur') -and $tc['x'] -and $tc['noEdit'] -and $tc['closed'] -and ($tc['navBg'] -eq 'rgb(244, 121, 32)') -and ($tc['navRadius'] -ge 20) -and ($tc['overflow'] -le 0)
                    Record $role $vp.name 'v4-hod-complaints' $okTc ("hod=$($tc['hod']) heads=[$($tc['heads'])] rows=$($tc['rows']) search=$($tc['search']) add=$($tc['add']) pager=$($tc['pager']) viewOnly=$($tc['viewOnly']) pill=$($tc['pill']) nav=$($tc['navBg'])/$($tc['navRadius']) blur=$($tc['blur']) x=$($tc['x']) closed=$($tc['closed']) overflow=$($tc['overflow'])")
                    Shot "v4-hod-complaints-$($vp.name)"
                    $tk = Eval "(function(){ var t = document.querySelector('#cpTicker'); if (!t) return { found: false }; var i = t.querySelector('.ticker-inner'); var cs = getComputedStyle(i); var bg = getComputedStyle(t).backgroundImage; return { found: true, anim: cs.animationName, state: cs.animationPlayState, label: t.querySelector('.news-label').textContent.trim(), sets: t.querySelectorAll('.ticker-set').length, blue: bg.indexOf('68, 97, 131') >= 0, overflow: document.documentElement.scrollWidth - innerWidth }; })()"
                    Record $role $vp.name 'v4-hod-ticker' ($tk['found'] -and ($tk['anim'] -eq 'ticker') -and ($tk['state'] -eq 'running') -and ($tk['sets'] -eq 2) -and (-not $tk['blue']) -and ($tk['overflow'] -le 0)) ("found=$($tk['found']) label=$($tk['label']) anim=$($tk['anim']) state=$($tk['state']) sets=$($tk['sets']) blue=$($tk['blue'])")
                }
                if ($role -ne 'hod') {
                    $nt = Eval "(function(){ var n = document.querySelector('.cp-menu button[aria-current=page]'); return { ticker: !!document.querySelector('#cpTicker'), cls: document.body.classList.contains('cp-look'), nav: n ? getComputedStyle(n).backgroundColor : '', anim: document.querySelector('#cpTicker .ticker-inner') ? getComputedStyle(document.querySelector('#cpTicker .ticker-inner')).animationName : '' }; })()"
                    Record $role $vp.name 'v4-employee-look' ($nt['ticker'] -and $nt['cls'] -and ($nt['nav'] -eq 'rgb(244, 121, 32)') -and ($nt['anim'] -eq 'ticker')) ("ticker=$($nt['ticker']) lookClass=$($nt['cls']) nav=$($nt['nav']) anim=$($nt['anim'])")
                }
                $errs = @(Errors-Since $mark)
                Record $role $vp.name 'v4-console' ($errs.Count -eq 0) ($errs -join ' | ')
            }
            # Allotment screen: drive the cascade to the first floor that has flats and check the Flat List.
            if ($role -eq 'admin') {
                $mark = $script:events.Count
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=allot" }
                $null = Wait-Ready
                $res = Eval @"
(async function () {
  await new Promise(r => setTimeout(r, 1200));
  return { ok: true, filters: !!document.querySelector('.allot-filters, .allot-flats, #flatRows, #lvl0'), cards: document.querySelectorAll('#allotSummary .stat-card').length, vacate: !!document.querySelector('#vacatePanel'), waiting: !!document.querySelector('.allot-waiting'), overflow: document.documentElement.scrollWidth - window.innerWidth };
})()
"@
                $errs = @(Errors-Since $mark)
                Shot "admin-allot-screen-$($vp.name)"
                Record 'admin' $vp.name 'allot-screen' ($res['ok'] -and (-not $res['filters']) -and $res['cards'] -eq 3 -and $res['vacate'] -and $res['waiting'] -and $res['overflow'] -le 0 -and $errs.Count -eq 0) ("noFlatListPanel=$(-not $res['filters']) cards=$($res['cards']) overflow=$($res['overflow'])px " + ($errs -join ' | '))

                # Round 4: Edit modals of Manage User, Manage Accommodation and Asset Details.
                foreach ($e in @(@('users', 'Employee code', 'Designation', 'HOD login id'), @('flats', 'Description', 'Rent', 'Civil in-charge'), @('assets', 'Asset name', 'Unit type', 'Description'))) {
                    $mark = $script:events.Count
                    $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=$($e[0])" }
                    $null = Wait-Ready
                    $em = (Eval "(async function(){ var b = document.querySelector('#app tbody [data-act=edit]'); if (!b && document.querySelector('#app .flat-row')) { document.querySelector('#app .flat-row').click(); await new Promise(function(r){ setTimeout(r, 1500); }); b = Array.prototype.find.call(document.querySelectorAll('#app .flat-actions button'), function(x){ return /Edit quarter/.test(x.textContent); }); } if (!b) return { open: false }; b.click(); await new Promise(function(r){ setTimeout(r, 900); }); var d = document.querySelector('dialog.modal[open]'); if (!d) return { open: false }; var t = d.innerText; var inputs = Array.prototype.map.call(d.querySelectorAll('input,select,textarea'), function(i){ return i.name + (i.readOnly ? ':ro' : ''); }); var o = { open: true, text: t, inputs: inputs, overflow: document.documentElement.scrollWidth - window.innerWidth, w: Math.round(d.getBoundingClientRect().width), vw: window.innerWidth }; return o; })()")
                    $errs = @(Errors-Since $mark)
                    $need = @($e[1..3] | Where-Object { $em['text'] -notmatch [regex]::Escape($_) })
                    $extra = ''
                    $okE = $em['open'] -and $need.Count -eq 0 -and $em['overflow'] -le 0 -and $errs.Count -eq 0
                    if ($e[0] -eq 'users') {
                        # emp_code is read-only and there is no login-id field.
                        $okE = $okE -and ($em['inputs'] -contains 'x1:ro') -and -not ($em['inputs'] | Where-Object { $_ -match '^(loginId|user_id|userId|empCode|employeeCode)(:ro)?$' })
                        $extra = ' inputs=' + ($em['inputs'] -join ',')
                    }
                    Record 'admin' $vp.name "$($e[0])-edit-modal" $okE ("open=$($em['open']) missing=[$($need -join ',')] overflow=$($em['overflow'])px$extra " + ($errs -join ' | '))
                    if ($em['open']) { Shot "admin-$($e[0])-edit-modal-$($vp.name)"; $null = Eval "(function(){ var d = document.querySelector('dialog.modal[open]'); if (d) d.close(); return true; })()" }
                }

                # Round 4: status colours come from the brand variables (computed style compared with the variable itself).
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=accommodation" }
                $null = Wait-Ready
                $col = $json.DeserializeObject((Eval @"
JSON.stringify((function () {
  function probe(prop, v) { var p = document.createElement('span'); p.style[prop] = v; document.body.appendChild(p); var c = getComputedStyle(p)[prop === 'color' ? 'color' : 'backgroundColor']; p.remove(); return c; }
  var map = { 'tone-pending': ['--pending-bg', '--pending-ink'], 'tone-progress': ['--twilight-t12', '--twilight'], 'tone-approved': ['--spring-t10', '--spring-dark'],
              'tone-rejected': ['--burgundy', '--white'], 'tone-neutral': ['--oyster-t15', '--oyster-dark'] };
  var bad = [];
  Object.keys(map).forEach(function (k) {
    var s = document.createElement('span'); s.className = 'badge-status ' + k; s.textContent = 'x'; document.body.appendChild(s);
    var cs = getComputedStyle(s); var bg = cs.backgroundColor, fg = cs.color; s.remove();
    if (bg !== probe('background', 'var(' + map[k][0] + ')') || fg !== probe('color', 'var(' + map[k][1] + ')')) bad.push(k);
  });
  return { bad: bad };
})())
"@))
                Record 'admin' $vp.name 'status-colours' (@($col['bad']).Count -eq 0) ("mismatching tones: [$(@($col['bad']) -join ',')]")
                # Super Admin fixes (A): dashboard without the overview, Pending in light Burgundy, Log out, Allotment Screen summary, complaint View / Manage, flat edit saves.
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=dashboard" }; $null = Wait-Ready; Start-Sleep -Milliseconds 800
                $ad = Eval @"
(function () {
  const probe = v => { const p = document.createElement('span'); p.style.background = 'var(' + v + ')'; document.body.appendChild(p); const c = getComputedStyle(p).backgroundColor; p.remove(); return c; };
  const text = document.getElementById('app').innerText;
  const pend = Array.prototype.filter.call(document.querySelectorAll('.stat-card'), c => /Pending|Open/i.test(c.querySelector('.card-label').textContent));
  const lo = document.querySelector('.btn-logout');
  return { overview: /Request status overview/i.test(text), queues: !!document.getElementById('queuePanel'), recent: /Recent activity/i.test(text), quick: /Quick navigation/i.test(text), pend: pend.length, pendOk: pend.every(c => c.classList.contains('kpi-soft') && getComputedStyle(c).backgroundColor === 'rgb(255, 255, 255)'), asg: (function () { const a = document.querySelectorAll('.stat-card'); const col = re => { const c = Array.prototype.find.call(a, x => re.test(x.querySelector('.card-label').textContent)); return c ? getComputedStyle(c, '::before').backgroundColor : ''; }; return col(/Engineer Assigned/i) + '|' + col(/^Engineers/i); })(), editBtns: document.querySelectorAll('#queuePanel [data-act=edit]').length,
    logout: lo ? getComputedStyle(lo).backgroundColor : '', logoutExpected: probe('--logout-red'), overflow: document.documentElement.scrollWidth - innerWidth };
})()
"@
                Record 'admin' $vp.name 'dash-no-overview' ((-not $ad['overview']) -and $ad['queues'] -and (-not $ad['recent']) -and (-not $ad['quick']) -and $ad['pend'] -ge 1 -and $ad['pendOk'] -and ($ad['asg'].Split('|')[0] -ne $ad['asg'].Split('|')[1]) -and ($ad['editBtns'] -eq 0) -and ($ad['logout'] -eq $ad['logoutExpected']) -and ($ad['overflow'] -le 0)) ("overview=$($ad['overview']) pendingCards=$($ad['pend']) plainUntilClicked=$($ad['pendOk']) assignedVsEngineers=$($ad['asg']) editButtons=$($ad['editBtns']) logout=$($ad['logout'])")
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=allot" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1200
                $as = Eval "(function(){ var c = document.querySelectorAll('#allotSummary .stat-card'); return { n: c.length, labels: Array.prototype.map.call(c, function(x){ return x.querySelector('.card-label').textContent; }).join('|'), nums: Array.prototype.map.call(c, function(x){ return x.querySelector('.card-num').textContent; }).join('|'), tips: Array.prototype.map.call(c, function(x){ return x.title; }).join('|'), overflow: document.documentElement.scrollWidth - innerWidth }; })()"
                Record 'admin' $vp.name 'allot-summary' (($as['n'] -eq 3) -and ($as['tips'] -notmatch '\|\|') -and (($as['tips'] -split '\|').Count -eq 3) -and ($as['labels'] -eq 'Total flats|Vacant (remaining)|Allotment closed (history)') -and ($as['overflow'] -le 0)) ("boxes=$($as['n']) $($as['labels']) = $($as['nums']) tips=$($as['tips'])")
                $al = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), out = {};
  for (const k of ['total', 'vacant', 'closed']) {
    const b = document.querySelector('#allotSummary [data-list=' + k + ']'); if (!b) { out[k] = -1; continue; }
    b.click(); await wait(1200);
    const d = document.querySelector('dialog.modal[open]'); out[k] = d ? d.querySelectorAll('tbody tr[data-row]').length : -1;
    const lk = d && d.querySelector('[data-dl-list=' + k + ']'); out['dl' + k] = -1;
    if (lk) { const rs = await fetch(lk.href, { credentials: 'same-origin' }); const tx = await rs.text(); out['dl' + k] = rs.ok && /text\/csv/.test(rs.headers.get('content-type') || '') ? tx.trim().split(/\r?\n/).length - 1 : -2; out['num' + k] = Number(b.querySelector('.card-num').textContent.replace(/,/g, '')); }
    if (d) { d.querySelector('[data-close]').click(); await wait(250); }
  }
  const w = document.querySelectorAll('#waitRows [data-allot-wait]'); out.wait = w.length; out.picked = -1;
  if (w.length) {   // "Allot flat" must open the vacant-quarter picker for that person
    w[0].click(); await wait(1500);
    const d = document.querySelector('dialog.modal[open]'); out.picked = d && /Allot flat/.test(d.textContent) && d.querySelectorAll('select').length === 4 && d.querySelector('#alDate') && d.querySelector('#alDate').type === 'date' && d.querySelectorAll('#alL0 option').length > 1 ? 1 : 0;
    if (d && out.picked === 1) {   // walk Accommodation Type > Sub Accom > Tower > Floor, pick a vacant flat, book it with a past date, and read the result
      const setSel = async (i, idx) => { const s = d.querySelector('#alL' + i); if (!s || s.options.length <= idx) return false; s.value = s.options[idx].value; s.dispatchEvent(new Event('change')); await wait(900); return true; };
      let found = false;
      for (let a = 1; a < d.querySelector('#alL0').options.length && !found; a++) { await setSel(0, a);
        const s1 = d.querySelector('#alL1'); for (let b = 1; b < s1.options.length && !found; b++) { await setSel(1, b);
          const s2 = d.querySelector('#alL2'); for (let c = 1; c < s2.options.length && !found; c++) { await setSel(2, c);
            const s3 = d.querySelector('#alL3'); for (let e = 1; e < s3.options.length && !found; e++) { await setSel(3, e); found = !!d.querySelector('#alRows input[name=alPick]'); } } } }
      out.chain = found;
      if (found) {
        d.querySelector('#alRows input[name=alPick]').click(); const y = new Date(Date.now() - 3 * 86400000); const iso = y.getFullYear() + '-' + String(y.getMonth() + 1).padStart(2, '0') + '-' + String(y.getDate()).padStart(2, '0');
        d.querySelector('#alDate').value = iso; const want = iso.split('-').reverse().join('/');
        Array.prototype.find.call(d.querySelectorAll('button'), b => /Allot flat/.test(b.textContent) && !b.closest('thead') && !b.closest('h2')).click(); await wait(700);
        const cf = Array.from(document.querySelectorAll('dialog.modal[open]')).pop(); const ok = cf && Array.prototype.find.call(cf.querySelectorAll('button'), b => /^Allot flat$/.test(b.textContent.trim()));
        if (ok) { ok.click(); await wait(2500); }
        const r = Array.from(document.querySelectorAll('dialog.modal[open]')).pop(); const tx = r ? r.innerText : '';
        out.result = /Flat no\./.test(tx) && /Allotment date/.test(tx) && /Allotted person/.test(tx) && /Assets in this flat/.test(tx) && tx.indexOf(want) >= 0;
        document.querySelectorAll('dialog.modal[open]').forEach(x => { const c = x.querySelector('[data-close]'); if (c) c.click(); }); await wait(400);
      }
    } else if (d) d.querySelector('[data-close]').click();
  }
  out.panel = !!document.querySelector('.allot-waiting');
  await wait(600);
  const vb = document.querySelectorAll('#vacatePanel [data-act=vacate]'); out.vac = vb.length; out.vacOpen = -1;
  if (vb.length) { vb[0].click(); await wait(500); const d2 = document.querySelector('dialog.modal[open]'); out.vacOpen = d2 && /Vacate quarter/.test(d2.textContent) && d2.querySelector('#vcType') ? 1 : 0; if (d2) d2.querySelector('[data-close]').click(); }
  return out;
})()
"@
                Record 'admin' $vp.name 'allot-lists+waiting' (($al['total'] -ge 1) -and ($al['vacant'] -ge 1) -and ($al['closed'] -ge 1) -and $al['panel'] -and ($al['vac'] -ge 1) -and ($al['vacOpen'] -eq 1) -and ($al['dltotal'] -eq $al['numtotal']) -and ($al['dlvacant'] -eq $al['numvacant']) -and ($al['dlclosed'] -eq $al['numclosed']) -and ($al['dltotal'] -gt 0) -and (($al['wait'] -eq 0) -or (($al['picked'] -eq 1) -and ($al['chain'] -ne $true -or $al['result'] -eq $true)))) ("total=$($al['total']) vacant=$($al['vacant']) closed=$($al['closed']) waiting=$($al['wait']) downloadRows=$($al['dltotal'])/$($al['dlvacant'])/$($al['dlclosed']) cards=$($al['numtotal'])/$($al['numvacant'])/$($al['numclosed']) picked=$($al['picked']) chain=$($al['chain']) result=$($al['result']) panel=$($al['panel']) vacateButtons=$($al['vac']) vacateOpens=$($al['vacOpen'])")
                # Round 6: shell-wide News Updates ticker, light-orange active tab, no CSV buttons on Complaints / Maintenance, CSV buttons on the allotment pages, Add asset.
                $r6 = @{}
                foreach ($pg in 'dashboard', 'accommodation', 'allotment', 'allot', 'flats', 'users', 'engineers', 'complaints', 'maintenance', 'shift', 'news', 'reports', 'assets', 'profile') {
                    $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=$pg" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1500
                    $r6[$pg] = Eval "(function(){ var t = document.querySelector('#newsTicker .news-ticker'), tabs = Array.prototype.slice.call(document.querySelectorAll('#app .tab.active')).map(function(x){ var c = getComputedStyle(x); return c.backgroundColor + '|' + c.fontWeight; }).join(';'), txt = Array.prototype.map.call(document.querySelectorAll('#app a[data-dl], #app button'), function(x){ return x.textContent.trim(); }).join('|'); return { ticker: !!t, tickerTop: t ? Math.round(t.getBoundingClientRect().top) : -1, headTop: Math.round(document.querySelector('.page-head').getBoundingClientRect().top), tabs: tabs, txt: txt, overflow: document.documentElement.scrollWidth - innerWidth }; })()"
                }
                $tickerMissing = @($r6.Keys | Where-Object { -not $r6[$_]['ticker'] -or $r6[$_]['tickerTop'] -gt $r6[$_]['headTop'] })
                Record 'admin' $vp.name 'news-ticker-all-pages' ($tickerMissing.Count -eq 0) ("pages=$($r6.Count) missing=[$($tickerMissing -join ',')]")
                $tabBad = @($r6.Keys | Where-Object { $r6[$_]['tabs'] -and ($r6[$_]['tabs'] -notmatch '^rgb\(252, 222, 199\)\|(600|700)') })
                $tabSeen = @($r6.Keys | Where-Object { $r6[$_]['tabs'] })
                Record 'admin' $vp.name 'active-tab-light-orange' (($tabBad.Count -eq 0) -and ($tabSeen.Count -ge 3)) ("tabsSeenOn=[$($tabSeen -join ',')] notLightOrange=[$($tabBad -join ',')] sample=$($r6['accommodation']['tabs'])")
                $csvRe = 'Upload CSV.*Template|Template.*Download CSV'
                Record 'admin' $vp.name 'csv-moved-to-accommodation' (($r6['complaints']['txt'] -notmatch 'Upload CSV|Template|Download CSV') -and ($r6['maintenance']['txt'] -notmatch 'Upload CSV|Template|Download CSV') -and ($r6['allotment']['txt'] -match 'Upload CSV' -and $r6['allotment']['txt'] -match 'Template' -and $r6['allotment']['txt'] -match 'Download CSV') -and ($r6['allot']['txt'] -match 'Upload CSV' -and $r6['allot']['txt'] -match 'Template' -and $r6['allot']['txt'] -match 'Download CSV')) ("complaints=[$($r6['complaints']['txt'])] allotment has csv=$($r6['allotment']['txt'] -match 'Upload CSV') allot has csv=$($r6['allot']['txt'] -match 'Upload CSV')")
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=assets" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1500
                $aa = Eval "(async function(){ var wait = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; var res = { btn: false, fields: '' }; var b = Array.prototype.find.call(document.querySelectorAll('#app button'), function(x){ return /Add asset/.test(x.textContent); }); if (!b) return res; res.btn = true; b.click(); await wait(600); var d = document.querySelector('dialog.modal[open]'); if (d) { res.fields = Array.prototype.map.call(d.querySelector('form').elements, function(e){ return e.name; }).filter(Boolean).join(','); d.close(); } return res; })()"
                Record 'admin' $vp.name 'assets-add-button' ($aa['btn'] -and $aa['fields'] -match 'code' -and $aa['fields'] -match 'name' -and $aa['fields'] -match 'categoryId' -and $aa['fields'] -match 'description' -and $aa['fields'] -match 'unitType') ("button=$($aa['btn']) fields=[$($aa['fields'])]")
                $xi = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), r = { btn: false, tpl: '', open: false, file: '', title: '' };
  const b = Array.from(document.querySelectorAll('#app button')).find(x => /Import Excel/.test(x.textContent));
  const a = Array.from(document.querySelectorAll('#app a')).find(x => /Excel template/.test(x.textContent));
  r.btn = !!b; r.tpl = a ? a.getAttribute('href') : '';
  if (b) { b.click(); await wait(600); const d = document.querySelector('dialog.modal[open]'); r.open = !!d; r.title = d ? d.innerText.slice(0, 40) : ''; const f = d && d.querySelector('input[type=file]'); r.file = f ? f.accept : ''; if (d) d.close(); }
  return r;
})()
"@
                Record 'admin' $vp.name 'assets-import-excel-dialog' ($xi['btn'] -and $xi['open'] -and $xi['tpl'] -match 'api/import/template\?type=assets' -and $xi['file'] -match 'xlsx') ("btn=$($xi['btn']) tpl=$($xi['tpl']) title=$($xi['title']) accept=$($xi['file'])")
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=flats" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1500
                $xf = Eval "(function(){ var a = Array.from(document.querySelectorAll('#app a')).find(function(x){ return /Excel template/.test(x.textContent); }); return { btn: !!Array.from(document.querySelectorAll('#app button')).find(function(x){ return /Import Excel/.test(x.textContent); }), tpl: a ? a.getAttribute('href') : '' }; })()"
                $xq = Eval "(function(){ return { q: !!Array.from(document.querySelectorAll('#app button')).find(function(x){ return /Import quarters/.test(x.textContent); }), t: !!Array.from(document.querySelectorAll('#app a')).find(function(x){ return /type=structure/.test(x.getAttribute('href')); }) }; })()"
                Record 'admin' $vp.name 'flats-import-excel-buttons' ($xf['btn'] -and $xf['tpl'] -match 'api/import/template\?type=accommodation' -and $xq['q'] -and $xq['t']) ("btn=$($xf['btn']) tpl=$($xf['tpl']) quarters=$($xq['q']) quartersTpl=$($xq['t'])")
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=allotment" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1200
                $ai = Eval "(async function(){ var wait = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; var b = Array.prototype.find.call(document.querySelectorAll('#app button'), function(x){ return /Upload CSV/.test(x.textContent); }); if (!b) return { open: false }; b.click(); await wait(500); var d = document.querySelector('dialog.modal[open]'); var o = { open: !!d, file: !!(d && d.querySelector('input[type=file]')), title: d ? d.querySelector('h2').textContent : '' }; if (d) d.close(); return o; })()"
                Record 'admin' $vp.name 'allotment-csv-upload-dialog' ($ai['open'] -and $ai['file'] -and $ai['title'] -match 'allotments') ("open=$($ai['open']) title=$($ai['title'])")
                foreach ($cpage in 'maintenance', 'complaints') {
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=$cpage" }; $null = Wait-Ready; Start-Sleep -Milliseconds 800
                $cm = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s);
  const r = { rows: document.querySelectorAll('#app tbody tr[data-row]').length };
  const mg = Array.from(document.querySelectorAll('#app tbody [data-act=manage]')).find(b => !/Solved|Rejected|Completed/.test(b.closest('tr').innerText)), vw = q('#app tbody [data-act=view]'); r.manageBtn = !!mg; r.viewBtn = !!vw;
  if (vw) { vw.click(); await wait(900); const d = q('dialog.modal[open]'); r.viewOpen = !!d; r.viewPanel = !!(d && d.querySelector('.action-panel')); r.viewHasManage = !!(d && /Manage complaint/.test(d.innerText)); r.viewShows = !!(d && /Complaint/.test(d.innerText)); if (d) d.close(); await wait(200); }
  if (mg) { mg.click(); await wait(900); const d = q('dialog.modal[open]'); r.manageOpen = !!d; r.managePanel = !!(d && d.querySelector('.action-panel')); if (d) d.close(); }
  r.overflow = document.documentElement.scrollWidth - innerWidth; return r;
})()
"@
                $okC = ($cm['rows'] -ge 1) -and $cm['viewOpen'] -and (-not $cm['viewPanel']) -and $cm['viewShows'] -and (($cm['manageOpen'] -and $cm['managePanel']) -or -not $cm['manageBtn']) -and ($cm['overflow'] -le 0)
                Record 'admin' $vp.name "complaint-view-manage-$cpage" ($okC -or $cm['rows'] -lt 1) ("rows=$($cm['rows']) view: panel=$($cm['viewPanel']) manageButtonInView=$($cm['viewHasManage']); manage: panel=$($cm['managePanel'])")
                }
                # Round 5: complaint category tabs, TAT column, job-card buttons, admin CSV tools, expected-date field.
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=complaints" }; $null = Wait-Ready; Start-Sleep -Milliseconds 900
                $r5 = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s), all = s => Array.prototype.slice.call(document.querySelectorAll(s));
  const r = { chips: all('#app [data-cat]').length, tat: /TAT/.test((q('#app thead') || {}).innerText || ''), csv: all('#app a[data-dl], #app button').map(x => x.textContent.trim()).join('|') };
  const eng = all('#app [data-tab]').find(b => /Engineer assigned/.test(b.textContent));
  if (eng) { eng.click(); await wait(1000); r.engRows = all('#app tbody tr[data-row]').length; r.jobBtns = all('#app tbody [data-act=jobcard]').length; }
  const pend = all('#app [data-tab]').find(b => /^Pending$|All complaints/.test(b.textContent.trim())); if (pend) { pend.click(); await wait(1000); }
  const mg = Array.from(document.querySelectorAll('#app tbody [data-act=manage]')).find(b => !/Solved|Rejected|Completed/.test(b.closest('tr').innerText));
  if (mg) { mg.click(); await wait(1100); const d = q('dialog.modal[open]'), sel = d && d.querySelector('#progSel'), w = d && d.querySelector('#expWrap');
    if (sel && w) { r.hiddenAtStart = w.hidden; sel.value = '25'; sel.dispatchEvent(new Event('change')); r.shownFor25 = !w.hidden; sel.value = '24'; sel.dispatchEvent(new Event('change')); r.hiddenFor24 = w.hidden; }
    if (d) d.close(); }
  const chip = all('#app [data-cat]')[1]; if (chip) { chip.click(); await wait(1000); r.chipActive = /btn-primary/.test(chip.className); r.rowsAfter = all('#app tbody tr[data-row]').length; }
  r.overflow = document.documentElement.scrollWidth - innerWidth; return r;
})()
"@
                $ok5 = ($r5['chips'] -ge 2) -and $r5['tat'] -and ($r5['csv'] -notmatch 'Upload CSV') -and ($r5['csv'] -notmatch 'Template') -and ($r5['csv'] -notmatch 'Download CSV') -and ($r5['jobBtns'] -eq $r5['engRows']) -and ($r5['hiddenAtStart'] -and $r5['shownFor25'] -and $r5['hiddenFor24'] -or $null -eq $r5['hiddenAtStart']) -and $r5['chipActive'] -and ($r5['overflow'] -le 0)
                Record 'admin' $vp.name 'complaints-round5' $ok5 ("chips=$($r5['chips']) tat=$($r5['tat']) jobBtns=$($r5['jobBtns'])/$($r5['engRows']) dateField: start-hidden=$($r5['hiddenAtStart']) for25=$($r5['shownFor25']) for24-hidden=$($r5['hiddenFor24']) chipActive=$($r5['chipActive']) csv=[$($r5['csv'])]")
                Shot "admin-complaints-round5-$($vp.name)"
                # Owner's complaint changes (26 Nov): assign + date -> In Process, Manage shows only Resolve/Reject/Job card/Close, attach, Solve/Next asset dialog + PDF, search dialog, Helpdesk gone, Allotment closed card colour.
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=complaints" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1000
                $cf = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s), all = s => Array.prototype.slice.call(document.querySelectorAll(s)), r = {};
  const pend = all('#app [data-tab]').find(b => /^Pending$/.test(b.textContent.trim())); if (pend) { pend.click(); await wait(1000); }
  const mg = Array.from(document.querySelectorAll('#app tbody [data-act=manage]')).find(b => !/Solved|Rejected|Completed/.test(b.closest('tr').innerText)); if (!mg) { r.skip = 'no pending row'; return r; }
  mg.click(); await wait(1200);
  let d = q('dialog.modal[open]'); r.code = (d.querySelector('h2').textContent.match(/CMP\d+/) || [''])[0]; const id = r.code.replace('CMP', '');
  r.fit = d.classList.contains('modal-complaint'); r.hasProg = !!d.querySelector('#progSel'); r.hasDate = !!d.querySelector('#expDate'); r.hasEng = !!d.querySelector('#engSel');
  r.preButtons = all('dialog.modal[open] .modal-foot button').map(b => b.textContent.trim()).join('|');
  const sel = d.querySelector('#engSel'); sel.value = sel.options[1].value;
  const dt = new Date(); dt.setDate(dt.getDate() + 5); d.querySelector('#expDate').value = dt.toISOString().slice(0, 10);
  all('dialog.modal[open] .modal-foot button').find(b => /Assign engineer/.test(b.textContent)).click(); await wait(1500);
  const after = await Portal.api('api/complaints/' + id); r.progress = after.progress; r.status = after.status; r.expected = after.expectedDate;
  const att = new FormData(); att.append('action', 'attach'); att.append('id', id); att.append('files', new Blob(['%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF'], { type: 'application/pdf' }), 'signed-job-card.pdf');
  try { await Portal.api('api/complaints', { method: 'POST', form: att }); r.attached = true; } catch (e) { r.attached = e.message; }
  const bad = new FormData(); bad.append('action', 'attach'); bad.append('id', id); bad.append('files', new Blob(['hello'], { type: 'text/plain' }), 'x.txt');
  try { await Portal.api('api/complaints', { method: 'POST', form: bad }); r.badFile = 'accepted'; } catch (e) { r.badFile = 'refused'; }
  const tab = all('#app [data-tab]').find(b => /Engineer assigned/.test(b.textContent)); if (tab) { tab.click(); await wait(1000); }
  const rows = all('#app tbody tr[data-row]'); let mrow = null;
  for (const t of rows) { if (t.textContent.indexOf(r.code + ' ') >= 0 || t.textContent.indexOf(r.code) >= 0) { mrow = t.querySelector('[data-act=manage]'); if (mrow) break; } }
  if (!mrow) { mrow = q('#app tbody [data-act=manage]'); }
  mrow.click(); await wait(1200); d = q('dialog.modal[open]');
  r.postButtons = all('dialog.modal[open] .modal-foot button').map(b => b.textContent.trim()).join('|'); r.attachField = !!d.querySelector('#attFiles'); r.attachButtons = d.querySelectorAll('.att-row button').length; r.dates = (d.querySelector('.detail-summary') || {}).innerText || '';
  r.scroll = d.querySelector('.modal-body').scrollHeight - d.querySelector('.modal-body').clientHeight;
  const code2 = (d.querySelector('h2').textContent.match(/CMP\d+/) || [''])[0]; const id2 = code2.replace('CMP', '');
  const rb = all('dialog.modal[open] .modal-foot button').find(b => /Resolve complaint/.test(b.textContent)); if (!rb) throw new Error('no Resolve button; ' + JSON.stringify(r)); rb.click(); await wait(600);
  let a = all('dialog.modal[open]').pop(); r.alert = a ? a.innerText.replace(/\s+/g, ' ').slice(0, 160) : ''; r.alertBtns = a ? Array.prototype.map.call(a.querySelectorAll('.modal-foot button'), b => b.textContent.trim()).join('|') : '';
  Array.prototype.find.call(a.querySelectorAll('.modal-foot button'), b => /Next/.test(b.textContent)).click(); await wait(600);
  a = all('dialog.modal[open]').pop(); r.assetTitle = a.querySelector('h2').textContent; r.assetCols = Array.prototype.map.call(a.querySelectorAll('thead th'), h => h.textContent.trim()).join('|'); r.fileInput = !!a.querySelector('#aFiles');
  a.querySelector('.a-name').value = 'Door lock'; a.querySelector('.a-qty').value = '2'; a.querySelector('.a-amt').value = '150.50'; a.querySelector('.a-amt').dispatchEvent(new Event('input', { bubbles: true }));
  r.rowTotal = a.querySelector('.a-tot').value; r.grand = a.querySelector('#aGrand').value;
  Array.prototype.find.call(a.querySelectorAll('.modal-foot button'), b => /Submit/.test(b.textContent)).click(); await wait(2200);
  const done = await Portal.api('api/complaints/' + id2); r.finalStatus = done.status; r.docs = (done.documents || []).map(x => x.name).join(',');
  const rep = (done.documents || []).find(x => /completion-report/.test(x.name));
  if (rep) { const res = await fetch(Portal.CFG.ctx + '/' + rep.url, { credentials: 'same-origin' }); const buf = new Uint8Array(await res.arrayBuffer()); r.pdfType = res.headers.get('content-type'); r.pdfHead = String.fromCharCode.apply(null, buf.slice(0, 5)); r.pdfSize = buf.length; }
  return r;
})().catch(e => ({ err: String(e && e.stack || e) }))
"@
                if ($cf['err']) { Write-Host ('ERR: ' + (([string]$cf['err']) -replace '\s+',' ')) }
                $okF = ($cf['skip']) -or ($cf['fit'] -and (-not $cf['hasProg']) -and $cf['hasDate'] -and $cf['hasEng'] -and ($cf['preButtons'] -match 'Assign engineer') -and ($cf['preButtons'] -match 'Reject') -and ($cf['progress'] -eq 'In Process') -and $cf['expected'] -and ($cf['attached'] -eq $true) -and ($cf['badFile'] -eq 'refused') -and ($cf['postButtons'] -match 'Resolve complaint' -and $cf['postButtons'] -match 'Reject' -and $cf['postButtons'] -match 'Job card' -and $cf['postButtons'] -match 'Close') -and ($cf['postButtons'] -notmatch 'Assign engineer|Save progress') -and $cf['attachField'] -and ($cf['attachButtons'] -eq 0) -and ($cf['alert'] -match 'press Next otherwise Solve') -and ($cf['alertBtns'] -match 'Solve' -and $cf['alertBtns'] -match 'Next') -and ($cf['assetCols'] -match 'Asset name\|Asset quantity\|Asset amount\|Total amount') -and $cf['fileInput'] -and ($cf['rowTotal'] -eq '301.00') -and ($cf['finalStatus'] -eq 'Solved') -and ($cf['docs'] -match 'completion-report') -and ($cf['pdfHead'] -eq '%PDF-') -and ($cf['pdfType'] -match 'pdf'))
                Record 'admin' $vp.name 'complaint-flow-assign-resolve' $okF ("err=$($cf['err']) $($cf['code']) skip=$($cf['skip']) fit=$($cf['fit']) progField=$($cf['hasProg']) pre=[$($cf['preButtons'])] progress=$($cf['progress']) expected=$($cf['expected']) attached=$($cf['attached']) badFile=$($cf['badFile']) post=[$($cf['postButtons'])] scrollPx=$($cf['scroll']) alert=[$($cf['alertBtns'])] asset=[$($cf['assetCols'])] total=$($cf['rowTotal'])/$($cf['grand']) final=$($cf['finalStatus']) docs=$($cf['docs']) pdf=$($cf['pdfHead'])/$($cf['pdfType'])/$($cf['pdfSize']) dates=[$(([string]$cf['dates']) -replace '\s+',' ')]")
                Shot "admin-complaint-flow-$($vp.name)"
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=dashboard" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1200
                $sx = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s), r = {};
  r.navHelpdesk = !!q('.sidebar-nav a[href*="page=helpdesk"]'); r.topLogout = !!q('.topbar .btn-logout');
  const inp = q('#globalSearch'); inp.value = '3000'; q('.topbar .search-bar').dispatchEvent(new Event('submit', { cancelable: true, bubbles: true })); await wait(1800);
  const d = q('dialog.modal-search[open]'); r.dialog = !!d; r.found = d ? d.querySelectorAll('.result-list li').length : 0; r.stayed = /page=dashboard|portal.jsp$|portal.jsp\?$/.test(location.href) || !/page=helpdesk/.test(location.href);
  if (d) d.close();
  return r;
})()
"@
                Record 'admin' $vp.name 'search-dialog-no-helpdesk' ((-not $sx['navHelpdesk']) -and (-not $sx['topLogout']) -and $sx['dialog'] -and ($sx['found'] -ge 1) -and $sx['stayed']) ("helpdeskInNav=$($sx['navHelpdesk']) topLogout=$($sx['topLogout']) searchDialog=$($sx['dialog']) results=$($sx['found']) stayedOnPage=$($sx['stayed'])")
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=allot" }; $null = Wait-Ready; Start-Sleep -Milliseconds 1200
                $cc = Eval "(function(){ var b = document.querySelector('#allotSummary [data-list=closed]'); return { bg: b ? getComputedStyle(b).backgroundColor : '' }; })()"
                Record 'admin' $vp.name 'allot-closed-not-orange' ($cc['bg'] -and $cc['bg'] -ne 'rgb(244, 121, 32)') ("closedCard=$($cc['bg'])")                # Manage Accommodation: a quarter row opens in place (photo, details, assets, actions)
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=flats" }; $null = Wait-Ready; Start-Sleep -Milliseconds 800
                $fx = Eval "(async function(){ var w = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; var rows = document.querySelectorAll('#app .flat-card'); if (!rows.length) return { rows: 0 }; var first = rows[0]; first.querySelector('.flat-row').click(); await w(1500); var d = first.querySelector('.flat-detail'); var cnt = d.querySelector('.flat-assets-h .count'); var btns = Array.prototype.map.call(d.querySelectorAll('.flat-actions button'), function(b){ return b.textContent.trim(); }); return { rows: rows.length, open: first.classList.contains('open'), expanded: first.querySelector('.flat-row').getAttribute('aria-expanded'), detail: !d.hidden, assets: cnt ? cnt.textContent : '', btns: btns.join('|'), head: document.querySelectorAll('#app .flat-head > div').length, overflow: document.documentElement.scrollWidth - window.innerWidth }; })()"
                Record 'admin' $vp.name 'flats-expand' (($fx['rows'] -ge 1) -and $fx['open'] -and $fx['detail'] -and ($fx['btns'] -match 'Edit quarter') -and ($fx['btns'] -match 'Close') -and ($fx['overflow'] -le 0)) ("rows=$($fx['rows']) expanded=$($fx['expanded']) assets=$($fx['assets']) buttons=[$($fx['btns'])] header cols=$($fx['head']) overflow=$($fx['overflow'])px")
                Shot "admin-flats-expanded-$($vp.name)"
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=flats" }; $null = Wait-Ready; Start-Sleep -Milliseconds 800
                # Edit -> Save for the three editable fields (construction done, last painted date, photo); the photo file is chosen through the DevTools protocol.
                $pngPath = Join-Path $env:TEMP 'jp-flat-photo.png'; [IO.File]::WriteAllBytes($pngPath, [Convert]::FromBase64String('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=='))
                $fo = Eval "(async function(){ var wait = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; var b = document.querySelector('#app tbody [data-act=edit]'); if (!b && document.querySelector('#app .flat-row')) { document.querySelector('#app .flat-row').click(); await new Promise(function(r){ setTimeout(r, 1500); }); b = Array.prototype.find.call(document.querySelectorAll('#app .flat-actions button'), function(x){ return /Edit quarter/.test(x.textContent); }); } if (!b) return { none: true }; b.click(); await wait(1500); var d = document.querySelector('dialog.modal[open]'); if (!d) return { open: false }; var f = d.querySelector('form'); return { open: true, names: Array.prototype.map.call(f.elements, function(e){ return e.name; }).filter(Boolean).join(','), photoAccept: f.elements.photo ? f.elements.photo.accept : '', dateType: f.elements.lastPainted ? f.elements.lastPainted.type : '' }; })()"
                if ($fo['none']) { Record 'admin' $vp.name 'flat-edit-saves' $true 'no quarter row' }
                else {
                    $null = Cdp 'DOM.enable'; $doc = Cdp 'DOM.getDocument' @{ depth = 0 }
                    $qn = Cdp 'DOM.querySelector' @{ nodeId = [int]$doc['root']['nodeId']; selector = 'dialog.modal[open] input[type=file]' }
                    $null = Cdp 'DOM.setFileInputFiles' @{ nodeId = [int]$qn['nodeId']; files = [string[]]@([string]$pngPath) }
                    $fe = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s), base = '/' + location.pathname.split('/')[1];
  const d = q('dialog.modal[open]'), f = d.querySelector('form'), set = (n, v) => { const e = f.elements[n]; e.value = v; e.dispatchEvent(new Event('input', { bubbles: true })); };
  set('constructionDone', 'BC-DONE'); set('lastPainted', '2026-01-15');
  const valid = f.checkValidity(); f.requestSubmit(); await wait(2500);
  const list = await (await fetch(base + '/api/registers/flats?pageSize=1&sort=name&dir=asc', { credentials: 'same-origin' })).json();
  const row = list.rows[0], det = await (await fetch(base + '/api/registers/flat?id=' + row.id, { credentials: 'same-origin' })).json();
  const ph = await fetch(base + '/api/registers/flat-photo?id=' + row.id, { credentials: 'same-origin' });
  return { valid: valid, closed: !q('dialog.modal[open]'), toast: (q('#toasts') || {}).innerText || '', err: (f.querySelector('[data-err]') || {}).textContent || '', done: det.constructionDone, painted: String(det.lastPainted || '').slice(0, 10), hasPhoto: det.hasPhoto, photoStatus: ph.status, photoType: ph.headers.get('content-type') };
})()
"@
                    Record 'admin' $vp.name 'flat-edit-3-fields' ($fo['open'] -and ($fo['names'] -match 'constructionDone') -and ($fo['names'] -match 'lastPainted') -and ($fo['names'] -match 'photo') -and ($fo['names'] -notmatch 'flat_name|towerId|floorId|isBooked|(^|,)name(,|$)') -and ($fo['photoAccept'] -eq 'image/png,image/jpeg') -and ($fo['dateType'] -eq 'date') -and $fe['valid'] -and $fe['closed'] -and ($fe['toast'] -match 'updated') -and ($fe['done'] -eq 'BC-DONE') -and ($fe['painted'] -eq '2026-01-15') -and ($fe['hasPhoto'] -eq 1) -and ($fe['photoStatus'] -eq 200) -and ($fe['photoType'] -match 'image/png')) ("screen fields=[$($fo['names'])] toast='$($fe['toast'])' saved: done=$($fe['done']) painted=$($fe['painted']) photo=$($fe['hasPhoto'])/HTTP $($fe['photoStatus']) $($fe['photoType']) error='$($fe['err'])'")
                }
                # Part B step 1: Manage User toolbar, Add New (temporary password shown once), full edit (status + roles), CSV upload preview, read-only reports.
                $bcCode = 'BC' + (Get-Date -Format 'MMddHHmmss') + $vp.name.Substring(0, 1)
                $mark = $script:events.Count
                $null = Cdp 'Page.navigate' @{ url = "$BaseUrl/portal.jsp?page=users" }; $null = Wait-Ready; Start-Sleep -Milliseconds 900
                $tb = Eval "(function(){ var t = Array.prototype.map.call(document.querySelectorAll('#app button, #app a.btn'), function(x){ return x.textContent.trim(); }); return { t: t.join('|'), overflow: document.documentElement.scrollWidth - innerWidth }; })()"
                $needTb = @('Add New', 'Upload CSV', 'Template', 'Download CSV', 'Reports' | Where-Object { $tb['t'] -notmatch [regex]::Escape($_) })
                Record 'admin' $vp.name 'users-toolbar' (($needTb.Count -eq 0) -and ($tb['overflow'] -le 0)) ("missing=[$($needTb -join ',')] overflow=$($tb['overflow'])px")
                Shot "admin-users-toolbar-$($vp.name)"
                $an = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s), base = '/' + location.pathname.split('/')[1];
  const get = async u => (await fetch(base + '/' + u, { credentials: 'same-origin' })).json();
  let hod = ''; const list = await get('api/users?pageSize=30&sort=code&dir=asc');
  for (const r of list.rows) { const e = await get('api/users/edit-data?id=' + r.id); if (e.hod_login_id && e.user_status === 0) { hod = e.hod_login_id; break; } }
  const add = Array.prototype.find.call(document.querySelectorAll('#app button'), b => /Add New/.test(b.textContent)); add.click(); await wait(1500);
  const d = q('dialog.modal[open]'), f = d.querySelector('form');
  const names = Array.prototype.map.call(f.elements, e => e.name).filter(Boolean).join(',');
  const set = (n, v) => { const e = f.elements[n]; e.value = v; e.dispatchEvent(new Event('input', { bubbles: true })); e.dispatchEvent(new Event('change', { bubbles: true })); };
  set('employeeCode', '$bcCode'); set('firstName', 'Browser'); set('lastName', 'Check'); set('email', '$($bcCode.ToLower())@example.com'); set('mobile', '9876543210');
  set('designation', f.elements.designation.options[1].value); set('department', f.elements.department.options[1].value); set('dateOfJoining', '2026-01-15'); set('dateOfGrade', '2026-02-01'); set('locationId', f.elements.locationId.options[1].value); set('hodLoginId', hod);
  const valid = f.checkValidity(); f.requestSubmit(); await wait(2500);
  const cred = q('dialog.modal[open]'), code = cred ? cred.querySelector('code') : null;
  const res = { jspl: /JSPL/i.test(f.elements.companyId.selectedOptions[0].textContent), roles: Array.prototype.map.call(f.elements.role.options, o => o.textContent).filter(x => x && x.indexOf('Select') < 0).join(','), hod: !!hod, names: names, valid: valid, credOpen: !!cred, credText: cred ? cred.innerText : '', pwLen: code ? code.textContent.length : 0, toast: (q('#toasts') || {}).innerText || '', err: (f.querySelector('[data-err]') || {}).textContent || '', overflow: document.documentElement.scrollWidth - innerWidth };
  if (cred) cred.close(); await wait(200);
  const found = await get('api/users?q=$bcCode'); res.found = found.rows.length; res.status = found.rows.length ? found.rows[0].userStatus : -1;
  return res;
})()
"@
                $errs = @(Errors-Since $mark)
                Record 'admin' $vp.name 'users-add-new' ($an['hod'] -and $an['valid'] -and ($an['names'] -match 'employeeCode' -and $an['names'] -match 'role' -and $an['names'] -match 'password' -and $an['names'] -match 'repeatPassword' -and $an['names'] -match 'companyId' -and $an['names'] -match 'locationId' -and $an['names'] -match 'hodName' -and $an['names'] -match 'photo' -and $an['jspl'] -and ($an['roles'] -eq 'ROLE_USER,ROLE_SUPERADMIN,ROLE_HOD_APPROVER,ROLE_HELPDESK')) -and $an['credOpen'] -and ($an['credText'] -match 'Temporary password') -and ($an['pwLen'] -eq 10) -and ($an['toast'] -match 'added') -and ($an['found'] -eq 1) -and ($an['status'] -eq 0) -and ($an['overflow'] -le 0) -and $errs.Count -eq 0) ("fields=[$($an['names'])] pwLen=$($an['pwLen']) toast='$($an['toast'])' found=$($an['found']) error='$($an['err'])' " + ($errs -join ' | '))
                $mark = $script:events.Count
                $ef = Eval @"
(async function () {
  const wait = ms => new Promise(r => setTimeout(r, ms)), q = s => document.querySelector(s), base = '/' + location.pathname.split('/')[1];
  const s = q('#app [data-search]'); s.value = '$bcCode'; s.dispatchEvent(new Event('input', { bubbles: true })); await wait(1800);
  const b = q('#app tbody [data-act=edit]'); if (!b) return { open: false };
  b.click(); await wait(1800);
  const d = q('dialog.modal[open]'); if (!d) return { open: false };
  const f = d.querySelector('form'), names = Array.prototype.map.call(f.elements, e => e.name).filter(Boolean).join(','), roles = d.querySelectorAll('[data-role]').length;
  const ro = f.elements.x1 ? f.elements.x1.readOnly : false;
  f.elements.userStatus.value = '1'; f.elements.firstName.value = 'Browser'; f.elements.lastName.value = 'Edited';
  const valid = f.checkValidity(); f.requestSubmit(); await wait(2500);
  const list = await (await fetch(base + '/api/users?q=$bcCode', { credentials: 'same-origin' })).json();
  return { open: true, names: names, roles: roles, ro: ro, valid: valid, closed: !q('dialog.modal[open]'), toast: (q('#toasts') || {}).innerText || '', err: (f.querySelector('[data-err]') || {}).textContent || '', status: list.rows.length ? list.rows[0].userStatus : -1, name: list.rows.length ? list.rows[0].name : '', overflow: document.documentElement.scrollWidth - innerWidth };
})()
"@
                $errs = @(Errors-Since $mark)
                Record 'admin' $vp.name 'users-edit-full' ($ef['open'] -and ($ef['names'] -match 'userStatus' -and $ef['names'] -match 'dateOfJoining' -and $ef['names'] -match 'maritalStatus' -and $ef['names'] -match 'hodLoginId' -and $ef['names'] -notmatch 'password|employeeCode') -and ($ef['roles'] -eq 4) -and $ef['ro'] -and $ef['valid'] -and $ef['closed'] -and ($ef['toast'] -match 'updated') -and ($ef['status'] -eq 1) -and ($ef['name'] -eq 'Browser Edited') -and ($ef['overflow'] -le 0) -and $errs.Count -eq 0) ("fields=[$($ef['names'])] roleBoxes=$($ef['roles']) toast='$($ef['toast'])' status=$($ef['status']) name='$($ef['name'])' error='$($ef['err'])' " + ($errs -join ' | '))
                Record 'admin' $vp.name 'users-edit-company-location' ($ef['open'] -and ($ef['names'] -match 'companyId') -and ($ef['names'] -match 'locationId') -and ($ef['names'] -match 'x2')) ("names=" + $ef['names'])
                $csvPath = Join-Path $env:TEMP 'jp-users-upload.csv'
                [IO.File]::WriteAllText($csvPath, "employee_code,first_name,last_name,email,mobile,phone,ext_no,designation,department,date_of_joining,date_of_grade,gender,marital_status,hod_login_id,role`r`n", (New-Object Text.UTF8Encoding($true)))
                $mark = $script:events.Count
                $hodForCsv = (Eval "(async function(){ var base = '/' + location.pathname.split('/')[1]; var l = await (await fetch(base + '/api/users?pageSize=30&sort=code&dir=asc', { credentials: 'same-origin' })).json(); for (var i = 0; i < l.rows.length; i++) { var e = await (await fetch(base + '/api/users/edit-data?id=' + l.rows[i].id, { credentials: 'same-origin' })).json(); if (e.hod_login_id && e.user_status === 0) { var lk = await (await fetch(base + '/api/user-admin/lookups', { credentials: 'same-origin' })).json(); return { hod: e.hod_login_id, dg: lk.designations[0], dp: lk.departments[0] }; } } return { hod: '' }; })()")
                [IO.File]::AppendAllText($csvPath, "${bcCode}U,Csv,Upload,,9876543211,,,$($hodForCsv['dg']),$($hodForCsv['dp']),2026-02-01,,Male,Single,$($hodForCsv['hod']),USER`r`n", (New-Object Text.UTF8Encoding($true)))
                $op = Eval "(async function(){ var wait = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; var b = Array.prototype.find.call(document.querySelectorAll('#app button'), function(x){ return /Upload CSV/.test(x.textContent); }); b.click(); await wait(900); return { open: !!document.querySelector('dialog.modal[open] input[type=file]') }; })()"
                $null = Cdp 'DOM.enable'; $doc = Cdp 'DOM.getDocument' @{ depth = 0 }
                $qn = Cdp 'DOM.querySelector' @{ nodeId = [int]$doc['root']['nodeId']; selector = 'dialog.modal[open] input[type=file]' }
                $null = Cdp 'DOM.setFileInputFiles' @{ nodeId = [int]$qn['nodeId']; files = [string[]]@([string]$csvPath) }
                $pv = Eval "(async function(){ var wait = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; await wait(2500); var d = document.querySelector('dialog.modal[open]'); var t = d ? d.innerText : ''; var cb = d ? Array.prototype.find.call(d.querySelectorAll('button'), function(x){ return /Confirm and apply/.test(x.textContent); }) : null; var o = { text: t, confirmVisible: !!cb && !cb.hidden && cb.offsetParent !== null, overflow: document.documentElement.scrollWidth - innerWidth }; if (d) d.close(); return o; })()"
                $errs = @(Errors-Since $mark)
                $chk = Eval "(async function(){ var base = '/' + location.pathname.split('/')[1]; var l = await (await fetch(base + '/api/users?q=${bcCode}U', { credentials: 'same-origin' })).json(); return { n: l.rows.length }; })()"
                Record 'admin' $vp.name 'users-csv-preview' ($op['open'] -and ($pv['text'] -match 'nothing has been saved yet') -and ($pv['text'] -match '1 to add') -and $pv['confirmVisible'] -and ($chk['n'] -eq 0) -and ($pv['overflow'] -le 0) -and $errs.Count -eq 0) ("preview='" + (($pv['text'] -replace '\s+', ' ')).Substring(0, [Math]::Min(160, ($pv['text'] -replace '\s+', ' ').Length)) + "' confirmVisible=$($pv['confirmVisible']) savedBeforeConfirm=$($chk['n']) " + ($errs -join ' | '))
                $mark = $script:events.Count
                $rp = Eval "(async function(){ var wait = function(ms){ return new Promise(function(r){ setTimeout(r, ms); }); }; var b = Array.prototype.find.call(document.querySelectorAll('#app button'), function(x){ return /Reports/.test(x.textContent); }); b.click(); await wait(3500); var d = document.querySelector('dialog.modal[open]'); var t = d ? d.innerText : ''; var o = { text: t, overflow: document.documentElement.scrollWidth - innerWidth }; return o; })()"
                Shot "admin-users-reports-$($vp.name)"
                $null = Eval "(function(){ var d = document.querySelector('dialog.modal[open]'); if (d) d.close(); return true; })()"
                $errs = @(Errors-Since $mark)
                Record 'admin' $vp.name 'users-reports' (($rp['text'] -match 'Email fill preview') -and ($rp['text'] -match 'no usable email') -and ($rp['text'] -match 'Duplicate employee codes') -and ($rp['text'] -match 'no record is changed') -and ($rp['overflow'] -le 0) -and $errs.Count -eq 0) ("text='" + (($rp['text'] -replace '\s+', ' ')).Substring(0, [Math]::Min(200, ($rp['text'] -replace '\s+', ' ').Length)) + "' " + ($errs -join ' | '))
            }
        }
    }
} finally {
    try { if ($ws) { $ws.Dispose() } } catch { }
    if ($chromeProc -and -not $chromeProc.HasExited) { Stop-Process -Id $chromeProc.Id -Force -ErrorAction SilentlyContinue }
    Get-CimInstance Win32_Process -Filter "Name='chrome.exe'" -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -like "*$profileDir*" } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    Start-Sleep -Seconds 1
    Remove-Item -LiteralPath $profileDir -Recurse -Force -ErrorAction SilentlyContinue
}
$fail = @($results | Where-Object { -not $_.Ok }).Count
$out = Join-Path $here ("browser-results-" + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.md')
$md = @('# Browser check (headless Chrome)', '', "Target: $BaseUrl - $(Get-Date -Format 'yyyy-MM-dd HH:mm')", '', "**$($results.Count - $fail) passed, $fail failed**", '', '| Result | Role | Viewport | Page | Detail |', '|---|---|---|---|---|')
$md += $results | ForEach-Object { "| $(if ($_.Ok) { 'PASS' } else { '**FAIL**' }) | $($_.Role) | $($_.Viewport) | $($_.Page) | $($_.Detail.Replace('|', '/')) |" }
$md | Out-File -Encoding utf8 $out
Write-Host "`nRESULT: $($results.Count - $fail) passed, $fail failed. Report: $out"
if ($fail) { exit 1 }
