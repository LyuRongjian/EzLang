# 把 EzLang 的 :api 契约镜像同步进模拟器仓库的 vendored 模块。
#
# 为什么镜像源码而不是 includeBuild/发 Maven：
#   - includeBuild 要写死对端绝对路径，580 在 Projects\、790 在 Desktop\，换机即废；
#   - 发 Maven 需要一个私有仓库，AIDL 契约还在频繁变，版本管理成本更高；
#   - AIDL 两侧必须由各自构建生成 Stub/Proxy，源码复制是最不会出错的一种耦合。
# 代价是两份副本会漂移，所以本脚本是**唯一**合法通道，且带 SHA256 核对：
# 模拟器侧不要手工改 ezlang-api/src 下的任何文件，要改就改这边再同步。
#
# 运行时还有一道兜底：EzLangClient.PROTOCOL_VERSION 不匹配时客户端直接拒绝旧服务，
# 所以漂移最坏结果是"退回应用内翻译"，不会拿错契约。
#
# 用法：pwsh -NoProfile -File tools\sync_api.ps1 [-Target <AndWellU 路径>] [-Check]
param(
    [string]$Target,
    [switch]$Check
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$srcRoot = Join-Path $repo 'api\src\main'
if (-not (Test-Path -LiteralPath $srcRoot)) { throw "找不到 $srcRoot" }

if (-not $Target) {
    foreach ($c in @($env:ANDWELLU_HOME,
        (Join-Path (Split-Path $repo -Parent) 'AndWellU'),
        "C:\Users\$env:USERNAME\Projects\AndWellU",
        "C:\Users\$env:USERNAME\Desktop\AndWellU")) {
        if ($c -and (Test-Path -LiteralPath (Join-Path $c 'settings.gradle.kts'))) { $Target = $c; break }
    }
    if (-not $Target) { throw "找不到 AndWellU，用 -Target 指定" }
}
$dstRoot = Join-Path $Target 'ezlang-api\src\main'

# 按行尾归一化后再比哈希：两个仓库的 core.autocrlf 设置不同（EzLang 侧 checkout 成 CRLF，
# AndWellU 侧是 LF），逐字节比会把"同一份契约"报成 7 处漂移。误报的自检比没有自检更坏——
# 它教人无视这条检查结果。
function HashOf([string]$p) {
    $b = [IO.File]::ReadAllBytes($p)
    $t = [Text.Encoding]::UTF8.GetString($b).Replace("`r`n", "`n")
    (Get-FileHash -InputStream ([IO.MemoryStream]::new([Text.Encoding]::UTF8.GetBytes($t))) -Algorithm SHA256).Hash.Substring(0, 16)
}

$files = @(Get-ChildItem -LiteralPath $srcRoot -Recurse -File | ForEach-Object { $_.FullName.Substring($srcRoot.Length + 1) })
if ($files.Count -lt 4) { throw "api/src/main 只有 $($files.Count) 个文件，疑似不完整" }

# consumer-rules.pro 在模块根目录，不在 src/main 下面。漏掉它的后果不是编译期报错，
# 而是模拟器开 R8 后契约类被裁——真机上表现为 bindService 成功但方法找不到。
$rootFiles = @('consumer-rules.pro', 'proguard-rules.pro')

$copy = 0; $same = 0; $stale = @()
foreach ($rel in $files) {
    $s = Join-Path $srcRoot $rel
    $d = Join-Path $dstRoot $rel
    if ($Check) {
        if (-not (Test-Path -LiteralPath $d)) { $stale += "缺失 $rel" }
        elseif ((HashOf $s) -ne (HashOf $d)) { $stale += "不一致 $rel" }
        else { $same++ }
        continue
    }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $d) | Out-Null
    Copy-Item -LiteralPath $s -Destination $d -Force
    if ((HashOf $s) -ne (HashOf $d)) { throw "复制后校验失败: $rel" }
    $copy++
    "  {0,-52} {1}" -f $rel, (HashOf $s)
}
if ($Check) {
    if ($stale.Count) { $stale | ForEach-Object { "  $_" }; throw "镜像漂移 $($stale.Count) 处，请跑 sync_api.ps1（不带 -Check）" }
    "api 镜像一致：$same 个文件"
} else {
    "已同步 $copy 个文件 -> $dstRoot"
}

# --- 模块根目录的文件（src/main 之外）---
foreach ($name in $rootFiles) {
    $s = Join-Path $repo "api\$name"
    if (-not (Test-Path -LiteralPath $s)) { continue }
    $d = Join-Path $Target "ezlang-api\$name"
    if ($Check) {
        if (-not (Test-Path -LiteralPath $d)) { throw "镜像缺 $name" }
        if ((HashOf $s) -ne (HashOf $d)) { throw "镜像漂移：$name" }
        continue
    }
    Copy-Item -LiteralPath $s -Destination $d -Force
    "  {0,-52} {1}" -f ("..\$name"), (HashOf $s)
}
if (-not $Check) {
    "提醒：模拟器侧模块的 build.gradle.kts 不在同步范围内（构建配置各自维护）。"
}
