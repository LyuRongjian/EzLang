# 设备 ⇄ PC 的一键桥：导出包 → PC 翻译 → 回灌 → 端上重判。
#
# 全程不碰手机界面：ReviewActivity 是 exported 的，且调试构建支持
#   com.ezlang.extra.{GAME,IMPORT_PATH,EXPORT_PATH,RUN_COMMAND}
# 四个 extra，adb 就能完成"选中游戏 / 导入 / 导出 / 下指令"。
#
# 用法：
#   pwsh -File tools\bridge_device.ps1 -Game 0005000010104d00                       # 只把待翻清单拉回 PC
#   pwsh -File tools\bridge_device.ps1 -Game 0005000010104d00 -Model hy.gguf         # 翻完回灌并重判
#   pwsh -File tools\bridge_device.ps1 -Game ... -Done done.tsv                     # 用现成译文回灌
param(
    [Parameter(Mandatory = $true)][string]$Game,
    [string]$Model,
    [string]$Done,
    [string]$Serial,
    [string]$Adb,
    [string]$Work,
    [int]$Limit = 0,
    [switch]$SkipImport
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
if (-not $Work) { $Work = Join-Path $repo 'out\bridge' }
New-Item -ItemType Directory -Force -Path $Work | Out-Null

if (-not $Adb) {
    foreach ($c in @((Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'),
        "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe")) {
        if ($c -and (Test-Path -LiteralPath $c)) { $Adb = $c; break }
    }
    if (-not $Adb) { throw '找不到 adb，用 -Adb 指定' }
}
$adbArgs = @()
if ($Serial) { $adbArgs += @('-s', $Serial) }
function A([string[]]$a) { & $Adb @adbArgs @a }

$devs = @(A @('devices') | Select-Object -Skip 1 | Where-Object { $_ -match "`tdevice$" })
if ($devs.Count -eq 0) { throw '没有可用设备（先 adb devices 确认，或接上手机）' }
if ($devs.Count -gt 1 -and -not $Serial) { throw "多设备，用 -Serial 指定：$($devs -join ' / ')" }
"设备 $(($devs[0] -split "`t")[0])"

$pkgDir = '/sdcard/Android/data/com.ezlang/files/bridge'
$act = 'com.ezlang/.service.ReviewActivity'
$remoteIn = "$pkgDir/from_device.ltu"
$remoteOut = "$pkgDir/from_pc.ltu"
$localIn = Join-Path $Work 'from_device.ltu'
$localOut = Join-Path $Work 'from_pc.ltu'

# 服务没起时 Activity 会自己绑；这里先确保包在（没装就直接说清楚，别把错误留给后面的静默失败）
$installed = (A @('shell', 'pm', 'list', 'packages', 'com.ezlang')) -join ''
if (-not $installed) { throw '设备上没装 com.ezlang（旧包名 com.langtou 不算，改名后是另一个应用）' }
A @('shell', 'mkdir', '-p', $pkgDir) | Out-Null

# ---------- 导出 ----------
# 导出是 Activity 里另起线程写的，am start 立刻返回，所以必须轮询等文件稳定，
# 不能假装"起个 activity 就拿到包了"。
A @('shell', 'rm', '-f', $remoteIn) | Out-Null
A @('shell', 'am', 'start', '-n', $act, '--es', 'com.ezlang.extra.GAME', $Game, '--es', 'com.ezlang.extra.EXPORT_PATH', $remoteIn) | Out-Null
$prev = -1; $stable = 0
for ($i = 0; $i -lt 40; $i++) {
    Start-Sleep -Milliseconds 700
    $size = ((A @('shell', 'stat', '-c', '%s', $remoteIn)) -join '').Trim()
    if ($size -match '^\d+$' -and [int]$size -gt 0) {
        if ([int]$size -eq $prev) { $stable++ } else { $stable = 0 }
        $prev = [int]$size
        if ($stable -ge 2) { break }
    }
}
if ($prev -le 0) { throw "设备没有导出文件（游戏 $Game 在服务里不存在？看界面 toast 或先跑一次导入）" }
A @('pull', $remoteIn, $localIn) | Out-Null
"拉回 $localIn ($prev 字节)"

# ---------- PC ----------
$bridge = Join-Path $repo 'tools\pc_bridge.ps1'
$ba = @('-Bundle', $localIn, '-Out', $localOut, '-Pending', (Join-Path $Work 'pending.tsv'))
if ($Model) { $ba += @('-Model', $Model) }
if ($Done) { $ba += @('-Done', $Done) }
if ($Limit -gt 0) { $ba += @('-Limit', "$Limit") }
pwsh -NoProfile -File $bridge @ba
if (-not (Test-Path -LiteralPath $localOut)) {
    'pc_bridge 没有产出新包（多半是没有待翻条目），结束。'
    exit 0
}

# ---------- 回灌 ----------
if ($SkipImport) { "跳过导入，新包在 $localOut"; exit 0 }
A @('push', $localOut, $remoteOut) | Out-Null
# 一条 intent 里带上 选游戏 + 导入 + 重判：onNewIntent 按 GAME → IMPORT → COMMAND 顺序处理，
# 分三次发会被 singleTask 复用打断（真机踩过：四条只落地最后一条）。
$cmd = '重判全部'
A @('shell', 'am', 'start', '-n', $act, '--es', 'com.ezlang.extra.GAME', $Game,
    '--es', 'com.ezlang.extra.IMPORT_PATH', $remoteOut, '--es', 'com.ezlang.extra.RUN_COMMAND', $cmd) | Out-Null
"已推送并触发导入+重判：$remoteOut"
'模拟器侧要生效需重开一次游戏：EzLangClient 的 hot 缓存在进程内，服务改完不会主动推给客户端。'
'（模拟器状态见 /sdcard/Android/data/dev.andwellu.emulator.debug/files/ezlang_status.txt，那是另一个应用，本脚本不越界去读。）'
