# LangToU 接口契约 v1

给"游戏启动前做批量预译"的独立服务 APK。模拟器与它之间只有**文本**这一种数据，
没有任何内存地址、偏移、偏移表的概念。

## 边界（违反即设计错误）

1. **服务只管文本进、文本出。** guest 内存布局、表发现、注入时机、渲染替换全在模拟器侧。
   服务永远不知道某个字符串在游戏里占哪个地址，因此换游戏不需要改服务。
2. **所有语料按 `(platform, gameId)` 隔离。** 不存在跨游戏生效的词条。
   这条是修掉旧实现的问题：`manual.txt / glossary.txt / rewrite.txt` 曾是全 app 共享的，
   一个游戏的译名会污染其它游戏。
3. **`lookup()` 在热路径上。** 它只做哈希查表，无锁、无 IO、无模型推理、不抛异常。
   任何需要模型的一律走 `submitTexts()/runSession()/requestReTranslate()` 异步回传。
4. **LangToU 不可用绝不能影响模拟器启动。** `LangToUClient` 吞掉所有异常返回 null，
   模拟器据此退回内置翻译。没装、被卸载、版本不匹配都走这条路。

## 控制面 / 数据面分离

Android 11+ 分区存储下，两个 app 互相读写对方私有外部目录都被拒绝（已实测）。
所以：

- **控制面**：Binder（AIDL `ILangToU`）。文本、配置、状态。
- **数据面**：`ParcelFileDescriptor`。导入接受调用方给的 fd，导出由服务建 pipe 返回读端。
  谁持有 fd，谁就有数据的读写权，不需要任何存储权限。

## 接入一个新的模拟器

```kotlin
// 1. 依赖 :api（或它的 aar），并在自己的 manifest 里声明
<uses-permission android:name="com.langtou.permission.TRANSLATE" />

// 2. 绑定 + 校验协议；失败就退回内置翻译
val client = LangToUClient(context)
if (!client.connect()) return

// 3. 上报实测字形集（可选但强烈建议：不报就退回 Shift_JIS 代理判据，结果标待复核）
client.setGlyphSet("wiiu", "BHBP01", String(atlasChars))

// 4. 收集文本 -> 送翻（游戏未运行时跑，不与模拟器抢内存）
val sid = client.beginSession(Bundle().apply {
    putString("platform", "wiiu"); putString("gameId", "BHBP01"); putString("titleName", "怪物猎人3G")
}) ?: return
client.submit(sid, discoveredStrings)
client.run(sid, callback)                  // onBatch 增量回传，边收边落盘

// 5. 游玩时查表（渲染线程可直接调）
val cn = client.lookup("wiiu", "BHBP01", jp) ?: jp     // 未命中保留原文
```

新模拟器不需要移植折叠表、闸门、校对界面——那些都在服务里，且与模型无关。

## 可移植语料包（`.ltu`）

纯文本、一行一条、制表符分隔，`\` 转义 `\t \n \\`。刻意不用 JSON 或直接拷 SQLite：
schema 一变旧备份就废，而文本能 diff、能手改、能让 PC 批处理直接产出。

```
LANGTOU-BUNDLE	1
meta	wiiu	BHBP01	怪物猎人3G
glyphset	<图集实测字符，可为空>
fold	黑	黒              # 空值 = 删除该字
glossary	仲間	同伴
rewrite	柜台	櫃台
unit	0	manual	プラチナニードル	白金針	<缺字列表>
```

字段：`unit` 依次是 `status origin source final missing`。
`status`：0 READY / 1 FOLDED / 2 REJECTED / 3 PENDING，只有 0、1 可注入。

**gameId 必须等于模拟器取词时传的那个值**，不能靠人手敲外部惯用码。
AndWellU 一律用 titleId（`0005000010104d00` = MH3G HD 日版，取自 `title_list_cache.xml`），
所以包名也是 `wiiu-0005000010104d00.ltu`。写成 Cemu 社区惯用的 8 位区域码（如 `BHBP01`）
看着顺眼，但那是另一套标识，模拟器永远不会拿它来查表，结果就是一份静默查不到的孤儿语料。

**导入语义**：`origin=manual` 的条目视为人工定稿，默认不被模型结果覆盖；
包里没有的条目不动；命名空间取自包内 `meta`，不接受外部指定（防止把 A 游戏的包写进 B）。

## 闸门：谁说了算

**端上 `Policy` 是唯一裁判。** PC 侧工具不再写 status（`.NET CP932` 是 JIS X 0208 的超集，
含 NEC/IBM 扩展，会把端上画不出来的字判成"可以"——历史上 79 条「黑」就是这么静默退回日文的）。

三条硬规则写在 `Policy.kt` 顶部注释里，都有对应回归测试：
折叠后匹配、目标被折叠改写则整条作废、键在装载时折叠且只跑一轮。

## 版本

改语义必须 +1 `LangToUClient.PROTOCOL_VERSION`；客户端握手时校验，不匹配即退回内置翻译，
不做"尽力兼容"。
