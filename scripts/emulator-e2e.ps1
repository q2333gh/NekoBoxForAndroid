param(
    [string]$Avd = 'bgfreeze-a16',
    [string]$Serial = 'emulator-5554',
    [string]$AndroidSdk = 'C:\Users\12531\AppData\Local\Android\Sdk',
    [string]$JdkHome = 'C:\Users\12531\AppData\Local\jdk17\jdk-17.0.21.1+2',
    [string]$NbxRepo = 'X:\my_workspace\nbx',
    [string]$Proxy = '',
    [string]$SeedCfgDb = '',
    [string]$SeedNetDb = '',
    [string]$Snapshot = 'nbx-e2e-base',
    [switch]$ColdBoot,
    [switch]$Fast,
    [switch]$FullBuild,
    [switch]$SkipBuild,
    [switch]$SkipNbxBuild,
    [switch]$KeepRunning
)

$ErrorActionPreference = 'Continue'
if (Get-Variable PSNativeCommandUseErrorActionPreference -ErrorAction SilentlyContinue) {
    $PSNativeCommandUseErrorActionPreference = $false
}
$ProgressPreference = 'SilentlyContinue'
try {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
    $OutputEncoding = [System.Text.UTF8Encoding]::new($false)
} catch { }

$repo = Split-Path -Parent $PSScriptRoot
$adb = Join-Path $AndroidSdk 'platform-tools\adb.exe'
$emulatorExe = Join-Path $AndroidSdk 'emulator\emulator.exe'
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$script:startedAt = Get-Date
$artifactDir = Join-Path (Join-Path $repo 'artifacts') (Join-Path 'emulator-e2e' $stamp)
New-Item -ItemType Directory -Force $artifactDir | Out-Null
$logFile = Join-Path $artifactDir 'pipeline.log'
$resultFile = Join-Path $artifactDir 'result.json'

$script:steps = [System.Collections.Generic.List[object]]::new()
$script:startedEmulator = $false
$script:failed = $false
$script:errorMessage = ''
$script:lastNbxOutput = ''

function Log([string]$msg) {
    $line = "[{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $msg
    Write-Host $line
    Add-Content -Path $logFile -Value $line -Encoding utf8
}

function Step([string]$name, [scriptblock]$body) {
    Log "=== STEP: $name ==="
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    & $body
    $sw.Stop()
    $script:steps.Add([ordered]@{ name = $name; ok = $true; ms = [int]$sw.ElapsedMilliseconds })
    Log "=== OK: $name ($([int]$sw.ElapsedMilliseconds) ms) ==="
}

function Assert([bool]$cond, [string]$message) {
    if (-not $cond) {
        $script:lastNbxOutput | Out-File -FilePath (Join-Path $artifactDir 'last-output.txt') -Encoding utf8 -ErrorAction SilentlyContinue
        throw "Assertion failed: $message"
    }
}

function Invoke-Adb {
    [CmdletBinding(PositionalBinding = $false)]
    param(
        [Parameter(Position = 0, ValueFromRemainingArguments = $true)][string[]]$AdbArgs,
        [switch]$AllowFail
    )
    $out = & $adb -s $Serial @AdbArgs 2>&1
    $code = $LASTEXITCODE
    $text = ($out | ForEach-Object { "$_" }) -join "`n"
    if (-not $AllowFail -and $code -ne 0) {
        throw "adb $($AdbArgs -join ' ') failed (exit $code):`n$text"
    }
    return [pscustomobject]@{ Code = $code; Text = $text }
}

function Adb-Shell([string]$cmd, [switch]$AllowFail) {
    $r = Invoke-Adb shell $cmd -AllowFail:$AllowFail
    return $r
}

function Quote-Sh([string]$s) {
    return "'" + ($s -replace "'", "'\''") + "'"
}

function Invoke-Nbx {
    [CmdletBinding(PositionalBinding = $false)]
    param(
        [Parameter(Position = 0, ValueFromRemainingArguments = $true)][string[]]$NbxArgs,
        [switch]$AllowFail,
        [string]$TokenFile = '/data/local/tmp/nbx-test/token',
        [string]$ConfigFile = '/data/local/tmp/nbx-test/rules.json'
    )
    $quoted = ($NbxArgs | ForEach-Object { Quote-Sh $_ }) -join ' '
    $cmd = "export NBX_CONFIG=$ConfigFile NBX_TOKEN_FILE=$TokenFile; /data/local/tmp/nbx-test/nbx $quoted; ec=`$?; echo NBX_EXIT:`$ec"
    $r = Adb-Shell $cmd -AllowFail:$true
    $script:lastNbxOutput = $r.Text
    $text = $r.Text
    $exit = 1
    $lines = New-Object System.Collections.Generic.List[string]
    foreach ($line in ($text -split "`n")) {
        if ($line -match '^NBX_EXIT:(\d+)\s*$') {
            $exit = [int]$Matches[1]
        } else {
            $lines.Add($line.TrimEnd("`r"))
        }
    }
    $clean = ($lines -join "`n").Trim()
    Log "nbx $($NbxArgs -join ' ') -> exit=$exit"
    if ($clean.Length -le 4000) { Log $clean } else { Log ($clean.Substring(0, 4000) + "`n...<truncated>") }
    if (-not $AllowFail -and $exit -ne 0) {
        throw "nbx $($NbxArgs -join ' ') failed (exit $exit):`n$clean"
    }
    return [pscustomobject]@{ Code = $exit; Text = $clean }
}

