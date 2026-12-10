# 在手机上以 shell（adb，uid 2000）身份拉起「虚拟麦克风注入器」守护进程。
#
# 不需要 root，也不需要 Shizuku：只要手机开了「USB 调试」并用数据线连到这台电脑。
# 守护进程会注册 AOSP 的 injector 混音（替换录音源），然后在 127.0.0.1:19120 上等本 App 连接；
# 本 App 把 V2 处理后的 PCM 写进这个 socket，直播伴侣（VOICE_COMMUNICATION / MIC 采集者）
# 听到的就是处理后的声音。手机重启前一直有效。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File tools\start_injector.ps1
#   powershell -ExecutionPolicy Bypass -File tools\start_injector.ps1 -Stop
#   powershell -ExecutionPolicy Bypass -File tools\start_injector.ps1 -Adb D:\path\adb.exe
param(
    [string]$Adb = "",
    [string]$Serial = "",
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'
$package = 'com.vsoundcard.app'
$helper = 'com.vsoundcard.app.shell.ShellAudioMain'
$logFile = '/data/local/tmp/vsc-daemon.log'
$NL = [char]10

# 直接运行 .ps1 时窗口会一闪而过；.bat 会设 VSC_NO_PAUSE 跳过这一段。
function Finish {
    param([int]$Code)
    if (-not $env:VSC_NO_PAUSE) {
        Write-Host ""
        Read-Host "按回车键关闭窗口" | Out-Null
    }
    exit $Code
}

function Resolve-Adb {
    param([string]$Explicit)
    if ($Explicit -and (Test-Path $Explicit)) { return (Resolve-Path $Explicit).Path }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        (Join-Path $PSScriptRoot '..\..\toolchain\sdk\platform-tools\adb.exe'),
        (Join-Path $PSScriptRoot '..\toolchain\sdk\platform-tools\adb.exe'),
        (Join-Path $env:USERPROFILE 'Documents\MiniMax\xn\toolchain\sdk\platform-tools\adb.exe'),
        (Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path $candidate) { return (Resolve-Path $candidate).Path }
    }
    return $null
}

$adbPath = Resolve-Adb -Explicit $Adb
if (-not $adbPath) {
    Write-Host '找不到 adb。' -ForegroundColor Red
    Write-Host '请用 -Adb 指定 adb.exe 的完整路径，例如：' -ForegroundColor Yellow
    Write-Host '  powershell -ExecutionPolicy Bypass -File start_injector.ps1 -Adb C:\path\to\adb.exe' -ForegroundColor Yellow
    Finish 1
}
Write-Host "adb: $adbPath"

$adbArgs = @()
if ($Serial) { $adbArgs += @('-s', $Serial) }

function Invoke-Adb {
    param([string[]]$Arguments)
    & $adbPath @adbArgs @Arguments
}

if ($Stop) {
    Invoke-Adb @('shell', 'pkill -f "ShellAudioMain daemon"') | Out-Null
    Write-Host '已停止注入器守护进程。' -ForegroundColor Yellow
    Finish 0
}

# 1) 设备
$devices = & $adbPath @adbArgs devices
$lines = $devices | Where-Object { $_ -match 'device$' -and $_ -notmatch 'List of devices' }
if (-not $lines) {
    Write-Host '没有检测到已授权的设备。' -ForegroundColor Red
    Write-Host '请确认：数据线已插好；手机「开发者选项 → USB 调试」已打开；' -ForegroundColor Yellow
    Write-Host '手机上弹出的「允许 USB 调试」点了「允许」（必要时勾选「一律允许」）。' -ForegroundColor Yellow
    Write-Host ""
    Write-Host ($devices -join $NL)
    Finish 1
}
if (-not $Serial -and @($lines).Count -gt 1) {
    Write-Host '检测到多台设备，请用 -Serial 指定序列号：' -ForegroundColor Yellow
    Write-Host ($lines -join $NL)
    Finish 1
}

# 2) APK 路径
$pathOutput = (Invoke-Adb @("shell", "pm path $package")) -join $NL
$apk = ($pathOutput -split $NL | Where-Object { $_ -match 'base\.apk\s*$' } | Select-Object -First 1)
if (-not $apk) {
    $apk = ($pathOutput -split $NL | Where-Object { $_ -match '^package:' } | Select-Object -First 1)
}
if (-not $apk) {
    Write-Host "手机上没有安装 $package，请先装上本 App（2.5.0 及以上）。" -ForegroundColor Red
    Finish 1
}
$apk = ($apk -replace '^package:', '').Trim()
Write-Host "APK: $apk"

# 3) 本 App 的 uid（让注入器把我们自己的录音排除在外）
$uid = -1
$uidOutput = (Invoke-Adb @("shell", "cmd package list packages -U $package")) -join $NL
if ($uidOutput -match 'uid:(\d+)') { $uid = [int]$Matches[1] }
if ($uid -lt 0) {
    $statOutput = (Invoke-Adb @('shell', "stat -c %u /data/data/$package")) -join ''
    if ($statOutput -match '(\d+)') { $uid = [int]$Matches[1] }
}
Write-Host "App uid: $uid"

# 4) 先杀掉旧的守护进程
Invoke-Adb @('shell', 'pkill -f "ShellAudioMain daemon"') | Out-Null
Start-Sleep -Milliseconds 500

# 5) 拉起
$startCommand = "CLASSPATH=$apk nohup /system/bin/app_process / $helper daemon $uid > $logFile 2>&1 &"
Invoke-Adb @("shell", $startCommand) | Out-Null
Start-Sleep -Seconds 4

$log = (Invoke-Adb @("shell", "cat $logFile")) -join $NL
if (-not $log) {
    Start-Sleep -Seconds 3
    $log = (Invoke-Adb @("shell", "cat $logFile")) -join $NL
}
Write-Host ""
Write-Host '---- 守护进程日志 ----'
Write-Host $log
Write-Host '----------------------'

if ($log -match 'VSC-DAEMON ready') {
    Write-Host ""
    Write-Host '注入器已就绪。' -ForegroundColor Green
    Write-Host '下一步：回到手机上的「虚拟声卡」App，点「检测 ADB 注入器」确认显示「已连接」，' -ForegroundColor Green
    Write-Host '然后重新「启动虚拟声卡」，再开抖音直播伴侣。' -ForegroundColor Green
    Finish 0
}

Write-Host '注入器没有起来，看上面的日志：' -ForegroundColor Red
if ($log -match 'registerAudioPolicy failed') {
    Write-Host '· registerAudioPolicy 被拒：这台 ROM 不允许 shell 注册 injector 混音，这条路走不通。' -ForegroundColor Yellow
} elseif ($log -match 'ClassNotFoundException|NoClassDefFoundError') {
    Write-Host '· 类没加载到：APK 路径可能不对，或手机上的 App 版本太旧（需要 2.5.0 及以上）。' -ForegroundColor Yellow
} elseif (-not $log) {
    Write-Host '· 日志是空的：app_process 没起来，确认手机上的 App 是 2.5.0 及以上，并重试。' -ForegroundColor Yellow
}
Finish 1
