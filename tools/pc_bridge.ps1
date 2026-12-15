# PC 桥：把设备导出的语料包里"没翻/翻坏"的句子在 PC 上跑完，再产出一个可导入的包。
#
# 为什么走这条路而不是手机上放模型：手机放 1.28GB 的 MT3 既吃内存又慢，而翻译这件事
# 本来就是"跑一次、之后一直查表"。所以分工固定：PC 负责产出，手机只负责查表和校对。
#
# 通用性的关键：约束不从 AndWellU 的源表读，而是从**包本身**读（fold / rewrite / glyphset / meta）。
# 导入新游戏时设备会把它实测的字形集上报，导出包就带着这套证据，PC 闸门与端上闸门于是同源，
# 不会出现"PC 说没问题、手机画不出来"的第二个真相。
#
# 用法：
#   pwsh -File tools\pc_bridge.ps1 -Bundle bundles\x.ltu                     # 只导出待翻清单
#   pwsh -File tools\pc_bridge.ps1 -Bundle x.ltu -Model hy.gguf -Out y.ltu   # 翻译并回灌
#   pwsh -File tools\pc_bridge.ps1 -Bundle x.ltu -Done done.tsv -Out y.ltu   # 用现成译文回灌
param(
    [Parameter(Mandatory = $true)][string]$Bundle,
    [string]$Model,
    [string]$Done,
    [string]$Out,
    [string]$Pending,
    [int]$Limit = 0,
    [int]$Retries = 1,
    [int]$Threads = 14,
    [int]$Port = 18090,
    [int]$MaxTok = 64,
    [switch]$IncludeRejected
)
$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)
$repo = Split-Path $PSScriptRoot -Parent
if (-not (Test-Path -LiteralPath $Bundle)) { throw "找不到语料包 $Bundle" }
if (-not $Pending) { $Pending = Join-Path $repo "out\pending_([IO.Path]::GetFileNameWithoutExtension($Bundle)).tsv" }

