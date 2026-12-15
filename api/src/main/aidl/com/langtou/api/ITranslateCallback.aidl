package com.langtou.api;

import com.langtou.api.TranslationResult;
import android.os.Bundle;

/**
 * 所有耗时操作的回传通道。全部 oneway：调用方（可能是游戏主线程所在的模拟器）
 * 永远不需要为服务的进度付出同步等待成本。
 */
oneway interface ITranslateCallback {

    /** 会话状态变化。stage: queued | running | done | cancelled | failed */
    void onStage(String sessionId, String stage, in Bundle info);

    /**
     * 增量结果。一次回调携带一批（建议 64~256 条），调用方可以边收边落盘，
     * 不必等整个会话结束——游戏随时可能被关掉。
     */
    void onBatch(String sessionId, in List<TranslationResult> results);

    /**
     * 会话完成。stats: { total, modelPass, folded, rejected, seconds, tokPerSec }
     */
    void onDone(String sessionId, in Bundle stats);

    /** 不可恢复错误。 */
    void onError(String sessionId, int code, String message);
}
