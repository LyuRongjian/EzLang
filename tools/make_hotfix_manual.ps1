# 把补丁后的定稿表推给 AndWellU（免重装）。
#
# AndWellU 的 manual.txt 读自应用外部目录，不是 APK 资产，所以字形纠偏可以直接热更；
# fold_jp.txt 在资产里，必须重装才生效——这就是先改 manual 的原因。
# 注意：本脚本从"PC 源表 + 补丁"重算定稿，绕过了端上闸门，与 make_hot_files.ps1
#（唯一事实源 = .ltu，已含折叠与词规则）不等价。日常热更请用 make_hot_files.ps1，
# 这里只留作源表侧的对照工具。路径一律从脚本位置推导，换机器不重写。
param(
    [string]$Manual,
    [string]$FoldBase,
    [string]$FoldPatch,
    [string]$UnitsPatch,
    [string]$Out
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$aw = @($env:ANDWELLU_HOME, (Join-Path (Split-Path $repo -Parent) 'AndWellU'),
        "C:\Users\$env:USERNAME\Projects\AndWellU", "C:\Users\$env:USERNAME\Desktop\AndWellU") |
      Where-Object { $_ -and (Test-Path -LiteralPath (Join-Path $_ 'tools\llm')) } | Select-Object -First 1
if (-not $aw) { throw "找不到 AndWellU 仓库，请显式传 -Manual/-FoldBase" }
if (-not $Manual)   { $Manual   = Join-Path $aw 'tools\llm\manual_mh3g.tsv' }
if (-not $FoldBase) { $FoldBase  = "C:\Users\$env:USERNAME\llmwork\fold_merged.txt" }
if (-not $FoldPatch)  { $FoldPatch  = Join-Path $repo 'bundles\patches\fold_patch.txt' }
if (-not $UnitsPatch) { $UnitsPatch = Join-Path $repo 'bundles\patches\units_patch.tsv' }
if (-not $Out) {
    $o = Join-Path $repo 'out'
    New-Item -ItemType Directory -Force -Path $o | Out-Null
    $Out = Join-Path $o 'manual_hotfix.txt'
}

function Pairs([string]$path) {
    $o = @()
    if (-not (Test-Path $path)) { return $o }
    foreach ($l in Get-Content $path -Encoding UTF8) {
        if (-not $l -or $l.StartsWith('#')) { continue }
        $p = $l.Split("`t")
        if ($p.Count -lt 2) { continue }
        $o += , @($p[0], $p[1])
    }
    return $o
}

$fold = @{}
foreach ($kv in Pairs $FoldBase) { if ($kv[0].Length -eq 1 -and $kv[0] -ne $kv[1]) { $fold[$kv[0]] = $kv[1] } }
foreach ($kv in Pairs $FoldPatch) { if ($kv[0].Length -eq 1) { $fold[$kv[0]] = $kv[1] } }

$unitPatch = @{}
foreach ($kv in Pairs $UnitsPatch) { $unitPatch[$kv[0]] = $kv[1] }

$changed = 0; $rows = 0
$rowsOut = New-Object System.Collections.Generic.List[string]
foreach ($l in Get-Content $Manual -Encoding UTF8) {
    if (-not $l -or $l.StartsWith('#')) { continue }
    $p = $l.Split("`t")
    if ($p.Count -lt 2) { continue }
    $src = $p[0]; $dst = $p[1]
    if (-not $src -or -not $dst) { continue }
    $rows++
    $orig = $dst
    if ($unitPatch.ContainsKey($src)) { $dst = $unitPatch[$src] }
    $folded = -join ($dst.ToCharArray() | ForEach-Object { if ($fold.ContainsKey([string]$_)) { $fold[[string]$_] } else { $_ } })
    if ($folded -ne $orig) { $changed++ }
    $rowsOut.Add("$src`t$folded")
}

New-Item -ItemType Directory -Force -Path (Split-Path $Out) | Out-Null
[IO.File]::WriteAllLines($Out, $rowsOut, (New-Object System.Text.UTF8Encoding($false)))
"rows=$rows changed=$changed fold=" + $fold.Count + " patch_units=" + $unitPatch.Count
"out=$Out size=" + (Get-Item $Out).Length