function Invoke-NbxJson {
    [CmdletBinding(PositionalBinding = $false)]
    param(
        [Parameter(Position = 0, ValueFromRemainingArguments = $true)][string[]]$NbxArgs,
        [switch]$AllowFail,
        [string]$TokenFile = '/data/local/tmp/nbx-test/token'
    )
    $r = Invoke-Nbx @NbxArgs --json -TokenFile $TokenFile -AllowFail:$AllowFail
    $json = $null
    try { $json = $r.Text | ConvertFrom-Json -Depth 30 } catch { }
    return [pscustomobject]@{ Code = $r.Code; Text = $r.Text; Json = $json }
}

function Wait-Until {
    param([scriptblock]$Condition, [int]$TimeoutSec, [string]$Description, [int]$SleepMs = 500)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
        try { if (& $Condition) { return $true } } catch { }
        Start-Sleep -Milliseconds $SleepMs
    }
    return $false
}

function Ensure-Emulator {
    $devices = (& $adb devices) -join "`n"
    if ($devices -notmatch [regex]::Escape("$Serial`tdevice")) {
        $snapshotDir = Join-Path $env:USERPROFILE ".android\avd\$Avd.avd\snapshots\$Snapshot"
        $useSnapshot = (-not $ColdBoot) -and (Test-Path (Join-Path $snapshotDir 'ram.bin'))
        $emuArgs = @(
            '-avd', $Avd, '-port', ($Serial -replace 'emulator-', ''),
            '-no-audio', '-no-boot-anim', '-gpu', 'swiftshader_indirect', '-no-window',
            '-no-snapshot-save'
        )
        if ($useSnapshot) {
            # Read-only snapshot boot: fast boot, changes go to a temporary overlay and are discarded;
            # the baseline snapshot/disk images are not rewritten (avoids ~2.5GB writes per run).
            Log "Starting emulator AVD=$Avd from snapshot $Snapshot (read-only, no snapshot save) ..."
            $emuArgs += @('-read-only', '-snapshot', $Snapshot, '-no-snapshot-update-time')
        } else {
            if (-not $ColdBoot) {
                Log "Snapshot '$Snapshot' not found; cold-booting AVD=$Avd (snapshot save disabled) ..."
            } else {
                Log "Starting emulator AVD=$Avd (cold boot, snapshot save disabled) ..."
            }
            $emuArgs += @('-no-snapshot-load')
        }
        $emuOut = Join-Path $artifactDir 'emulator.out'
        $emuErr = Join-Path $artifactDir 'emulator.err'
        Start-Process -FilePath $emulatorExe -ArgumentList $emuArgs -RedirectStandardOutput $emuOut -RedirectStandardError $emuErr | Out-Null
        $script:startedEmulator = $true
    } else {
        Log "Using existing emulator $Serial"
    }
    $ok = Wait-Until -TimeoutSec 180 -Description 'emulator boot' -Condition {
        $d = (& $adb devices) -join "`n"
        if ($d -notmatch [regex]::Escape("$Serial`tdevice")) { return $false }
        $b = (& $adb -s $Serial shell getprop sys.boot_completed 2>$null) -join ''
        return ($b.Trim() -eq '1')
    }
    Assert $ok "emulator did not boot in 180s"
    # adb root (userdebug emulator)
    & $adb -s $Serial root | Out-Null
    Start-Sleep -Seconds 2
    & $adb -s $Serial wait-for-device | Out-Null
    $id = (Adb-Shell 'id').Text
    Log "adb shell id: $id"
    Assert ($id -match 'uid=0\(root\)') "adb root not available (id=$id)"
    Assert (Wait-Until -TimeoutSec 60 -Condition {
        $b = (Adb-Shell 'getprop sys.boot_completed').Text.Trim(); return $b -eq '1'
    }) "emulator not ready after adb root"
}

