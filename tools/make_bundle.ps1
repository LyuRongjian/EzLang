# 把 AndWellU 现有的 MH3G 语料转成 EzLang 语料包（.ltu），并叠加补丁层。
#
# 取向说明：
#   - 补丁层（bundles/patches/）是独立文件，不改 AndWellU 仓库里的原始表，
#     这样"哪些是当初的定稿、哪些是后来纠偏的"始终可追溯。
#   - PC 侧闸门用 .NET CP932，它比 Java SHIFT_JIS（端上用）宽，所以这里的 status 只是参考；
#     真实判定以 service 的 GateRegressionTest 为准（两端不一致会让测试失败）。
param(
    [string]$Manual,
    [string]$Fold,
    [string]$Rewrite,
    [string]$FoldPatch,
    [string]$UnitsPatch,
    [string]$Out,
    [string]$Platform = 'wiiu',
    [string]$Game = '0005000010104d00',
    [string]$Title = '怪物猎人3G'
)

$ErrorActionPreference = 'Stop'
# 路径全部从脚本位置推导：写死绝对路径的话，换台机器（580 在 Projects\，790 在 Desktop\）就全废。
$repo = Split-Path $PSScriptRoot -Parent
function Find-Sibling([string]$name, [string]$probe) {
    $cands = @()
    if ($env:ANDWELLU_HOME -and $name -eq 'AndWellU') { $cands += $env:ANDWELLU_HOME }
    $cands += (Join-Path (Split-Path $repo -Parent) $name)
    $cands += "C:\Users\$env:USERNAME\Projects\$name"
    $cands += "C:\Users\$env:USERNAME\Desktop\$name"
    foreach ($c in $cands) { if ($c -and (Test-Path -LiteralPath (Join-Path $c $probe))) { return $c } }
    throw "找不到 $name（找过：$($cands -join ' / ')）。可用 -Manual/-Rewrite 显式指定。"
}
$aw = Find-Sibling 'AndWellU' 'tools\llm'
if (-not $Manual)  { $Manual  = Join-Path $aw 'tools\llm\manual_mh3g.tsv' }
if (-not $Rewrite) { $Rewrite = Join-Path $aw 'tools\llm\rewrite_sample.txt' }
if (-not $Fold) {
    foreach ($c in @($env:LLMWORK, "C:\Users\$env:USERNAME\llmwork", (Join-Path $repo '..\llmwork'))) {
        if ($c -and (Test-Path -LiteralPath (Join-Path $c 'fold_merged.txt'))) { $Fold = Join-Path $c 'fold_merged.txt'; break }
    }
    if (-not $Fold) { throw "找不到 fold_merged.txt，用 -Fold 指定" }
}
if (-not $FoldPatch)  { $FoldPatch  = Join-Path $repo 'bundles\patches\fold_patch.txt' }
if (-not $UnitsPatch) { $UnitsPatch = Join-Path $repo 'bundles\patches\units_patch.tsv' }
if (-not $Out)        { $Out        = Join-Path $repo "bundles\$Platform-$Game.ltu" }
"repo=$repo AndWellU=$aw"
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
    # 折叠目标必须单字符：模拟器的加载器只认 `parts[1].length == 1`，EzLang 闸门同口径。
    # 真包的底表里混过一条 `构→構造`——那是整词规则走错了层。
    if ($kv[1].Length -ne 1) { $multi++; continue }
    if ($kv[0] -eq $kv[1]) { $identity++; continue }
    $foldMap[$kv[0]] = $kv[1]
}
$foldPatchCount = 0; $foldDeleted = 0
foreach ($kv in ReadPairs $FoldPatch) {
    if ($kv[0].Length -ne 1) { continue }
    # 底表（llmwork\fold_merged.txt）不在版本控制里、是历史合并件，光靠覆盖清不干净，
    # 所以补丁支持 `<delete>` 撤销一条旧规则。真事故：底表有 `么→麼`，补丁又加 `吗→么`，
    # 于是 `吗→么→麼` 成链；模拟器 finalise() 折两轮，用户定的「吗→么」在真机上变成「麼」。
    if ($kv[1] -eq '<delete>') {
        if ($foldMap.Contains($kv[0])) { $foldMap.Remove($kv[0]); $foldDeleted++ }
        continue
    }
    if ($kv[1] -eq '') { $empty++; continue }
    if ($kv[1].Length -ne 1) { $multi++; continue }
    if (-not $foldMap.Contains($kv[0])) { $foldPatchCount++ }
    $foldMap[$kv[0]] = $kv[1]
}

# 折叠必须是单跳直达图集字形：目标是另一个键的话，一次扫描画不出来，两次扫描又会把
# 已定稿的字继续改走（端上 Policy.foldOne 与模拟器 foldToAtlas 都是单次扫描）。
$fk = @{}
foreach ($k in $foldMap.Keys) { $fk[$k] = 1 }
$chained = @($foldMap.GetEnumerator() | Where-Object {
        ($_.Value.ToCharArray() | Where-Object { $fk.Contains([string]$_) }).Count -gt 0
    })
