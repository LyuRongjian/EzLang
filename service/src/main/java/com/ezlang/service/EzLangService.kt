package com.ezlang.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import com.ezlang.api.IEzLang
import com.ezlang.api.ITranslateCallback
import com.ezlang.api.EzLangClient
import com.ezlang.api.TranslationResult
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * EzLang 服务端。
 *
 * 同一时刻只跑一个会话：模型推理会吃满 CPU 与内存，并发只会互相拖慢，
 * 还给手机叠加不必要的内存压力。排队更可控，也更符合"翻译是准备工作，不是游戏的一部分"。
 */
class EzLangService : Service() {

    private lateinit var corpus: Corpus
    private val hub = BackendHub()

    /** 自然语言改翻译的执行器；复用服务的策略缓存与失效路径，避免出现第二个闸门。 */
    private val commands by lazy { CommandRunner(corpus, ::policyFor, ::invalidate) { hub.ready } }

    private val worker: Executor = Executors.newSingleThreadExecutor { r ->
        // 线程工厂里显式设 Android 后台优先级，否则批量翻译会跟游戏渲染抢 CPU。
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "ezlang-worker")
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    /** 按命名空间缓存装配好的约束管线，避免每条文本重建词表。 */
    private val policyCache = ConcurrentHashMap<String, Policy>()

    /** 热路径内存表：`platform/gameId\u0000原文` -> 译文。模拟器查表不该落到 SQL。 */
    private val hot = ConcurrentHashMap<String, String>()

    @Volatile
    private var busy = false

    private class Session(
        val id: String,
        val platform: String,
        val gameId: String,
        val queued: ArrayList<String> = ArrayList(),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val done: AtomicInteger = AtomicInteger(0),
        var total: Int = 0,
        var callback: ITranslateCallback? = null,
    ) {
        val running = AtomicBoolean(false)
    }

    override fun onCreate() {
        super.onCreate()
        corpus = Corpus(applicationContext)
        // 外部目录 models/ 里放了 gguf 就挂上本地 llama.cpp 后端；没放则保持 NullBackend，只查语料。
        LlamaBackend.discover(java.io.File(getExternalFilesDir(null) ?: filesDir, "models"))?.let { hub.install(it) }
        ensureChannel()
        Log.i(TAG, "EzLang up; backend=${hub.active.id} ready=${hub.ready}")
    }

    override fun onBind(intent: Intent?): android.os.IBinder = Stub()

    // ---------- 约束装配 ----------

    private fun nsKey(platform: String, gameId: String) = "$platform/$gameId"

    /**
     * 装配该游戏当前生效的策略。模拟器上报过 glyphset 就用实测字形集，
     * 否则退回 Shift_JIS 代理判据，并把结果标成待复核。
     */
    private fun policyFor(platform: String, gameId: String): Policy =
        policyCache.getOrPut(nsKey(platform, gameId)) {
            val fold = LinkedHashMap<Char, String>()
            for ((k, v) in corpus.constraints(platform, gameId, "fold")) if (k.isNotEmpty()) fold[k[0]] = v
            val rewrite = corpus.constraints(platform, gameId, "rewrite").map { it.first to it.second }
            val glyph = corpus.constraints(platform, gameId, "glyphset").firstOrNull()?.second.orEmpty()
            Policy(if (glyph.isEmpty()) null else glyph.toSet(), fold, rewrite)
        }

    /** 字形集或词表变了：闸门要立刻按新事实重算，缓存的查表结果也不能再信。 */
    private fun invalidate(platform: String, gameId: String) {
        policyCache.remove(nsKey(platform, gameId))
        hot.keys.retainAll { !it.startsWith("${nsKey(platform, gameId)}\u0000") }
    }

    // ---------- Binder ----------