function Install-Apk([string]$apkPath, [string]$cfgDb, [string]$netDb) {
    Log "Installing APK: $apkPath"
    $r = & $adb -s $Serial install -r $apkPath 2>&1
    $text = ($r | ForEach-Object { "$_" }) -join "`n"
    Log $text
    if ($LASTEXITCODE -ne 0) {
        if ($text -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|signatures do not match') {
            Log "Signature mismatch; uninstalling old app (data will be reseeded)"
            & $adb -s $Serial uninstall moe.nb4a | Out-Null
            & $adb -s $Serial install $apkPath | Out-Null
            Assert ($LASTEXITCODE -eq 0) "APK install failed"
        } else {
            throw "APK install failed: $text"
        }
    }

    if ($cfgDb -and $netDb) {
        Assert (Test-Path $cfgDb) "Seed cfg db not found: $cfgDb"
        Assert (Test-Path $netDb) "Seed net db not found: $netDb"
        Log "Seeding NekoBox databases from $cfgDb / $netDb"
        & $adb -s $Serial shell am force-stop moe.nb4a | Out-Null
        & $adb -s $Serial push $cfgDb /data/local/tmp/nbx-seed-cfg.db | Out-Null
        & $adb -s $Serial push $netDb /data/local/tmp/nbx-seed-net.db | Out-Null
        $seedCmd = @'
set -e
d=/data/user/0/moe.nb4a/databases
mkdir -p "$d"
uid=$(stat -c %u /data/user/0/moe.nb4a 2>/dev/null || echo 0)
gid=$(stat -c %g /data/user/0/moe.nb4a 2>/dev/null || echo 0)
cat /data/local/tmp/nbx-seed-cfg.db > "$d/configuration.db"
cat /data/local/tmp/nbx-seed-net.db > "$d/sager_net.db"
: > "$d/configuration.db-journal"
: > "$d/sager_net.db-journal"
if [ -n "$uid" ] && [ "$uid" != "0" ]; then chown "$uid:$gid" "$d"/*; fi
restorecon -R "$d" 2>/dev/null || true
'@
        $seedCmd = $seedCmd -replace "`r`n", "`n"
        $seedFile = Join-Path $artifactDir 'seed.sh'
        [System.IO.File]::WriteAllText($seedFile, $seedCmd, [System.Text.UTF8Encoding]::new($false))
        & $adb -s $Serial push $seedFile /data/local/tmp/nbx-seed.sh | Out-Null
        $sr = Adb-Shell 'sh /data/local/tmp/nbx-seed.sh'
        Log $sr.Text
    }
}

function Approve-VpnIfNeeded {
    $top = (Adb-Shell 'dumpsys activity activities | grep -E "topResumedActivity" | head -1').Text
    if ($top -match 'vpndialogs') {
        Log "VPN confirm dialog detected; tapping OK"
        $xml = (Adb-Shell 'uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml').Text
        if ($xml -match 'text="OK"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $cx = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
            $cy = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
            Adb-Shell "input tap $cx $cy" | Out-Null
            Start-Sleep -Seconds 1
            return $true
        }
    }
    return $false
}

function Ensure-VpnRunning {
    $up = (Adb-Shell 'ip -4 addr show tun0 2>/dev/null' -AllowFail).Text -match 'inet '
    if ($up) { return }
    Log "Starting NekoBox VPN via QuickEnableShortcut"
    Adb-Shell 'am start -n moe.nb4a/io.nekohasekai.sagernet.ui.QuickEnableShortcut' | Out-Null
    $ok = Wait-Until -TimeoutSec 25 -Condition {
        if (Approve-VpnIfNeeded) { return $false }
        $txt = (Adb-Shell 'ip -4 addr show tun0 2>/dev/null' -AllowFail).Text
        return ($txt -match 'inet ')
    } -SleepMs 700
    if (-not $ok) {
        # one more attempt: open main activity and click Connect via UI if possible
        $ui = (Adb-Shell 'dumpsys activity activities | grep topResumedActivity').Text
        Log "VPN not up, top=$ui"
        throw "NekoBox VPN did not come up (tun0 missing). Check VPN consent/profile in AVD."
    }
    Log "VPN is up: $((Adb-Shell 'ip -4 addr show tun0 | head -3').Text)"
}

function Get-TunIdentity {
    return (Adb-Shell 'ip -o addr show tun0 2>/dev/null').Text.Trim()
}

function Get-BgPid {
    $t = (Adb-Shell "ps -A | grep 'moe.nb4a:bg' | awk '{print `$2}'").Text.Trim()
    return $t
}

function Get-DeviceTunIdentity {
    return (Adb-Shell 'ip -o -4 addr show tun0' -AllowFail).Text.Trim()
}

function Extract-Ip([string]$text) {
    $m = [regex]::Match($text, '\b(?:\d{1,3}\.){3}\d{1,3}\b')
    if ($m.Success) { return $m.Value }
    return $null
}

function Get-UiXml {
    return (Adb-Shell 'uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1; cat /sdcard/window_dump.xml' -AllowFail).Text
}

function Probe([string]$url, [string]$proxy) {
    $args = @('probe', $url)
    if ($proxy) { $args += @('--proxy', $proxy) }
    $last = $null
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        $r = Invoke-Nbx @args -AllowFail
        if ($r.Code -eq 0) { return $r.Text.Trim() }
        $last = $r
        Start-Sleep -Seconds 1
    }
    throw "probe $url failed after retries: $($last.Text)"
}

# ============================= MAIN =============================
try {
    Log "artifact dir: $artifactDir"

    Step 'build-android-apk' {
        if ($SkipBuild) {
            $script:apkPath = Get-ChildItem (Join-Path $repo 'app\build\outputs\apk\oss\release') -Filter '*-x86_64.apk' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
            Assert ($script:apkPath -and (Test-Path $script:apkPath)) "skip-build but no existing x86_64 APK"
            Log "Using existing APK: $script:apkPath"
            return
        }
        Assert (Test-Path (Join-Path $JdkHome 'bin\java.exe')) "JDK17 not found: $JdkHome"
        $env:JAVA_HOME = $JdkHome
        $env:Path = "$JdkHome\bin;$env:Path"
        if ($Proxy) {
            $env:GRADLE_OPTS = "-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7897 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897"
            $env:HTTPS_PROXY = $Proxy
            $env:HTTP_PROXY = $Proxy
        }
        $env:BUILD_PLUGIN = 'none'
        $env:KEYSTORE_PASS = 'android'
        $env:ALIAS_NAME = 'androiddebugkey'
        $env:ALIAS_PASS = 'android'
        $localProps = Join-Path $repo 'local.properties'
        if (-not (Test-Path $localProps)) {
            $sdkEscaped = $AndroidSdk.Replace('\', '\\')
            [System.IO.File]::WriteAllText($localProps, "sdk.dir=$sdkEscaped`n", [System.Text.UTF8Encoding]::new($false))
        }
        Assert (Test-Path (Join-Path $repo 'app\libs\libcore.aar')) "app/libs/libcore.aar missing (download libcore-aar artifact first)"
        $gradleLog = Join-Path $artifactDir 'gradle.log'
        $gradleArgs = @('app:assembleOssRelease', '--daemon', '--build-cache')
        if ($FullBuild) {
            Remove-Item Env:NBX_ONLY_ABI -ErrorAction SilentlyContinue
            Remove-Item Env:nkmr_minify -ErrorAction SilentlyContinue
        } else {
            # Fast local iteration profile: x86_64 only, skip minify/shrink + lintVital.
            # Release/CI still performs the full 4-ABI minified + lint build.
            $env:NBX_ONLY_ABI = 'x86_64'
            $env:nkmr_minify = '0'
            $gradleArgs += @(
                '-x', 'lintVitalAnalyzeOssRelease',
                '-x', 'lintVitalReportOssRelease',
                '-x', 'lintVitalOssRelease',
                '-x', 'generateOssReleaseLintVitalReportModel'
            )
        }
        Push-Location $repo
        try {
            & .\gradlew.bat @gradleArgs 2>&1 | Tee-Object -FilePath $gradleLog | Select-Object -Last 20 | ForEach-Object { Log "$_" }
            Assert ($LASTEXITCODE -eq 0) "gradle assembleOssRelease failed"
        } finally {
            Pop-Location
            if (-not $FullBuild) {
                Remove-Item Env:NBX_ONLY_ABI -ErrorAction SilentlyContinue
                Remove-Item Env:nkmr_minify -ErrorAction SilentlyContinue
            }
        }
        $script:apkPath = Get-ChildItem (Join-Path $repo 'app\build\outputs\apk\oss\release') -Filter '*-x86_64.apk' | Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
        Assert (Test-Path $script:apkPath) "x86_64 APK not found after build"
        Log "APK: $script:apkPath ($((Get-Item $script:apkPath).Length) bytes)"
    }

    Step 'build-nbx-rust' {
        if ($SkipNbxBuild) {
            $script:nbxBin = Join-Path $NbxRepo 'target\x86_64-linux-android\release\nbx'
            Assert (Test-Path $script:nbxBin) "skip-nbx-build but nbx binary missing: $script:nbxBin"
            return
        }
        $ndkBin = Join-Path $AndroidSdk 'ndk\27.2.12479018\toolchains\llvm\prebuilt\windows-x86_64\bin'
        $linker = Join-Path $ndkBin 'x86_64-linux-android35-clang.cmd'
        Assert (Test-Path $linker) "NDK clang linker not found: $linker"
        $env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER = $linker
        $cargoLog = Join-Path $artifactDir 'cargo-nbx.log'
        Push-Location $NbxRepo
        try {
            & cargo build --release --target x86_64-linux-android 2>&1 | Tee-Object -FilePath $cargoLog | Select-Object -Last 10 | ForEach-Object { Log "$_" }
            Assert ($LASTEXITCODE -eq 0) "cargo build nbx failed"
        } finally { Pop-Location }
        $script:nbxBin = Join-Path $NbxRepo 'target\x86_64-linux-android\release\nbx'
        Assert (Test-Path $script:nbxBin) "nbx binary not found: $($script:nbxBin)"
        Log "nbx: $($script:nbxBin) ($((Get-Item $script:nbxBin).Length) bytes)"
    }

    Ensure-Emulator

    Step 'install-apk-and-seed' {
        Install-Apk $script:apkPath $SeedCfgDb $SeedNetDb
        # verify package + db has profiles
        $ver = (Adb-Shell 'dumpsys package moe.nb4a | grep versionName | head -1').Text.Trim()
        Log "Installed: $ver"
        $cnt = (Adb-Shell "sqlite3 /data/user/0/moe.nb4a/databases/sager_net.db 'select count(*) from proxy_entities;'").Text.Trim()
        Log "profile count: $cnt"
        Assert ([int]$cnt -gt 0) "NekoBox DB has no profiles; pass -SeedCfgDb/-SeedNetDb on a fresh AVD"
    }

    Step 'start-vpn-and-token' {
        Ensure-VpnRunning
        $token = ''
        $ok = Wait-Until -TimeoutSec 15 -Condition {
            $script:tokenText = (Adb-Shell 'cat /data/user/0/moe.nb4a/files/control.token 2>/dev/null').Text.Trim()
            return $script:tokenText.Length -ge 32
        }
        Assert $ok "control.token not found (new APK installed? VPN started?)"
        $token = $script:tokenText
        Log "control.token length: $($token.Length)"
        [System.IO.File]::WriteAllText((Join-Path $artifactDir 'token.txt'), $token, [System.Text.UTF8Encoding]::new($false))

        # Verify control API listens on loopback only
        $ss = (Adb-Shell 'ss -ltnp 2>/dev/null | grep 19090 || netstat -ltnp 2>/dev/null | grep 19090 || true').Text
        Log "listen 19090: $ss"
        Assert ($ss -match '127\.0\.0\.1\]:?19090|127\.0\.0\.1:19090') "control API not listening on loopback 127.0.0.1:19090"
        Assert ($ss -notmatch '0\.0\.0\.0:19090|\[::\]:19090|\*:19090') "control API must not listen on all interfaces"

        $mixedOk = Wait-Until -TimeoutSec 15 -Condition {
            $l = (Adb-Shell 'ss -ltn 2>/dev/null | grep 2080' -AllowFail).Text
            return ($l -match ':2080')
        } -SleepMs 300
        Assert $mixedOk "mixed port 2080 did not become ready"
    }

    Step 'prepare-nonroot-test-env' {
        & $adb -s $Serial unroot | Out-Null
        Start-Sleep -Seconds 2
        & $adb -s $Serial wait-for-device | Out-Null
        $id = (Adb-Shell 'id').Text
        Log "after unroot id: $id"
        Assert ($id -match 'uid=2000\(shell\)') "adb shell is not non-root uid 2000 (id=$id)"
        Adb-Shell 'rm -rf /data/local/tmp/nbx-test; mkdir -p /data/local/tmp/nbx-test' | Out-Null
        & $adb -s $Serial push $script:nbxBin /data/local/tmp/nbx-test/nbx | Out-Null
        $tokenFile = Join-Path $artifactDir 'device-token.txt'
        [System.IO.File]::WriteAllText($tokenFile, $script:tokenText, [System.Text.UTF8Encoding]::new($false))
        & $adb -s $Serial push $tokenFile /data/local/tmp/nbx-test/token | Out-Null
        $emptyCfg = '{"version":1,"whitelist":{"domains":[],"ips":[]},"blacklist":{"domains":[],"ips":[]}}'
        $emptyFile = Join-Path $artifactDir 'empty-rules.json'
        [System.IO.File]::WriteAllText($emptyFile, $emptyCfg, [System.Text.UTF8Encoding]::new($false))
        & $adb -s $Serial push $emptyFile /data/local/tmp/nbx-test/rules.json | Out-Null
        Adb-Shell 'chmod 755 /data/local/tmp/nbx-test/nbx; chmod 644 /data/local/tmp/nbx-test/token /data/local/tmp/nbx-test/rules.json' | Out-Null
        $who = Invoke-Nbx 'doctor' --json
        Assert ($who.Code -eq 0) "doctor failed: $($who.Text)"
        # Clear any stale managed rules from a previous interrupted run.
        $clean = Invoke-NbxJson apply
        Assert ($clean.Json.ok -eq $true) "cleanup apply failed: $($clean.Text)"
    }

    Step 'api-status-and-baseline-routing' {
        $st = Invoke-NbxJson status
        Assert ($st.Json.ok -eq $true) "status ok!=true"
        Assert ($st.Json.data.api_version -eq 1) "api_version != 1"
        Assert ($st.Json.data.service_state -eq 'Connected') "service_state=$($st.Json.data.service_state)"
        Assert ($st.Json.data.core_running -eq $true) "core_running != true"
        Assert ($st.Json.data.core_version -match 'sing-box: 1\.14\.0-neko-1') "unexpected core_version: $($st.Json.data.core_version)"
        Log "status: service=$($st.Json.data.service_state) core=$($st.Json.data.core_running) selected=$($st.Json.data.selected_profile_id) version=$($st.Json.data.core_version -replace "`n", ' / ')"

        $script:tunBefore = Get-DeviceTunIdentity
        $script:pidBefore = Get-BgPid
        Log "tun before: $($script:tunBefore)"
        Log "bg pid before: $($script:pidBefore)"
        Assert ($script:tunBefore.Length -gt 0) "tun0 identity empty"
        Assert ($script:pidBefore.Length -gt 0) "moe.nb4a:bg pid empty"

        $script:baselineDirect = Extract-Ip (Probe 'http://myip.ipip.net' '127.0.0.1:2080')
        $script:baselineProxy = Extract-Ip (Probe 'http://checkip.amazonaws.com' '127.0.0.1:2080')
        $script:baselineDirect2 = Extract-Ip (Probe 'http://ip.3322.net' '127.0.0.1:2080')
        Log "baseline direct=$($script:baselineDirect) direct2-via-2080=$($script:baselineDirect2) proxy=$($script:baselineProxy)"
        Assert ($script:baselineDirect -and $script:baselineProxy) "could not parse baseline IPs"
        Assert ($script:baselineDirect -ne $script:baselineProxy) "baseline direct and proxy IP are identical"
        Assert ($script:baselineDirect2 -eq $script:baselineDirect) "baseline cn domain via mixed port is not direct"

        # API auth negative check
        $badToken = Join-Path $artifactDir 'bad-token.txt'
        [System.IO.File]::WriteAllText($badToken, 'definitely-wrong-token-000000000000000000000000', [System.Text.UTF8Encoding]::new($false))
        & $adb -s $Serial push $badToken /data/local/tmp/nbx-test/bad-token | Out-Null
        $bad = Invoke-NbxJson status -TokenFile '/data/local/tmp/nbx-test/bad-token' -AllowFail
        Assert ($bad.Code -ne 0) "bad token was accepted"
        Assert ($bad.Text -match '401|unauthorized|token') "bad token error unexpected: $($bad.Text)"
        Log "bad token rejected OK"
    }

    Step 'effective-rules-runtime-order' {
        $eff = Invoke-NbxJson effective
        Assert ($eff.Json.ok -eq $true) "effective ok!=true"
        Assert ($eff.Json.data.source -eq 'core_router') "effective source != core_router: $($eff.Json.data.source)"
        $rules = @($eff.Json.data.rules)
        Assert ($rules.Count -ge 5) "effective rules count too small: $($rules.Count)"
        Assert ([int]$eff.Json.data.count -eq $rules.Count) "effective count mismatch: $($eff.Json.data.count) vs $($rules.Count)"
        $builtin = @($rules | Where-Object { $_.action -match 'hijack-dns' })
        Assert ($builtin.Count -ge 1) "no hijack-dns builtin rule in effective order"
        $script:builtinIndex = [int]$builtin[0].index
        $actions = @($rules | ForEach-Object { $_.action } | Select-Object -Unique) -join ','
        Log "effective baseline: count=$($rules.Count) firstBuiltinIndex=$($script:builtinIndex) actions=$actions"
    }

    Step 'whitelist-force-proxy' {
        $r = Invoke-NbxJson add whitelist myip.ipip.net
        Assert ($r.Json.data.added -eq $true) "add whitelist added != true"
        Assert ($r.Json.data.apply.changed -eq $true) "whitelist apply changed != true"
        Assert ($r.Json.data.apply.reloaded -eq $true) "whitelist apply reloaded != true"
        $reloadMs = [int]$r.Json.data.apply.core_reload_ms
        Log "whitelist applied, core_reload_ms=$reloadMs"
        Assert ($reloadMs -ge 0) "core_reload_ms missing"

        $tunAfter = Get-DeviceTunIdentity
        $pidAfter = Get-BgPid
        Log "tun after:  $tunAfter"
        Log "bg pid after: $pidAfter"
        Assert ($tunAfter -eq $script:tunBefore) "tun identity changed after hot reload"
        Assert ($pidAfter -eq $script:pidBefore) "bg pid changed after hot reload"

        $viaProxy = Extract-Ip (Probe 'http://myip.ipip.net' '127.0.0.1:2080')
        Log "whitelisted myip: via2080=$viaProxy expected proxy (not direct=$($script:baselineDirect))"
        Assert ($viaProxy -and $viaProxy -ne $script:baselineDirect) "whitelist not force-proxied via 2080 (got $viaProxy)"
        $stillDirect = Extract-Ip (Probe 'http://ip.3322.net' '127.0.0.1:2080')
        Assert ($stillDirect -eq $script:baselineDirect) "other CN domain no longer direct"

        $eff = Invoke-NbxJson effective
        $wlRules = @($eff.Json.data.rules | Where-Object { $_.payload -match 'myip\.ipip\.net' })
        Assert ($wlRules.Count -ge 1) "effective rules missing whitelisted myip.ipip.net"
        Assert ($wlRules[0].action -match 'proxy') "whitelisted effective action not proxy: $($wlRules[0].action)"
        $script:wlIndex = [int]$wlRules[0].index
        Assert ($script:wlIndex -gt $script:builtinIndex) "whitelisted rule appears before builtin rule"
        Log "effective whitelist: index=$($script:wlIndex) action=$($wlRules[0].action) payload=$($wlRules[0].payload)"
    }

    Step 'blacklist-force-direct' {
        $r = Invoke-NbxJson add blacklist checkip.amazonaws.com
        Assert ($r.Json.data.added -eq $true) "add blacklist added != true"
        Assert ($r.Json.data.apply.reloaded -eq $true) "blacklist apply reloaded != true"
        $tunAfter = Get-DeviceTunIdentity
        $pidAfter = Get-BgPid
        Assert ($tunAfter -eq $script:tunBefore) "tun changed after blacklist reload"
        Assert ($pidAfter -eq $script:pidBefore) "pid changed after blacklist reload"
        $viaProxy = Extract-Ip (Probe 'http://checkip.amazonaws.com' '127.0.0.1:2080')
        Log "blacklisted checkip: via2080=$viaProxy expected direct=$($script:baselineDirect)"
        Assert ($viaProxy -eq $script:baselineDirect) "blacklist not force-direct via 2080 (got $viaProxy)"

        $eff = Invoke-NbxJson effective
        $blRules = @($eff.Json.data.rules | Where-Object { $_.payload -match 'checkip\.amazonaws\.com' })
        Assert ($blRules.Count -ge 1) "effective rules missing blacklisted checkip.amazonaws.com"
        Assert ($blRules[0].action -match 'bypass|direct') "blacklisted effective action not bypass/direct: $($blRules[0].action)"
        $blIndex = [int]$blRules[0].index
        Assert ($blIndex -gt $script:wlIndex) "blacklist rule does not come after whitelist rule"
        Log "effective blacklist: index=$blIndex action=$($blRules[0].action) payload=$($blRules[0].payload)"
    }

    Step 'conflict-rejected' {
        $r = Invoke-NbxJson add blacklist myip.ipip.net -AllowFail
        Assert ($r.Code -ne 0) "conflict add should fail"
        Assert ($r.Text -match '冲突') "conflict error message missing: $($r.Text)"
        $list = Invoke-NbxJson list
        Assert (@($list.Json.whitelist.domains) -contains 'myip.ipip.net') "whitelist entry lost after conflict"
        Assert (@($list.Json.blacklist.domains) -notcontains 'myip.ipip.net') "conflicting blacklist entry was added"
    }

    Step 'full-restart-via-main-button' {
        Adb-Shell 'am start -n moe.nb4a/io.nekohasekai.sagernet.ui.MainActivity' | Out-Null
        $fabOk = Wait-Until -TimeoutSec 15 -Description 'main FAB' -Condition {
            return ((Get-UiXml) -match 'resource-id="moe\.nb4a:id/fab"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
        } -SleepMs 500
        $xml = Get-UiXml
        if (-not $fabOk -or $xml -notmatch 'resource-id="moe\.nb4a:id/fab"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $xml | Out-File -FilePath (Join-Path $artifactDir 'ui-fab-fail.xml') -Encoding utf8
            throw "main FAB not found in UI"
        }
        $fx = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
        $fy = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
        $pidBeforeRestart = Get-BgPid
        $tunBeforeRestart = Get-DeviceTunIdentity
        Log "before full restart: bg_pid=$pidBeforeRestart tun=$tunBeforeRestart fab=($fx,$fy)"
        Adb-Shell "input tap $fx $fy" | Out-Null
        $restartedOk = Wait-Until -TimeoutSec 25 -Description 'full restart via FAB' -Condition {
            $p = (Get-BgPid).Trim()
            if (-not $p -or $p -eq $pidBeforeRestart) { return $false }
            $st = Invoke-NbxJson status -AllowFail
            if (-not $st.Json -or $st.Json.ok -ne $true) { return $false }
            $d = $st.Json.data
            return ($d.service_state -eq 'Connected' -and $d.tun_up -eq $true -and $d.core_running -eq $true)
        } -SleepMs 500
        if (-not $restartedOk) {
            (Get-UiXml) | Out-File -FilePath (Join-Path $artifactDir 'ui-fab-restart-fail.xml') -Encoding utf8
            $svc = (Adb-Shell 'dumpsys activity services moe.nb4a | head -80' -AllowFail).Text
            $svc | Out-File -FilePath (Join-Path $artifactDir 'services-fab-restart-fail.txt') -Encoding utf8
            throw "full restart via FAB did not reach Connected with a new :bg process"
        }
        $pidAfterRestart = (Get-BgPid).Trim()
        $tunAfterRestart = Get-DeviceTunIdentity
        Log "after full restart: bg_pid=$pidAfterRestart tun=$tunAfterRestart"
        Assert ($pidAfterRestart -ne $pidBeforeRestart) ":bg process PID did not change after full restart"
        Assert ($tunAfterRestart.Length -gt 0) "tun0 missing after full restart"
        # Refresh baseline identities: subsequent core-hot-reload test must keep the new tun/pid.
        $script:tunBefore = $tunAfterRestart
        $script:pidBefore = $pidAfterRestart
        $eff2 = Invoke-NbxJson effective
        Assert ($eff2.Json.ok -eq $true) "effective failed after full restart"
        $rules2 = @($eff2.Json.data.rules)
        Assert (@($rules2 | Where-Object { $_.payload -match 'myip\.ipip\.net' }).Count -ge 1) "whitelist rule missing after full restart"
        Assert (@($rules2 | Where-Object { $_.payload -match 'checkip\.amazonaws\.com' }).Count -ge 1) "blacklist rule missing after full restart"
        $viaProxyAfter = Extract-Ip (Probe 'http://checkip.amazonaws.com' '127.0.0.1:2080')
        Assert ($viaProxyAfter -eq $script:baselineDirect) "blacklist direct route broken after full restart (got $viaProxyAfter)"
    }

    Step 'rules-overview-ui' {
        Adb-Shell 'am start -n moe.nb4a/io.nekohasekai.sagernet.ui.MainActivity' | Out-Null
        $size = (Adb-Shell 'wm size').Text
        if ($size -match '(\d+)x(\d+)') {
            $w = [int]$Matches[1]
            $h = [int]$Matches[2]
        } else {
            $w = 1080
            $h = 2400
        }
        Start-Sleep -Seconds 2
        # Open navigation drawer via toolbar menu button (top-left).
        Adb-Shell ("input tap {0} {1}" -f [int]($w * 0.07), [int]($h * 0.07)) | Out-Null
        $drawerOk = Wait-Until -TimeoutSec 10 -Description 'rules overview menu item' -Condition {
            return ((Get-UiXml) -match 'text="(Rules overview|规则总览)"')
        } -SleepMs 500
        if (-not $drawerOk) {
            (Get-UiXml) | Out-File -FilePath (Join-Path $artifactDir 'ui-drawer-fail.xml') -Encoding utf8
            throw "navigation drawer did not show Rules overview entry"
        }
        $xml = Get-UiXml
        if ($xml -notmatch 'text="(?:Rules overview|规则总览)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            (Get-UiXml) | Out-File -FilePath (Join-Path $artifactDir 'ui-drawer-bounds-fail.xml') -Encoding utf8
            throw "Rules overview menu bounds not found"
        }
        $tx = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
        $ty = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
        Adb-Shell "input tap $tx $ty" | Out-Null
        $overviewOk = Wait-Until -TimeoutSec 10 -Description 'rules overview top content' -Condition {
            return ((Get-UiXml) -match 'Whitelist \(force proxy\)|白名单（强制代理）')
        } -SleepMs 500
        $xml = Get-UiXml
        if (-not $overviewOk) {
            $xml | Out-File -FilePath (Join-Path $artifactDir 'ui-overview-fail.xml') -Encoding utf8
            throw "rules overview page did not open"
        }
        Assert ($xml -match 'Blacklist \(force direct\)|黑名单（强制直连）') "rules overview missing blacklist section"
        Assert ($xml -match 'China direct / abroad proxy|国内直连 / 国外代理') "rules overview missing china split section"
        Assert ($xml -match 'myip\.ipip\.net') "rules overview missing whitelist entry"
        Assert ($xml -match 'checkip\.amazonaws\.com') "rules overview missing blacklist entry"
        # Scroll to bottom to verify effective runtime order section (from AIDL -> bg box.routeRules()).
        Adb-Shell ("input swipe {0} {1} {0} {2} 300" -f [int]($w / 2), [int]($h * 0.78), [int]($h * 0.22)) | Out-Null
        Start-Sleep -Milliseconds 600
        Adb-Shell ("input swipe {0} {1} {0} {2} 300" -f [int]($w / 2), [int]($h * 0.78), [int]($h * 0.22)) | Out-Null
        Start-Sleep -Milliseconds 600
        $xmlBottom = Get-UiXml
        Assert ($xmlBottom -match 'Effective runtime order|实际生效顺序') "rules overview missing effective order section"
        Assert ($xmlBottom -match 'Hijack DNS|劫持 DNS|hijack-dns') "rules overview effective order missing hijack-dns"
        Assert ($xmlBottom -match 'port=53') "rules overview effective order missing built-in port=53 rule"
        Adb-Shell ("screencap -p /sdcard/rule_overview.png") | Out-Null
        & $adb -s $Serial pull /sdcard/rule_overview.png (Join-Path $artifactDir 'rule_overview.png') 2>&1 | Out-Null
        $xml | Out-File -FilePath (Join-Path $artifactDir 'rule-overview-top.xml') -Encoding utf8
        $xmlBottom | Out-File -FilePath (Join-Path $artifactDir 'rule-overview-bottom.xml') -Encoding utf8
        Log "rules overview UI verified; screenshot=$(Join-Path $artifactDir 'rule_overview.png')"
    }

    Step 'nodes-list-and-live-test' {
        $nodes = Invoke-NbxJson nodes
        $selected = [int]$nodes.Json.data.selected_profile_id
        $profileCount = @($nodes.Json.data.profiles).Count
        Log "nodes count=$profileCount selected=$selected"
        Assert ($profileCount -gt 0) "no profiles returned"
        Assert ($selected -gt 0) "selected_profile_id invalid"

        $single = Invoke-NbxJson nodes test --id $selected --timeout-ms 8000
        $res = @($single.Json.data.results)
        Assert ($res.Count -eq 1) "single node test result count != 1"
        Log "selected node test: id=$($res[0].id) alive=$($res[0].alive) latency=$($res[0].latency_ms) error=$($res[0].error)"
        Assert ($res[0].alive -eq $true) "selected node test not alive"

        if ($Fast) {
            Log "Fast mode: skipped nodes test --all"
        } else {
            $all = Invoke-NbxJson nodes test --all --concurrency 4 --timeout-ms 5000
            $allRes = @($all.Json.data.results)
            $liveCount = @($allRes | Where-Object { $_.alive -eq $true }).Count
            Log "all nodes test: count=$($allRes.Count) live=$liveCount elapsed=$($all.Json.data.elapsed_ms)ms"
            Assert ($allRes.Count -eq $profileCount) "all nodes test count mismatch"
            Assert ($liveCount -ge 1) "no live nodes found"
        }
    }

    Step 'core-restart-keeps-tun' {
        $r = Invoke-NbxJson core restart
        Assert ($r.Json.ok -eq $true) "core restart ok != true"
        $tunAfter = Get-DeviceTunIdentity
        $pidAfter = Get-BgPid
        Log "after core restart tun=$tunAfter pid=$pidAfter"
        Assert ($tunAfter -eq $script:tunBefore) "tun changed after explicit core restart"
        Assert ($pidAfter -eq $script:pidBefore) "pid changed after explicit core restart"
        $proxyIp = Extract-Ip (Probe 'http://icanhazip.com' '127.0.0.1:2080')
        Assert ($proxyIp -and $proxyIp -ne $script:baselineDirect) "proxy path broken after core restart (got $proxyIp)"
    }

    Step 'cleanup-rules-and-verify-baseline' {
        $r1 = Invoke-NbxJson rm whitelist myip.ipip.net
        Assert ($r1.Json.data.removed -eq $true) "rm whitelist removed != true"
        $r2 = Invoke-NbxJson rm blacklist checkip.amazonaws.com
        Assert ($r2.Json.data.removed -eq $true) "rm blacklist removed != true"
        $show = Invoke-NbxJson show
        $managedCount = @($show.Json.data.managed).Count
        Log "managed rules after cleanup: $managedCount"
        Assert ($managedCount -eq 0) "managed rules remain after cleanup"
        $tunAfter = Get-DeviceTunIdentity
        $pidAfter = Get-BgPid
        Assert ($tunAfter -eq $script:tunBefore) "tun changed after cleanup"
        Assert ($pidAfter -eq $script:pidBefore) "pid changed after cleanup"
        $directNowProxy = Extract-Ip (Probe 'http://myip.ipip.net' '127.0.0.1:2080')
        Assert ($directNowProxy -eq $script:baselineDirect) "baseline CN-via-2080 direct not restored"
        $proxyNow = Extract-Ip (Probe 'http://checkip.amazonaws.com' '127.0.0.1:2080')
        Assert ($proxyNow -and $proxyNow -ne $script:baselineDirect) "baseline proxy not restored (got $proxyNow)"
        $svcs = (Adb-Shell 'dumpsys activity services moe.nb4a | grep ServiceRecord').Text
        Log "services: $svcs"
        Assert ($svcs -notmatch 'ControlService') "unexpected ControlService"

        $eff = Invoke-NbxJson effective
        $left = @($eff.Json.data.rules | Where-Object { $_.payload -match 'myip\.ipip\.net|checkip\.amazonaws\.com' })
        Assert ($left.Count -eq 0) "effective rules still contain removed entries"
        Log "effective rules after cleanup: count=$($eff.Json.data.count)"
    }

    Log 'ALL STEPS PASSED'
} catch {
    $script:failed = $true
    $script:errorMessage = "$($_.Exception.Message)"
    Log "FAILED: $($script:errorMessage)"
    try {
        $dump = (Adb-Shell 'logcat -d -t 400 | grep -i -E "moe.nb4a|nbx-control|FATAL EXCEPTION" | tail -120' -AllowFail).Text
        $dump | Out-File -FilePath (Join-Path $artifactDir 'logcat-tail.txt') -Encoding utf8
        $svc = (Adb-Shell 'dumpsys activity services moe.nb4a | head -80' -AllowFail).Text
        $svc | Out-File -FilePath (Join-Path $artifactDir 'services.txt') -Encoding utf8
    } catch { }
} finally {
    $summary = [ordered]@{
        ok = -not $script:failed
        error = $script:errorMessage
        timestamp = $stamp
        avd = $Avd
        snapshot = if ($ColdBoot) { 'cold' } else { $Snapshot }
        fast = [bool]$Fast
        full_build = [bool]$FullBuild
        artifact_dir = $artifactDir
        steps = $script:steps
        total_ms = [int]((Get-Date) - $script:startedAt).TotalMilliseconds
        apk_path = if ($script:apkPath) { $script:apkPath } else { '' }
        apk_bytes = if ($script:apkPath -and (Test-Path $script:apkPath)) { (Get-Item $script:apkPath).Length } else { 0 }
        nbx_bytes = if ($script:nbxBin -and (Test-Path $script:nbxBin)) { (Get-Item $script:nbxBin).Length } else { 0 }
        tun_identity = if ($script:tunBefore) { $script:tunBefore } else { '' }
        bg_pid = if ($script:pidBefore) { $script:pidBefore } else { '' }
        baseline_direct = if ($script:baselineDirect) { $script:baselineDirect } else { '' }
        baseline_proxy = if ($script:baselineProxy) { $script:baselineProxy } else { '' }
    }
    ($summary | ConvertTo-Json -Depth 10) | Out-File -FilePath $resultFile -Encoding utf8
    Log "result: $resultFile"
    if (-not $KeepRunning) {
        try {
            & $adb -s $Serial emu kill 2>&1 | Out-Null
            Log "emulator stopped"
        } catch { }
    } else {
        Log "emulator kept running (pid/port $Serial)"
    }
}

if ($script:failed) { exit 1 } else { exit 0 }

