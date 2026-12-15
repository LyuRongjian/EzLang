# 把补丁后的定稿表推给 AndWellU（免重装）。
#
# AndWellU 的 manual.txt 读自应用外部目录，不是 APK 资产，所以字形纠偏可以直接热更；
# fold_jp.txt 在资产里，必须重装才生效——这就是先改 manual 的原因。
param(
    [string]$Manual = 'C:\Users\lvron\Projects\AndWellU\tools\llm\manual_mh3g.tsv',
    [string]$FoldBase = 'C:\Users\lvron\llmwork\fold_merged.txt',
    [string]$FoldPatch = 'C:\Users\lvron\Projects\LangToU\bundles\patches\fold_patch.txt',
    [string]$UnitsPatch = 'C:\Users\lvron\Projects\LangToU\bundles\patches\units_patch.tsv',
    [string]$Out = 'C:\Users\lvron\Projects\LangToU\out\manual_hotfix.txt'
)
$ErrorActionPreference = 'Stop'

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