# ---------- 解析 ----------
function Unesc([string]$s) {
    if (-not $s.Contains('\')) { return $s }
    $sb = New-Object System.Text.StringBuilder
    for ($i = 0; $i -lt $s.Length; $i++) {
        if ($s[$i] -eq '\' -and $i + 1 -lt $s.Length) {
            $n = $s[$i + 1]
            switch ([string]$n) {
                't' { [void]$sb.Append("`t") }
                'n' { [void]$sb.Append("`n") }
                '\' { [void]$sb.Append('\') }
                default { [void]$sb.Append([string]$n) }
            }
            $i++
        } else { [void]$sb.Append($s[$i]) }
    }
    return $sb.ToString()
}
function Esc([string]$s) { $s.Replace('\', '\\').Replace("`t", '\t').Replace("`n", '\n').Replace("`r", '') }
function Row([string[]]$f) { ($f | ForEach-Object { Esc $_ }) -join "`t" }

$fold = [ordered]@{}
$words = New-Object 'System.Collections.Generic.List[object]'
$glyphText = ''
$platform = ''; $game = ''; $title = ''
$units = New-Object 'System.Collections.Generic.List[object]'
$others = New-Object 'System.Collections.Generic.List[string]'

$hdr = $true
foreach ($line in [IO.File]::ReadAllLines($Bundle, $utf8)) {
    if (-not $line.Trim()) { continue }
    $c = @($line.Split("`t") | ForEach-Object { Unesc $_ })
    if ($hdr) {
        if ($c[0] -ne 'EZLANG-BUNDLE' -and $c[0] -ne 'LANGTOU-BUNDLE') { throw "不是 EzLang 语料包：$($c[0])" }
        $hdr = $false; continue
    }
    switch ($c[0]) {
        'meta' { $platform = $c[1]; $game = $c[2]; $title = if ($c.Count -gt 3) { $c[3] } else { '' } }
        'glyphset' { $glyphText = $c[1] }
        'fold' { if ($c.Count -ge 3 -and $c[1]) { $fold[$c[1]] = $c[2] } }
        'rewrite' { if ($c.Count -ge 3 -and $c[1] -and $c[2]) { $words.Add([pscustomobject]@{ Key = $c[1]; Val = $c[2]; Len = $c[1].Length }) } }
        'unit' {
            if ($c.Count -lt 5) { continue }
            $units.Add([pscustomobject]@{
                    Status = [int]$c[1]; Origin = $c[2]; Source = $c[3]; Final = $c[4]; Missing = if ($c.Count -gt 5) { $c[5] } else { '' }
                })
        }
        default { $others.Add($line) }   # 未知行原样保留：端上可能已经加了 glossary 等新层
    }
}
if (-not $platform -or -not $game) { throw "包里没有 meta，无法确定归属" }
$wordsSorted = @($words | Sort-Object -Property @{ Expression = { $_.Len }; Descending = $true })
"包：$platform/$game 标题=$title  unit=$($units.Count) fold=$($fold.Count) rewrite=$($wordsSorted.Count) glyphset=$($glyphText.Length)"

# ---------- 闸门（与端上同源） ----------
# 有字形集就用字形集——那是游戏烤过的字模，比任何字典都准；没有才退回 CP932 代理，并在
# missing 里标 PROXY 让校对界面知道这条的判定不可信。
$sjis = [Text.Encoding]::GetEncoding(932)
$glyphSet = [System.Collections.Generic.HashSet[char]]::new()
foreach ($ch in $glyphText.ToCharArray()) { [void]$glyphSet.Add($ch) }
$proxy = $glyphSet.Count -eq 0
$PUNCT = @('ー', '・', '、', '。', '！', '？', '「', '」', '『', '』', '（', '）', '…', '＝', '※', '：', '；', '·', '×', '÷', '％', '“', '”', '‘', '’', '~', ' ', '%', '-', '+', '=', '<', '>', '(', ')', '[', ']', ':', ';', ',', '.', '/', '"', '''', '！', '？')
function Pass([string]$s) {
    $miss = New-Object 'System.Collections.Generic.List[string]'
    foreach ($ch in $s.ToCharArray()) {
        $k = [string]$ch
        if ($PUNCT -contains $k) { continue }
        if ([int]$ch -le 0x7F) { continue }
        if (-not $proxy) { if ($glyphSet.Contains($ch)) { continue } }
        else {
            $b = $sjis.GetBytes($k)
            if (-not ($b.Length -eq 1 -and $b[0] -eq 0x3F)) { continue }
        }
        $miss.Add($k)
    }
    return , @(($miss | Select-Object -Unique) -join '', ($miss.Count -gt 0))
}
function KanaCount([string]$s) {
    ($s.ToCharArray() | Where-Object { ([int]$_ -ge 0x3040 -and [int]$_ -le 0x30FF) -and $PUNCT -notcontains [string]$_ }).Count
}
function FoldStr([string]$s) {
    if (-not $s) { return $s }
    -join ($s.ToCharArray() | ForEach-Object { if ($fold.Contains([string]$_)) { $fold[[string]$_] } else { $_ } })
}
function ApplyWords([string]$t) {
    if (-not $t -or $wordsSorted.Count -eq 0) { return $t }
    $sb = New-Object System.Text.StringBuilder
    $i = 0
    while ($i -lt $t.Length) {
        $hit = $null
        foreach ($w in $wordsSorted) {
            if ($w.Len -le ($t.Length - $i) -and $t.Substring($i, $w.Len) -eq $w.Key) { $hit = $w; break }
        }
        if ($hit) { [void]$sb.Append($hit.Val); $i += $hit.Len } else { [void]$sb.Append($t[$i]); $i++ }
    }
    return $sb.ToString()
}
# 端上是"折叠 → 词规则 → 再折叠"，这里同序，否则两端定稿会差一个字。
function Normalize([string]$s) { ApplyWords (FoldStr $s) }

# ---------- 取待翻 ----------
$need = New-Object 'System.Collections.Generic.List[string]'
$seen = [System.Collections.Generic.HashSet[string]]::new()
foreach ($u in $units) {
    if ($u.Status -eq 3 -or (-not $u.Final) -or ($IncludeRejected -and $u.Status -eq 2)) {
        $k = $u.Source.Trim()
        if ($k -and $k.Length -le 250 -and $seen.Add($k)) { $need.Add($k) }
    }
}
# 模拟器攒上来的 PENDING 也可能还没进 unit 表（服务只入库不建条），这种情况读 pending.tsv 补。
if ($Limit -gt 0 -and $need.Count -gt $Limit) { $need = @($need | Select-Object -First $Limit) }
New-Item -ItemType Directory -Force -Path (Split-Path $Pending) | Out-Null
[IO.File]::WriteAllLines($Pending, $need, $utf8)
"待翻 $($need.Count) 条 -> $Pending"
if ($need.Count -eq 0 -and -not $Done) { '没有待翻条目，直接产出原包副本。'; if ($Out) { Copy-Item -LiteralPath $Bundle -Destination $Out -Force }; exit 0 }

# ---------- 翻 ----------
$results = @{}
if ($Done -and (Test-Path -LiteralPath $Done)) {
    foreach ($l in [IO.File]::ReadAllLines($Done, $utf8)) {
        $p = $l.Split("`t"); if ($p.Count -ge 2 -and $p[0]) { $results[$p[0]] = $p[1] }
    }
    "读入现成译文 $($results.Count) 条"
} elseif ($Model) {
    if (-not (Test-Path -LiteralPath $Model)) { throw "找不到模型 $Model" }
    $exe = Join-Path $repo 'llama\llama-server.exe'
    if (-not (Test-Path -LiteralPath $exe)) {
        foreach ($c in @($env:LLMWORK, "C:\Users\$env:USERNAME\llmwork")) {
            $t = Join-Path $c 'llama\llama-server.exe'
            if ($c -and (Test-Path -LiteralPath $t)) { $exe = $t; break }
        }
    }
    if (-not (Test-Path -LiteralPath $exe)) { throw "找不到 llama-server.exe（-Model 旁边要有可执行文件，或设 LLMWORK）" }

    # 可用字符集 = 字形集 + 折叠目标 + 词规则目标里出现过的字。这是端上真正画得出来的东西。
    $allowed = [System.Collections.Generic.HashSet[char]]::new()
    foreach ($ch in $glyphText.ToCharArray()) { [void]$allowed.Add($ch) }
    foreach ($v in $fold.Values) { foreach ($ch in ([string]$v).ToCharArray()) { [void]$allowed.Add($ch) } }
    foreach ($w in $wordsSorted) { foreach ($ch in $w.Val.ToCharArray()) { [void]$allowed.Add($ch) } }
    $allowStr = -join ($allowed | Where-Object { $_ -ne ' ' } | Sort-Object)
    "可用字符 $($allowStr.Length) 个（闸门模式 $(if ($proxy) { 'CP932 代理' } else { '实测字形集' })）"

    function New-Prompt([string]$jp, [string]$hint) {
        $sb = New-Object System.Text.StringBuilder
        [void]$sb.AppendLine("这是《$title》的界面与对话文本。")
        [void]$sb.AppendLine('要求：')
        [void]$sb.AppendLine('1、只翻译，不要解释，只输出译文一行；')
        [void]$sb.AppendLine('2、译文里的汉字只能从这里选，用了别的字游戏画不出来：')
        [void]$sb.AppendLine($allowStr)
        [void]$sb.AppendLine('3、禁止输出假名（ひらがな/カタカナ）；需要语气词时用中文语气字；')
        [void]$sb.AppendLine('4、%d %s %f \n 这类占位符原样保留；数字与人名的读法保持一致；')
        [void]$sb.AppendLine('5、译文要短，符合中文游戏用语习惯。')
        if ($hint) { [void]$sb.AppendLine("6、上一次译成「$($hint.Item1)」，其中的 $($hint.Item2) 图集里没有字模，请换用可用字符重译。") }
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('待翻译：')
        [void]$sb.AppendLine($jp)
        return $sb.ToString()
    }

    Get-Process llama-server -EA SilentlyContinue | Stop-Process -Force
    Start-Sleep -Seconds 1
    $log = Join-Path $repo 'out\pc_server.log'
    New-Item -ItemType Directory -Force -Path (Split-Path $log) | Out-Null
    $sa = @('-m', $Model, '--port', "$Port", '-t', "$Threads", '-tb', "$Threads", '-c', '4096',
            '--temp', '0.3', '--top-p', '0.6', '--top-k', '20', '--repeat-penalty', '1.05', '--no-warmup')
    $srv = Start-Process -FilePath $exe -ArgumentList $sa -RedirectStandardError $log -PassThru -WindowStyle Hidden
    $up = $false
    for ($i = 0; $i -lt 120; $i++) {
        Start-Sleep -Milliseconds 800
        try { Invoke-WebRequest "http://127.0.0.1:$Port/health" -TimeoutSec 3 -UseBasicParsing | Out-Null; $up = $true; break } catch { }
    }
    if (-not $up) { Get-Content $log -Tail 20 -EA SilentlyContinue; throw 'llama-server 起不来' }
    "server up pid=$($srv.Id)"

    function Ask([string]$jp, $hint) {
        $body = @{
            messages    = @(@{ role = 'user'; content = (New-Prompt $jp $hint) })
            max_tokens  = $MaxTok
            temperature = 0.3; 'top_p' = 0.6; 'top_k' = 20; seed = 42
            stop        = @('<|end|>', '<|message|>', '</think>')
        } | ConvertTo-Json -Depth 6 -Compress
        try {
            $r = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/v1/chat/completions" -Method Post `
                    -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -TimeoutSec 180
            return (($r.choices[0].message.content) -replace "[\r\n]+", '').Trim()
        } catch { return '' }
    }

    $sw = [Diagnostics.Stopwatch]::StartNew(); $n = 0; $ok = 0
    foreach ($jp in $need) {
        $best = ''; $bestMiss = ''
        for ($try = 0; $try -le $Retries; $try++) {
            $raw = Ask $jp $(if ($try -gt 0) { , @($best, $bestMiss) } else { $null })
            if (-not $raw) { continue }
            $cand = Normalize $raw
            if ((KanaCount $cand) -gt 0) { $best = $cand; $bestMiss = '假名'; continue }
            $g = Pass $cand
            $best = $cand; $bestMiss = $g[0]
            if (-not $g[1]) { $ok++; break }
        }
        if ($best) { $results[$jp] = $best }
        $n++
        if ($n % 25 -eq 0) { "  $n/$($need.Count)  $($sw.Elapsed.TotalSeconds.ToString('0'))s  过闸=$ok" }
    }
    $sw.Stop()
    Stop-Process -Id $srv.Id -Force -EA SilentlyContinue
    "翻译完成 $n 条，一次过闸 $ok，耗时 $([math]::Round($sw.Elapsed.TotalSeconds,0))s"
} else {
    '未给 -Model/-Done：只导出待翻清单，不改包。'
    exit 0
}

# ---------- 回灌 ----------
if (-not $Out) { throw '写回需要 -Out' }
$bySource = @{}
foreach ($u in $units) { $bySource[$u.Source] = $u }
$added = 0; $updated = 0; $rej = 0
foreach ($kv in $results.GetEnumerator()) {
    $final = Normalize $kv.Value
    if (-not $final) { continue }
    $g = Pass $final
    $miss = $g[0]
    $kana = (KanaCount $final) -gt 0
    $status = if ($kana) { 2 } elseif ($g[1]) { 2 } elseif ($final -ne (FoldStr $kv.Value)) { 1 } else { 0 }
    if ($status -eq 2) { $rej++ }
    $mark = if ($kana) { '假名未清' } elseif ($proxy) { if ($miss) { "$miss PROXY" } else { 'PROXY' } } else { $miss }
    if ($bySource.ContainsKey($kv.Key)) {
        $u = $bySource[$kv.Key]; $u.Final = $final; $u.Status = $status; $u.Missing = $mark; $u.Origin = 'model'; $updated++
    } else {
        $units.Add([pscustomobject]@{ Status = $status; Origin = 'model'; Source = $kv.Key; Final = $final; Missing = $mark })
        $bySource[$kv.Key] = $units[$units.Count - 1]; $added++
    }
}

$lines = New-Object 'System.Collections.Generic.List[string]'
$lines.Add((Row @('EZLANG-BUNDLE', '1')))
$lines.Add((Row @('meta', $platform, $game, $title)))
if ($glyphText) { $lines.Add((Row @('glyphset', $glyphText))) }
foreach ($k in $fold.Keys) { $lines.Add((Row @('fold', $k, [string]$fold[$k]))) }
foreach ($w in $wordsSorted) { $lines.Add((Row @('rewrite', $w.Key, $w.Val))) }
foreach ($extra in $others) { $lines.Add($extra) }
foreach ($u in $units) { $lines.Add((Row @('unit', [string]$u.Status, $u.Origin, $u.Source, $u.Final, $u.Missing))) }
New-Item -ItemType Directory -Force -Path (Split-Path $Out) | Out-Null
[IO.File]::WriteAllLines($Out, $lines, $utf8)
"fold=$($fold.Count) rewrite=$($wordsSorted.Count) unit=$($units.Count) 新增=$added 更新=$updated 被拒=$rej$(if ($proxy) { ' （CP932 代理判定，端上需复核）' })"
"out=$Out size=$((Get-Item $Out).Length)"
'下一步：把这个包导入 EzLang（界面"导入"或 adb push 后走 com.ezlang.extra.IMPORT_PATH），再点「重判全部」。'