    inner class Stub : IEzLang.Stub() {

        override fun protocolVersion(): Int = EzLangClient.PROTOCOL_VERSION

        override fun capabilities(): Bundle = Bundle().apply {
            putStringArray("backends", hub.active.id.split(',').toTypedArray())
            putBoolean("modelReady", hub.ready)
            putLong("modelBytes", hub.active.bytes)
            putInt("maxBatch", MAX_BATCH)
            putInt("protocol", EzLangClient.PROTOCOL_VERSION)
        }

        override fun setGlyphSet(platform: String, gameId: String, glyphs: String?) {
            enforceCaller("setGlyphSet")
            require(platform.isNotBlank() && gameId.isNotBlank()) { "setGlyphSet 需要 platform 与 gameId" }
            if (glyphs == null) {
                corpus.setConstraints(platform, gameId, "glyphset", emptyList())
            } else {
                corpus.setConstraints(platform, gameId, "glyphset", listOf("" to glyphs))
            }
            invalidate(platform, gameId)
            Log.i(TAG, "glyphset ${platform}/${gameId} = ${glyphs?.length ?: 0} chars (provisional=${glyphs.isNullOrEmpty()})")
        }

        override fun getGlyphSet(platform: String, gameId: String): String =
            corpus.constraints(platform, gameId, "glyphset").firstOrNull()?.second.orEmpty()

        override fun beginSession(config: Bundle): String {
            enforceCaller("beginSession")
            val platform = config.getString(KEY_PLATFORM).orEmpty()
            val gameId = config.getString(KEY_GAME).orEmpty()
            require(platform.isNotBlank()) { "beginSession 需要 platform" }
            require(gameId.isNotBlank()) { "beginSession 需要 gameId" }
            val title = config.getString(KEY_TITLE)
            if (!title.isNullOrEmpty()) {
                val old = corpus.constraints(platform, gameId, "title").firstOrNull()?.second.orEmpty()
                if (old != title) corpus.setConstraints(platform, gameId, "title", listOf("" to title))
            }
            val id = "${platform}_${gameId}_${System.currentTimeMillis()}"
            sessions[id] = Session(id, platform, gameId)
            return id
        }

        /**
         * 入队即落库（status=PENDING）。这样进程被系统杀掉时，已收集的语料不会丢，
         * 下次会话还能接着翻。
         */
        override fun submitTexts(sessionId: String, texts: List<String>): Int {
            enforceCaller("submitTexts")
            val s = sessions[sessionId] ?: throw IllegalStateException("会话不存在：$sessionId")
            val clean = ArrayList<String>(texts.size)
            for (t in texts) {
                val v = t.trim()
                if (v.isNotEmpty() && v.length <= MAX_SOURCE_LEN) clean += v
            }
            val accepted = corpus.stage(s.platform, s.gameId, clean)
            synchronized(s.queued) { s.queued.addAll(clean) }
            return accepted
        }

        override fun runSession(sessionId: String, cb: ITranslateCallback?) {
            enforceCaller("runSession")
            val s = sessions[sessionId] ?: throw IllegalStateException("会话不存在：$sessionId")
            s.callback = cb
            if (busy) {
                error(s, ERR_BUSY, "已有会话在跑，请等它结束")
                return
            }
            // 取该命名空间下全部待翻项，而不是只取本次提交的：多次进入游戏的积累应该一次消化掉。
            val pending = corpus.review(s.platform, s.gameId, TranslationResult.PENDING, Int.MAX_VALUE, 0)
                .map { it.source }
            s.total = pending.size
            if (pending.isEmpty()) {
                stage(s, STAGE_DONE, Bundle().apply { putInt("total", 0) })
                return
            }
            if (!hub.ready) {
                error(s, ERR_NO_MODEL, "没有可用翻译模型：仍可导入语料包，或先在设置里放置模型权重")
                return
            }
            busy = true
            startForegroundCompat("待翻 ${pending.size} 条")
            worker.execute {
                try {
                    drain(s, pending)
                } finally {
                    busy = false
                    s.running.set(false)
                    stopForegroundCompat()
                }
            }
        }

        override fun requestReTranslate(
            sessionId: String,
            text: String,
            hint: String?,
            previousAttempt: String?,
            cb: ITranslateCallback?,
        ) {
            enforceCaller("requestReTranslate")
            val src = text.trim()
            if (src.isEmpty()) return
            val base = sessions[sessionId] ?: sessions.values.firstOrNull()
            val platform = base?.platform ?: DEFAULT_PLATFORM
            val gameId = base?.gameId ?: DEFAULT_GAME
            if (cb != null && base != null) base.callback = cb
            val target = base ?: Session(sessionId, platform, gameId)
            if (!hub.ready) {
                error(target, ERR_NO_MODEL, "没有可用翻译模型")
                return
            }
            worker.execute {
                // 把上一版结果和用户的意见一起回喂：这就是"对话式重译"的全部实现，
                // 不需要微调模型，也不需要模型支持多轮会话。
                val composed = composeHint(hint, previousAttempt)
                val glossary = corpus.constraints(platform, gameId, "glossary")
                val out = hub.translate(listOf(src), glossary, composed).firstOrNull()
                val res = if (out == null) {
                    TranslationResult(src, "", TranslationResult.REJECTED, origin = TranslationResult.ORIGIN_MODEL)
                } else {
                    policyFor(platform, gameId).finalise(src, out)
                }
                if (res.injectable) corpus.put(platform, gameId, res, keepManual = false)
                hot.remove("$platform/$gameId\u0000$src")
                emit(target, listOf(res))
                stage(target, STAGE_RUNNING, Bundle().apply { putString("last", "retranslate:${res.status}") })
            }
        }

        override fun cancelSession(sessionId: String) {
            enforceCaller("cancelSession")
            sessions[sessionId]?.cancelled?.set(true)
        }

        /**
         * 游戏线程会调这里：不鉴权（同进程 UI 也要能查）、不抛异常、不查模型。
         * 未命中一律返回 null，让调用方保留原文。
         */
        override fun lookup(platform: String, gameId: String, text: String): String? {
            if (text.isEmpty()) return null
            val key = "$platform/$gameId\u0000$text"
            hot[key]?.let { return it }
            val hit = runCatching { corpus.lookup(platform, gameId, text) }.getOrNull() ?: return null
            if (hot.size < HOT_MAX) hot[key] = hit
            return hit
        }

        override fun lookupBatch(platform: String, gameId: String, texts: List<String>): List<String?> {
            if (texts.isEmpty()) return emptyList()
            val out = ArrayList<String?>(texts.size)
            val misses = ArrayList<String>()
            val idx = ArrayList<Int>()
            for (i in texts.indices) {
                val t = texts[i]
                val hit = hot["$platform/$gameId\u0000$t"]
                if (hit != null) out += hit else { out += null; misses += t; idx += i }
            }
            if (misses.isNotEmpty()) {
                val fetched = runCatching { corpus.lookupBatch(platform, gameId, misses) }.getOrDefault(misses.map { null })
                fetched.forEachIndexed { n, v ->
                    if (v != null) {
                        out[idx[n]] = v
                        if (hot.size < HOT_MAX) hot["$platform/$gameId\u0000${misses[n]}"] = v
                    }
                }
            }
            return out
        }

        override fun override(platform: String, gameId: String, text: String, final_: String?) {
            enforceCaller("override")
            val src = text.trim()
            if (src.isEmpty()) return
            if (final_.isNullOrBlank()) {
                corpus.setManual(platform, gameId, src, null)
            } else {
                // 人工定稿不过闸门：这是显式指令，越过自动判断。
                corpus.setManual(platform, gameId, src, final_.trim())
                hot["$platform/$gameId\u0000$src"] = final_.trim()
            }
        }

        /**
         * 自然语言改翻译。与 [override] 的区别是刻意的：
         * override 是显式兜底通道，写什么算什么；这里必须过闸门，因为用户说的
         * 「这句改成 X」十次里有几次带的正是图集画不出来的字形（黑/德/增），
         * 静默写进去只会得到"改完还是日文"。能折叠的自动折，折不动的当场说清楚。
         */
        override fun runCommand(platform: String, gameId: String, input: String, selected: String?): String {
            enforceCaller("runCommand")
            if (input.isBlank()) return ""
            return commands.run(platform, gameId, input, selected?.trim().orEmpty().ifEmpty { null })
        }

        /**
         * 导出走管道：binder 调用立刻返回读端，写出在后台线程做。
         * 几千条语料如果在 binder 线程里写完，客户端会先超时。
         */
        override fun exportBundle(platform: String, gameId: String, opts: Bundle?): ParcelFileDescriptor {
            enforceCaller("exportBundle")
            val (read, write) = ParcelFileDescriptor.createPipe()
            worker.execute {
                runCatching {
                    BufferedOutputStream(FileOutputStream(write.fileDescriptor)).use { out ->
                        BundleIO.export(
                            out, platform, gameId,
                            corpus.constraints(platform, gameId, "title").firstOrNull()?.second ?: gameId,
                            getGlyphSet(platform, gameId),
                            corpus.constraints(platform, gameId, "fold").map { it.first to it.second },
                            corpus.constraints(platform, gameId, "glossary").map { it.first to it.second },
                            corpus.constraints(platform, gameId, "rewrite").map { it.first to it.second },
                            corpus.all(platform, gameId),
                        )
                        out.flush()
                    }
                }.onFailure { Log.e(TAG, "export failed", it) }
                runCatching { write.close() }
            }
            return read
        }

        /** 导入的目标命名空间取自包内 meta，不接受外部指定：否则把 A 游戏的包写进 B 游戏会静默错位。 */
        override fun importBundle(pfd: ParcelFileDescriptor, overwriteExisting: Boolean): Bundle {
            enforceCaller("importBundle")
            val rep = try {
                FileInputStream(pfd.fileDescriptor).use { BundleIO.import(it, corpus, overwriteExisting) }
            } catch (t: Throwable) {
                Log.e(TAG, "import failed", t)
                return Bundle().apply {
                    putInt("imported", 0)
                    putInt("skipped", 0)
                    putInt("conflicts", 0)
                    putString("error", t.message ?: t.javaClass.simpleName)
                }
            }
            invalidate(rep.platform, rep.game)
            return Bundle().apply {
                putInt("imported", rep.units)
                putInt("skipped", rep.skipped)
                putInt("conflicts", rep.conflicts)
                putInt("fold", rep.fold)
                putInt("glossary", rep.glossary)
                putInt("rewrite", rep.rewrite)
                putInt("glyphChars", rep.glyphSetChars)
                putString("platform", rep.platform)
                putString("game", rep.game)
            }
        }

        override fun stats(): Bundle = Bundle().apply {
            putInt("dbEntries", corpus.unitCount())
            putInt("pending", corpus.pendingTotal())
            putBoolean("modelLoaded", hub.ready)
            putLong("modelBytes", hub.active.bytes)
            putString("backend", hub.active.id)
            putBoolean("sessionBusy", busy)
        }
    }

