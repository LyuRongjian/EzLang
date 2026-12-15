# 从语料包生成"决定屏幕文字"的两个热更文件，供模拟器外部目录使用。
#
#   manual.txt    原文 <TAB> 定稿      —— 模拟器读文件即生效，不用重编 APK
#   rewrite.txt   中文 <TAB> 中文      —— 多字符替换只能走这里（折叠表只认单字→单字）
#
# 为什么要这个脚本：out/ 在 .gitignore 里，之前的热更文件只存在于工作目录，
# 换台机器就没了。语料包（bundles/*.ltu）是权威源，热更文件必须能从它重建。
# 注意 .ltu 的 unit 列序是 unit/status/origin/source/final/missing，键取 source。
param(
    [string]$Ltu = 'C:\Users\lvron\Projects\LangToU\bundles\wiiu-0005000010104d00.ltu',
    [string]$RewriteSrc = 'C:\Users\lvron\Projects\AndWellU\tools\llm\rewrite_sample.txt',
    [string]$OutDir = 'C:\Users\lvron\Projects\LangToU\bundles\hot'
)

$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

if (-not (Test-Path $Ltu)) { throw "找不到语料包: $Ltu" }

$units = [System.Collections.Generic.List[object]]::new()
$seen = @{}
foreach ($line in [IO.File]::ReadAllLines($Ltu, $utf8)) {
    if (-not $line) { continue }
    $f = $line.Split("`t")
    if ($f[0] -ne 'unit' -or $f.Count -le 4) { continue }
    $src = $f[3]
    $dst = $f[4]
    if (-not $src -or -not $dst) { continue }
    if ($seen.ContainsKey($src)) { continue }   # 同键取先出现的，避免重复行互相覆盖
    $seen[$src] = $true
    $units.Add(@($src, $dst))
}

$manual = Join-Path $OutDir 'manual.txt'
$lines = $units | ForEach-Object { "$($_[0])`t$($_[1])" }
[IO.File]::WriteAllLines($manual, $lines, $utf8)

$rewriteOut = Join-Path $OutDir 'rewrite.txt'
if (Test-Path $RewriteSrc) {
    [IO.File]::Copy($RewriteSrc, $rewriteOut, $true)
    $rw = ([IO.File]::ReadAllLines($rewriteOut, $utf8) |
        Where-Object { $_ -and -not $_.StartsWith('#') -and $_.Contains("`t") }).Count
} else {
    "# 缺少 rewrite 源表: $RewriteSrc" | Set-Content -Path $rewriteOut -Encoding utf8
    $rw = 0
}

# 自检：定稿里不该再出现假名区块的长音符、编不出的破折号、以及日文假名
$bad = @('—', '―', '–', '－', [char]0x30FC)
$hits = @{}
foreach ($ch in $bad) { $hits[$ch] = 0 }
$kana = 0
foreach ($u in $units) {
    foreach ($ch in $bad) { if ($u[1].Contains([string]$ch)) { $hits[$ch] = $hits[$ch] + 1 } }
    foreach ($c in $u[1].ToCharArray()) {
        if (($c -ge [char]0x3041 -and $c -le [char]0x3096) -or ($c -ge [char]0x30A1 -and $c -le [char]0x30FA)) { $kana++; break }
    }
}

"manual.txt  = $manual  ($($units.Count) 行)"
"rewrite.txt = $rewriteOut  ($rw 条规则)"
"残留检查: 破折号/长音符 $(($hits.Values | Measure-Object -Sum).Sum) 行 | 含假名的定稿 $kana 行"
