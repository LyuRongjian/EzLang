# 从语料包重建模拟器用的两份外部热更文件。
#
#   manual.txt    日文原文 <TAB> 中文定稿   —— 整句定稿，模拟器读到原文直接查表返回
#   rewrite.txt   中文     <TAB> 中文      —— 多字符替换只能走这里（折叠表只认单字→单字）
#
# 唯一事实源是 .ltu：bundle 里的 rewrite/unit 已经由 make_bundle.ps1 过完折叠与词规则，
# 这里只负责"换个形状"，不做任何再加工。早先有一版直接拷贝 PC 源表 rewrite_sample.txt，
# 结果写进去的是折叠前的键（能够/SD卡/任务…），模拟器 finalise() 不折键，60 条规则静默失效。
# 同理 fold 表不从 bundle 写出去——模拟器的折叠表只认 APK 资产，外部文件会被忽略。
#
# 用法：pwsh -NoProfile -File tools\make_hot_files.ps1
param(
    [string]$Bundle,
    [string]$OutDir
)
$ErrorActionPreference = 'Stop'
$repo = $PSScriptRoot | Split-Path -Parent
if (-not $Bundle) { $Bundle = Join-Path $repo 'bundles\wiiu-0005000010104d00.ltu' }
if (-not $OutDir) { $OutDir = Join-Path $repo 'bundles\hot' }
if (-not (Test-Path -LiteralPath $Bundle)) { throw "找不到语料包：$Bundle" }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$utf8 = New-Object System.Text.UTF8Encoding($false)
$unit = New-Object System.Collections.Generic.List[string]
$rwPairs = New-Object System.Collections.Generic.List[object]
$foldKeys = @{}
$rwSelf = 0; $rwDup = 0
$seen = @{}
foreach ($l in [IO.File]::ReadAllLines($Bundle, [Text.Encoding]::UTF8)) {
    $p = $l.Split("`t")
    if ($p.Count -lt 3) { continue }
    if ($p[0] -eq 'fold') { $foldKeys[$p[1]] = 1; continue }
    if ($p[0] -eq 'unit' -and $p.Count -ge 5 -and $p[3] -and $p[4]) {
        $unit.Add($p[3] + "`t" + $p[4])
        continue
    }
    if ($p[0] -eq 'rewrite') {
        $k = $p[1]; $v = $p[2]
        if (-not $k -or -not $v -or $k -eq $v) { continue }
        if ($v.Contains($k)) { $rwSelf++; continue }      # 键是目标子串会自指增长，端上同样丢弃
        if ($seen.ContainsKey($k)) { $seen[$k]++; $rwDup++; continue }   # 同键多条：保留首条并报告
        $seen[$k] = 1
        $rwPairs.Add([pscustomobject]@{ Key = $k; Val = $v })
    }
}
if ($unit.Count -lt 100) { throw "bundle 里没有整句定稿，疑似包不完整" }
$rwSorted = @($rwPairs | Sort-Object -Property @{ Expression = { $_.Key.Length }; Descending = $true })

# manual.txt：模拟器只做整句查表，所以行序无所谓；但为了可复现的 diff，按源串排序前保持包序。
$manualOut = Join-Path $OutDir 'manual.txt'
[System.IO.File]::WriteAllLines($manualOut, $unit, $utf8)

# rewrite.txt：模拟器按"长词优先"装载，PC 端排序保证与端上/服务端口径一致。
$rewriteOut = Join-Path $OutDir 'rewrite.txt'
$rw = New-Object System.Collections.Generic.List[string]
$rw.Add('# 整词改写，派生自语料包（键与目标都已过折叠表，模拟器不折键，写折叠前的键等于没写）')
$rw.Add("# 源: $([IO.Path]::GetFileName($Bundle))")
foreach ($r in $rwSorted) { $rw.Add($r.Key + "`t" + $r.Val) }
[System.IO.File]::WriteAllLines($rewriteOut, $rw, $utf8)

"manual.txt  = $manualOut  ($($unit.Count) 行)"
"rewrite.txt = $rewriteOut  ($($rwSorted.Count) 条规则, 丢弃: 自指=$rwSelf 同键=$rwDup)"

# 自检：只看定稿列（源列本就是日文，查它会误报 3500+ 行）
$finals = @($unit | ForEach-Object { $_.Split("`t")[1] })
$bad = @($finals | Where-Object { $_ -match '[ぁ-んァ-ヶ〜〰]' })
$dash = @($finals | Where-Object { $_ -match '——|—|―|－' })
if ($bad.Count) { "警告: $($bad.Count) 行定稿含假名或全角波浪线，样例: $($bad[0])" } else { "自检: 假名/长音符/全角波浪线 0 行" }
if ($dash.Count) { "警告: $($dash.Count) 行含全角破折号，样例: $($dash[0])" } else { "自检: 破折号 0 行" }
# 键里只要还剩折叠源字，模拟器就永远匹配不上（它不折键）。用折叠表的键判定，零误报。
$unfolded = @($rwSorted | Where-Object { ($_.Key.ToCharArray() | Where-Object { $foldKeys.Contains([string]$_) }).Count -gt 0 })
if ($unfolded.Count) { "警告: $($unfolded.Count) 条词规则键未折叠，模拟器侧不会命中，样例: $($unfolded[0].Key) -> $($unfolded[0].Val)"; throw "拒绝产出" } else { "自检: 词规则键均已折叠形态 (比对 $($foldKeys.Count) 个折叠源字)" }
