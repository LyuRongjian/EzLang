// LangToU 翻译服务协议。版本 2（v2 新增 runCommand）。
//
// 边界约定（不可违反）：
//   1. 服务只处理「文本 -> 文本」。内存偏移、表结构、注入时机全部由模拟器负责，
//      服务永远不知道也不该知道 guest 地址的存在。
//   2. 所有语料按 (platform, gameId) 命名空间隔离，不存在跨游戏生效的条目。
//   3. lookup() 位于游戏热路径，必须无锁、无 IO、无模型推理，只做哈希查表。
//      需要模型的一律走 requestReTranslate()/submitTexts()，异步返回。
package com.langtou.api;

import com.langtou.api.TranslationResult;
import com.langtou.api.ITranslateCallback;
import android.os.Bundle;

interface ILangToU {

    // ---------- 握手 ----------
    /** 协议版本，向后不兼容时递增。模拟器必须校验后再调用其它方法。 */
    int protocolVersion();
    /** { "backends":["hy-mt3","mlkit"], "modelReady":bool, "maxBatch":int } */
    Bundle capabilities();

    // ---------- 字形集（每个游戏不同，由模拟器实测上报） ----------
    /**
     * glyphs = 这个游戏字图集实际能画出的字符。传 null 表示"用服务默认判据"，
     * 服务会退回 Shift_JIS 代理并在结果里标记 gateProvisional=1。
     */
    void setGlyphSet(String platform, String gameId, String glyphs);
    String getGlyphSet(String platform, String gameId);

    // ---------- 会话：批量送翻 ----------
    /**
     * config: { "platform":String, "gameId":String, "source":"jpn_Jpan",
     *           "target":"zho_Hans", "titleName":String?, "glossary":Bundle? }
     * 返回 sessionId。同一 (platform,gameId) 可并发多个会话。
     */
    String beginSession(in Bundle config);

    /** 入队待翻文本，返回本次新接受的条数（已在库中的按去重丢弃）。 */
    int submitTexts(String sessionId, in List<String> texts);

    /** 结束提交并开始跑；结果通过 callback 分块流式回传。 */
    void runSession(String sessionId, ITranslateCallback cb);

    /** 异步重译单条，hint 为自然语言要求（"这里要译成突刺，是长枪动作"）。 */
    void requestReTranslate(String sessionId, String text, String hint,
                            String previousAttempt, ITranslateCallback cb);

    void cancelSession(String sessionId);

    // ---------- 热路径查表 ----------
    /** 命中返回最终串；未命中返回 null。绝不阻塞。 */
    String lookup(String platform, String gameId, String text);

    /** 批量查表，顺序与入参一致，未命中位置为 null。 */
    List<String> lookupBatch(String platform, String gameId, in List<String> texts);

    // ---------- 人工定稿（覆盖模型结果） ----------
    /** final_ 为 null 表示撤销人工定稿，恢复模型结果。 */
    void override(String platform, String gameId, String text, String final_);

    /**
     * 执行一句自然语言指令并同步返回给人看的说明。
     *
     * 这条路径不碰模型：它改的是约束层（字形/词/术语）与整句定稿，并按新规则重刷受影响
     * 的既有译文。界面上"说了话却没生效"是不可接受的，所以返回值必须把改了几条讲清楚。
     *
     * input 例："「黑」用「黒」"、"「仲間」统一译成「同伴」"、
     *          "「原文」改成「译文」"、"撤销「仲間」"、"查 仲間"、"重判全部"。
     * selected 为界面当前选中原文，供"这句改成「X」"这类无主语指令；无选中传 null。
     */
    String runCommand(String platform, String gameId, String input, String selected);

    // ---------- 导出 / 导入 ----------
    /** 返回一个可读的 pipe/fd，内容为可移植语料包（见 LangToUBundle 文档）。 */
    ParcelFileDescriptor exportBundle(String platform, String gameId, in Bundle opts);

    /** 导入语料包，返回 { "imported":int, "skipped":int, "conflicts":int }。 */
    Bundle importBundle(in ParcelFileDescriptor pfd, boolean overwriteExisting);

    // ---------- 状态 ----------
    /** { "dbEntries":int, "modelLoaded":bool, "modelBytes":long, "ramPeakMb":int } */
    Bundle stats();
}
