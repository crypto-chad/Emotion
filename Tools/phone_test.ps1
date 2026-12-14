<#
Installs a CI debug build on the user's phone over wireless adb and runs the Emotion debug tests.
See CLAUDE.md ("Testing on the phone") for when and how to use it.

  powershell -ExecutionPolicy Bypass -File Tools/phone_test.ps1                       # build of HEAD, run accounts+auth+prepared
  powershell -ExecutionPolicy Bypass -File Tools/phone_test.ps1 -Tests auth,ref
  powershell -ExecutionPolicy Bypass -File Tools/phone_test.ps1 -SkipInstall          # test what's installed now
  powershell -ExecutionPolicy Bypass -File Tools/phone_test.ps1 -Device 192.168.0.114:39105   # only if discovery fails

The phone is found on the Wi-Fi by itself (adb mDNS discovery, needs platform-tools 31+).

Exit codes: 0 tests ran (read the EMOTION_TEST lines), 2 phone not found (Wireless debugging off or
phone on another Wi-Fi: ask the user), 3 no CI build for the commit,
4 install failed, 5 a test reported FAIL or gave no result in -TestTimeout seconds (TIMEOUT).
#>
param(
    [string]$Device,
    [string]$Commit = 'HEAD',
    [string[]]$Tests = @('accounts', 'auth', 'prepared'),
    [switch]$SkipInstall,
    [int]$WaitSeconds = 8,
    [int]$TestTimeout = 30
)
$ErrorActionPreference = 'Continue'
# With -File, "a,b" arrives as one string.
$Tests = @($Tests | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$repo = 'crypto-chad/Emotion'
$pkg = 'org.telegram.messenger.beta'
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
$gh = 'C:\Program Files\GitHub CLI\gh.exe'
if (-not (Test-Path $gh)) { $gh = 'gh' }
$deviceFile = Join-Path $env:LOCALAPPDATA 'emotion-phone-device.txt'

# --- connect ---------------------------------------------------------------
function Test-Device([string]$d) {
    if (-not $d) { return $false }
    if ((& $adb -s $d get-state 2>$null) -eq 'device') { return $true }
    & $adb connect $d 2>$null | Out-Null
    return ((& $adb -s $d get-state 2>$null) -eq 'device')
}

& $adb start-server 2>$null | Out-Null
$candidates = @()
if ($Device) { $candidates += $Device }
# The paired phone announces its current address on the Wi-Fi (mDNS), even after its port changed.
for ($i = 0; $i -lt 5 -and -not $Device; $i++) {
    $found = & $adb mdns services 2>$null | Select-String '_adb-tls-connect\._tcp\s+(\S+:\d+)' | ForEach-Object { $_.Matches[0].Groups[1].Value }
    if ($found) { $candidates += $found; break }
    Start-Sleep -Seconds 2
}
if (Test-Path $deviceFile) { $candidates += (Get-Content $deviceFile -TotalCount 1).Trim() }
$Device = $candidates | Where-Object { $_ } | Select-Object -Unique | Where-Object { Test-Device $_ } | Select-Object -First 1
if (-not $Device) {
    Write-Output "PHONE: not found on the Wi-Fi. Ask the user to check the phone is on the same Wi-Fi as the laptop with Settings > Developer options > Wireless debugging turned on. If it still isn't found, ask for ""IP address & Port"" from that screen and pass -Device."
    exit 2
}
Set-Content -Path $deviceFile -Value $Device -Encoding ascii
Write-Output "PHONE: connected to $Device"

function Get-InstalledVersionCode {
    $line = & $adb -s $Device shell "dumpsys package $pkg | grep -m1 versionCode" 2>$null
    if ("$line" -match 'versionCode=(\d+)') { return [int]$Matches[1] }
    return 0
}

# --- install ---------------------------------------------------------------
if (-not $SkipInstall) {
    $sha = (git rev-parse $Commit).Trim()
    Write-Output "BUILD: looking for the CI build of $sha"
    $run = $null
    for ($i = 0; $i -lt 3 -and -not $run; $i++) {
        $runs = & $gh run list -R $repo --workflow build-debug-apk.yml --commit $sha --limit 1 --json databaseId,number,status,conclusion | ConvertFrom-Json
        if ($runs) { $run = $runs[0] } else { Start-Sleep -Seconds 20 }
    }
    if (-not $run) {
        Write-Output "BUILD: no CI run for $sha. CI builds pushes to master; for another branch run: gh workflow run build-debug-apk.yml --ref <branch>"
        exit 3
    }
    if ($run.status -ne 'completed') {
        Write-Output "BUILD: waiting for CI run $($run.number) (about 4 min)"
        & $gh run watch $run.databaseId -R $repo --interval 30 --exit-status | Out-Null
        $run = & $gh run view $run.databaseId -R $repo --json databaseId,number,status,conclusion | ConvertFrom-Json
    }
    if ($run.conclusion -ne 'success') { Write-Output "BUILD: CI run $($run.number) ended $($run.conclusion). See: gh run view $($run.databaseId) -R $repo --log-failed"; exit 3 }

    $expected = $run.number * 10 + 9
    $installed = Get-InstalledVersionCode
    if ($installed -eq $expected) {
        Write-Output "INSTALL: build-$($run.number) is already installed"
    } else {
        if ($installed -gt $expected) {
            Write-Output "INSTALL: the phone has a newer build ($installed > $expected); installing the older one over it"
        }
        $dir = Join-Path $env:TEMP ("emotion-apk-" + $run.number)
        New-Item -ItemType Directory -Force $dir | Out-Null
        & $gh release download "build-$($run.number)" -R $repo -D $dir -p '*.apk' --clobber
        $apk = Get-ChildItem $dir -Filter *.apk | Select-Object -First 1
        & $adb -s $Device shell input keyevent KEYCODE_WAKEUP | Out-Null
        $flags = @('install', '-r')
        if ($installed -gt $expected) { $flags += '-d' }
        & $adb -s $Device @flags $apk.FullName | Write-Output
        Remove-Item -Recurse -Force $dir
        $installed = Get-InstalledVersionCode
        if ($installed -ne $expected) {
            Write-Output "INSTALL: failed, the phone has versionCode $installed, expected $expected. If it says VERIFICATION_FAILURE the phone is probably locked: ask the user to unlock it (or tap 'Install anyway')."
            exit 4
        }
        Write-Output "INSTALL: build-$($run.number) installed"
    }
}

# --- tests -----------------------------------------------------------------
Write-Output "APP: versionCode $(Get-InstalledVersionCode)"
& $adb -s $Device logcat -c
& $adb -s $Device shell input keyevent KEYCODE_WAKEUP | Out-Null
# Not `monkey`: it can inject a screen rotation, which turns the user's auto-rotate on.
$launcher = (& $adb -s $Device shell cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $pkg | Select-Object -Last 1).Trim()
& $adb -s $Device shell am start -n $launcher 2>&1 | Out-Null
Start-Sleep -Seconds $WaitSeconds
$failed = $false
foreach ($t in $Tests) {
    $name, $account = $t.Split(':')
    $extra = @()
    if ($account) { $extra = @('--ei', 'account', $account) }
    & $adb -s $Device logcat -c
    & $adb -s $Device shell am broadcast -n "$pkg/org.telegram.emotion.EmotionTestReceiver" -a org.telegram.emotion.TEST --es test $name @extra | Out-Null
    # Wait for this test's final line (anything but START), up to $TestTimeout seconds.
    $deadline = (Get-Date).AddSeconds($TestTimeout)
    $done = $false
    do {
        Start-Sleep -Seconds 2
        $lines = @(& $adb -s $Device logcat -d -s EmotionTest:I | Where-Object { $_ -match 'EMOTION_TEST' })
        $done = [bool]($lines | Where-Object { $_ -match "test=$name status=(PASS|FAIL|DONE)" })
    } while (-not $done -and (Get-Date) -lt $deadline)
    $lines | ForEach-Object { Write-Output ($_ -replace '^.*?EMOTION_TEST', 'EMOTION_TEST') }
    if (-not $done) {
        $failed = $true
        if (-not $lines) {
            Write-Output "EMOTION_TEST test=$name status=TIMEOUT | nothing logged in $TestTimeout s: build older than the test receiver, app crashed (adb logcat -d -b crash), or app not open"
        } else {
            Write-Output "EMOTION_TEST test=$name status=TIMEOUT | started but no result in $TestTimeout s"
        }
    }
    if ($lines -match 'status=FAIL') { $failed = $true }
}
if ($failed) { exit 5 }
exit 0
