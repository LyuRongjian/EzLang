# 把 AndWellU 现有的 MH3G 语料转成 LangToU 语料包（.ltu），并叠加补丁层。
#
# 取向说明：
#   - 补丁层（bundles/patches/）是独立文件，不改 AndWellU 仓库里的原始表，
#     这样"哪些是当初的定稿、哪些是后来纠偏的"始终可追溯。
#   - PC 侧闸门用 .NET CP932，它比 Java SHIFT_JIS（端上用）宽，所以这里的 status 只是参考；
#     真实判定以 service 的 GateRegressionTest 为准（两端不一致会让测试失败）。
param(
    [string]$Manual = 'C:\Users\lvron\Projects\AndWellU\tools\llm\manual_mh3g.tsv',
    [string]$Fold = 'C:\Users\lvron\llmwork\fold_merged.txt',
    [string]$Rewrite = 'C:\Users\lvron\Projects\AndWellU\tools\llm\rewrite_sample.txt',
    [string]$FoldPatch = 'C:\Users\lvron\Projects\LangToU\bundles\patches\fold_patch.txt',
    [string]$UnitsPatch = 'C:\Users\lvron\Projects\LangToU\bundles\patches\units_patch.tsv',
    [string]$Out = 'C:\Users\lvron\Projects\LangToU\bundles\wiiu-0005000010104d00.ltu',
    [string]$Platform = 'wiiu',
    [string]$Game = '0005000010104d00',
    [string]$Title = '怪物猎人3G'
)

$ErrorActionPreference = 'Stop'
$enc932 = [Text.Encoding]::GetEncoding(932)

function Esc([string]$s) { $s.Replace('\', '\\').Replace("`t", '\t').Replace("`n", '\n').Replace("`r", '') }
function Row([string[]]$fields) { ($fields | ForEach-Object { Esc $_ }) -join "`t" }

# ・(中点) 与 ー(长音) 落在假名码位之外但常被误算，端上 Policy 的 PUNCT 白名单放行它们，这里必须一致。
$PUNCT = @('ー', '・', '、', '。', '！', '？', '「', '」', '『', '』', '（', '）', '…', '＝', '※', '：', '；', '·', '×', '÷', '％', '“', '”', '‘', '’')

function Kana([string]$s) {
    ($s.ToCharArray() | Where-Object { ([int]$_ -ge 0x3040 -and [int]$_ -le 0x30FF) -and $PUNCT -notcontains [string]$_ }).Count
}

function Missing([string]$s) {
    $back = New-Object System.Collections.Generic.List[string]
    foreach ($c in $s.ToCharArray()) {
        if ($c -match '\s') { continue }
        $bytes = $enc932.GetBytes([string]$c)
        if ($bytes.Length -eq 1 -and $bytes[0] -eq 0x3F) { $back.Add([string]$c) }
    }
    return ($back | Select-Object -Unique) -join ''
}

function ReadPairs([string]$path) {
    $list = @()
    if (-not (Test-Path $path)) { return $list }
    foreach ($l in Get-Content $path -Encoding UTF8) {
        if (-not $l -or $l.StartsWith('#')) { continue }
        $p = $l.Split("`t")
        if ($p.Count -lt 2) { continue }
        $list += , @($p[0], $p[1])
    }
    return $list
}

# ---------- 折叠层：基础表 + 补丁 ----------
# 原始表里有 52 条 `X→X` 自映射（当初逐字确认"图集已有"时留下的记录）。
# 它们是 no-op，只会让表越来越难读，这里丢掉；"哪些字已确认"该由字形集报告记录。
$foldMap = [ordered]@{}
$identity = 0
$empty = 0
$multi = 0
foreach ($kv in ReadPairs $Fold) {
    if ($kv[0].Length -ne 1) { continue }
    # 空目标 = 删字，不是折叠。真机事故：吧→'' 让词规则 吧台→櫃台 的键塌成 台，
    # 而 台 又是目标 櫃台 的子串 → 闸门每刷一次往句子里多写一个「櫃」。
    # 模拟器的折叠加载器只认单字符目标，这类行在那边从来就是死条目，这里一并丢掉。
    if ($kv[1] -eq '') { $empty++; continue }
    # 折叠目标必须单字符：模拟器的加载器只认 `parts[1].length == 1`，LangToU 闸门同口径。
    # 真包的底表里混过一条 `构→構造`——那是整词规则走错了层。
    if ($kv[1].Length -ne 1) { $multi++; continue }
    if ($kv[0] -eq $kv[1]) { $identity++; continue }
    $foldMap[$kv[0]] = $kv[1]
}
$foldPatchCount = 0
foreach ($kv in ReadPairs $FoldPatch) {
    if ($kv[0].Length -ne 1) { continue }
    if ($kv[1] -eq '') { $empty++; continue }
    if ($kv[1].Length -ne 1) { $multi++; continue }
    if (-not $foldMap.Contains($kv[0])) { $foldPatchCount++ }
    $foldMap[$kv[0]] = $kv[1]
}

# ---------- 单句补丁层 ----------
$unitPatch = @{}
foreach ($kv in ReadPairs $UnitsPatch) { $unitPatch[$kv[0]] = $kv[1] }

# ---------- 输出 ----------
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add((Row @('LANGTOU-BUNDLE', '1')))
$lines.Add((Row @('meta', $Platform, $Game, $Title)))
foreach ($k in $foldMap.Keys) { $lines.Add((Row @('fold', $k, [string]$foldMap[$k]))) }

$glossCount = 0
# 术语表当前只存在于设备侧，没有独立文件，先留空；导入后由界面或模拟器补。

$rewriteCount = 0
foreach ($kv in ReadPairs $Rewrite) { $lines.Add((Row @('rewrite', $kv[0], $kv[1]))); $rewriteCount++ }

$total = 0; $kanaBad = 0; $patched = 0
foreach ($l in Get-Content $Manual -Encoding UTF8) {
    if (-not $l -or $l.StartsWith('#')) { continue }
    $p = $l.Split("`t")
    if ($p.Count -lt 2) { continue }
    $src = $p[0]; $dst = $p[1]
    if (-not $src -or -not $dst) { continue }
    $total++
    if ($unitPatch.ContainsKey($src)) { $dst = $unitPatch[$src]; $patched++ }
    if ((Kana $dst) -gt 0) { $kanaBad++ }
    # 折叠是字符级规则，两端一致，可以在 PC 上做；
    # 但 status/missing 一律留空交给端上闸门——.NET CP932 比 Java SHIFT_JIS 宽（～ 与 — 就判反），
    # 自己算一份只会制造"PC 说没问题、手机画不出来"的第二个真相。当初 79 条「黑」就是这么漏的。
    $folded = -join ($dst.ToCharArray() | ForEach-Object { if ($foldMap.Contains([string]$_)) { $foldMap[[string]$_] } else { $_ } })
    $lines.Add((Row @('unit', '0', 'manual', $src, $folded, '')))
}

New-Item -ItemType Directory -Force -Path (Split-Path $Out) | Out-Null
[IO.File]::WriteAllLines($Out, $lines, (New-Object System.Text.UTF8Encoding($false)))

"fold=$($foldMap.Count) (dropped_identity=$identity dropped_empty=$empty dropped_multichar=$multi patch_new=$foldPatchCount) rewrite=$rewriteCount glossary=$glossCount"
"units=$total kana_in_final=$kanaBad patched=$patched"
"out=$Out size=" + (Get-Item $Out).Length