if ($chained.Count) {
    ($chained | Select-Object -First 8 | ForEach-Object { "   链: $($_.Key) -> $($_.Value) （$($_.Value) 本身又是折叠键）" })
    throw "折叠表存在 $((($chained.Count))) 条链，拒绝生包。用 <delete> 或覆盖掉上游那条。"
}

# ---------- 单句补丁层 ----------
$unitPatch = @{}
foreach ($kv in ReadPairs $UnitsPatch) { $unitPatch[$kv[0]] = $kv[1] }

# ---------- 输出 ----------
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add((Row @('EZLANG-BUNDLE', '1')))
$lines.Add((Row @('meta', $Platform, $Game, $Title)))
foreach ($k in $foldMap.Keys) { $lines.Add((Row @('fold', $k, [string]$foldMap[$k]))) }

$glossCount = 0
# 术语表当前只存在于设备侧，没有独立文件，先留空；导入后由界面或模拟器补。

# 折叠后取字符级映射，供词规则与定稿共用（与端上 Policy.foldOne 同语义）。
function FoldStr([string]$s) {
    if (-not $s) { return $s }
    -join ($s.ToCharArray() | ForEach-Object { if ($foldMap.Contains([string]$_)) { $foldMap[[string]$_] } else { $_ } })
}

# 词规则必须先过折叠再入库：端上 Policy 装载时会折叠键，而模拟器的 finalise()
# 是直接 contains/replace、不折键。键写成折叠前的形式，游戏里就永远命中不了——
# 当初 60 条（含 能够→可以、SD卡→記憶装置）就是这么静默失效的。
$rewriteCount = 0; $rewriteNorm = 0; $rewriteSelf = 0; $rewriteIdent = 0
$rw = New-Object System.Collections.Generic.List[object]
foreach ($kv in ReadPairs $Rewrite) {
    $k = FoldStr $kv[0]; $v = FoldStr $kv[1]
    if ($k -ne $kv[0] -or $v -ne $kv[1]) { $rewriteNorm++ }
    if (-not $k -or -not $v) { continue }
    if ($k -eq $v) { $rewriteIdent++; continue }
    if ($v.Contains($k)) { $rewriteSelf++; continue }   # 键是目标的子串会自指增长，整条作废
    $rw.Add([pscustomobject]@{ Key = $k; Val = $v; Len = $k.Length })
    $lines.Add((Row @('rewrite', $k, $v))); $rewriteCount++
}
# 长词优先，否则短词会把刚写入的定译再切一遍（同 Policy 的装载排序）。
$rwSorted = @($rw | Sort-Object -Property @{ Expression = { $_.Len }; Descending = $true })

# 一次性左到右、命中即消费、不扫描替换进来的内容（同 Policy.applyWords）。
function ApplyWords([string]$t) {
    if (-not $t -or $rwSorted.Count -eq 0) { return $t }
    $sb = New-Object System.Text.StringBuilder
    $i = 0
    while ($i -lt $t.Length) {
        $hit = $null
        foreach ($r in $rwSorted) {
            if ($r.Len -le ($t.Length - $i) -and $t.Substring($i, $r.Len) -eq $r.Key) { $hit = $r; break }
        }
        if ($hit) { [void]$sb.Append($hit.Val); $i += $hit.Len }
        else { [void]$sb.Append($t[$i]); $i++ }
    }
    return $sb.ToString()
}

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
    # 折叠与整词替换都是字符级/词级规则，两端一致，可以在 PC 上做；
    # 但 status/missing 一律留空交给端上闸门——.NET CP932 比 Java SHIFT_JIS 宽（～ 与 — 就判反），
    # 自己算一份只会制造"PC 说没问题、手机画不出来"的第二个真相。当初 79 条「黑」就是这么漏的。
    $folded = ApplyWords (FoldStr $dst)
    $lines.Add((Row @('unit', '0', 'manual', $src, $folded, '')))
}

New-Item -ItemType Directory -Force -Path (Split-Path $Out) | Out-Null
[IO.File]::WriteAllLines($Out, $lines, (New-Object System.Text.UTF8Encoding($false)))

"fold=$($foldMap.Count) (dropped_identity=$identity dropped_empty=$empty dropped_multichar=$multi patch_new=$foldPatchCount) rewrite=$rewriteCount glossary=$glossCount"
"rewrite_norm=$rewriteNorm (键/目标需折叠才被修正) rewrite_selfdropped=$rewriteSelf rewrite_identity=$rewriteIdent"
"units=$total kana_in_final=$kanaBad patched=$patched"
"out=$Out size=" + (Get-Item $Out).Length