    // ---------- 会话推进 ----------

    private fun drain(s: Session, pending: List<String>) {
        val policy = policyFor(s.platform, s.gameId)
        val glossary = corpus.constraints(s.platform, s.gameId, "glossary")
        val started = System.currentTimeMillis()
        var modelPass = 0
        var folded = 0
        var rejected = 0
        stage(s, STAGE_RUNNING, Bundle().apply { putInt("total", pending.size) })
        try {
            var i = 0
            while (i < pending.size) {
                if (s.cancelled.get()) {
                    stage(s, STAGE_CANCELLED, Bundle().apply { putInt("done", s.done.get()) })
                    return
                }
                val chunk = pending.subList(i, minOf(i + BATCH, pending.size)).toList()
                val raw = hub.translate(chunk, glossary, null)
                val results = ArrayList<TranslationResult>(chunk.size)
                chunk.forEachIndexed { n, src ->
                    val r = policy.finalise(src, raw.getOrElse(n) { null } ?: "")
                    results += r
                    when (r.status) {
                        TranslationResult.REJECTED -> rejected++
                        TranslationResult.FOLDED -> folded++
                        else -> modelPass++
                    }
                }
                // 边收边落盘：中途被杀也不丢已完成的部分。
                for (r in results) corpus.put(s.platform, s.gameId, r, keepManual = true)
                emit(s, results)
                i += chunk.size
                s.done.addAndGet(chunk.size)
                updateNotification("正在翻译 ${s.done.get()}/${s.total}")
            }
            val secs = (System.currentTimeMillis() - started) / 1000.0
            stage(s, STAGE_DONE, Bundle().apply {
                putInt("total", pending.size)
                putInt("modelPass", modelPass)
                putInt("folded", folded)
                putInt("rejected", rejected)
                putDouble("seconds", secs)
                if (secs > 0) putFloat("linesPerSec", (pending.size / secs).toFloat())
                putInt("droppedRewrites", policy.droppedRewrites)
            })
        } catch (t: Throwable) {
            Log.e(TAG, "session ${s.id} failed", t)
            error(s, ERR_INTERNAL, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun emit(s: Session, results: List<TranslationResult>) {
        val cb = s.callback ?: return
        runCatching { cb.onBatch(s.id, results) }.onFailure { s.callback = null }
    }

    private fun stage(s: Session, stage: String, info: Bundle) {
        val cb = s.callback ?: return
        runCatching { cb.onStage(s.id, stage, info) }
    }

    private fun error(s: Session, code: Int, message: String) {
        Log.w(TAG, "session error $code: $message")
        val cb = s.callback ?: return
        runCatching { cb.onError(s.id, code, message) }
    }

    private fun composeHint(hint: String?, previous: String?): String? {
        val parts = ArrayList<String>(2)
        if (!previous.isNullOrBlank()) parts += "上一版译文「$previous」不合适"
        if (!hint.isNullOrBlank()) parts += hint
        return parts.joinToString("，").ifBlank { null }
    }

    /** 只有声明了 TRANSLATE 权限的调用方可改语料与跑会话；自身界面（同 uid）放行。 */
    private fun enforceCaller(what: String) {
        if (Binder.getCallingUid() == Process.myUid()) return
        enforceCallingPermission(PERM_TRANSLATE, "调用 EzLang $what")
    }

    // ---------- 前台通知 ----------

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHAN) == null) {
            nm.createNotificationChannel(NotificationChannel(CHAN, "翻译任务", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHAN)
            .setContentTitle("EzLang 翻译服务")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()

    private fun startForegroundCompat(text: String) {
        runCatching { startForeground(N_ID, buildNotification(text)) }
    }

    private fun updateNotification(text: String) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(N_ID, buildNotification(text)) }
    }

    private fun stopForegroundCompat() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        sessions.values.forEach { it.cancelled.set(true) }
        runCatching { hub.active.close() }
        runCatching { corpus.close() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "EzLang"
        private const val CHAN = "ezlang.work"
        private const val N_ID = 4101
        private const val PERM_TRANSLATE = "com.ezlang.permission.TRANSLATE"

        private const val MAX_BATCH = 256
        private const val BATCH = 24
        private const val MAX_SOURCE_LEN = 256
        private const val HOT_MAX = 20000
        private const val DEFAULT_PLATFORM = "wiiu"
        private const val DEFAULT_GAME = "unknown"

        const val KEY_PLATFORM = "platform"
        const val KEY_GAME = "gameId"
        const val KEY_TITLE = "titleName"

        const val STAGE_QUEUED = "queued"
        const val STAGE_RUNNING = "running"
        const val STAGE_DONE = "done"
        const val STAGE_CANCELLED = "cancelled"
        const val STAGE_FAILED = "failed"

        const val ERR_NO_MODEL = 1
        const val ERR_BUSY = 2
        const val ERR_INTERNAL = 3

        /** 模拟器侧统一入口动作，与 api 模块保持一致。 */
        const val ACTION_BIND = "com.ezlang.api.IEzLang"
    }
}
