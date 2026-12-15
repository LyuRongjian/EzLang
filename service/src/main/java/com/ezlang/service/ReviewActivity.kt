package com.ezlang.service

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.ezlang.api.IEzLang
import com.ezlang.api.ITranslateCallback
import com.ezlang.api.TranslationResult
import java.io.BufferedInputStream
import java.io.File
import kotlin.concurrent.thread

/**
 * 校对界面。
 *
 * 它同时是契约的第一个消费者：所有写操作（定稿、重译、跑会话、导入导出）都走 Binder，
 * 只有列表读取直接用本地 DB——几万条语料不适合走 binder 传输，而接口本身也因此
 * 在真机上被真实调用过，不是纸面协议。
 *
 * 只用框架控件与 DeviceDefault 主题：一个后台服务没必要为界面带 10MB 的 appcompat/material。
 */
class ReviewActivity : Activity() {

    private var svc: IEzLang? = null
    private lateinit var corpus: Corpus

    private lateinit var gameSpinner: Spinner
    private lateinit var filterGroup: RadioGroup
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var runButton: Button
    private var cmdButton: Button? = null

    private var games: List<Corpus.Game> = emptyList()
    private var filter = FILTER_ALL
    private var rows: List<TranslationResult> = emptyList()

    /** 绑定是异步的，adb 传进来的导入路径要等连上服务再执行。 */
    private var pendingImportPath: String? = null

    /** 同上：adb 传进来的自然语言指令。真机验证不必依赖软键盘。 */
    private var pendingCommand: String? = null
    private var pendingExportPath: String? = null

    /** adb 指定的当前游戏（platform/gameId 或裸 gameId）。多游戏共存时必须能指定，
     *  否则 adb 流程只能操作 Spinner 停在第一个游戏上。 */
    private var pendingGameKey: String? = null
    private var commandInput: EditText? = null
    private var selectedSource: String? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: android.os.IBinder?) {
            svc = IEzLang.Stub.asInterface(service)
            runButton.isEnabled = true
            cmdButton?.isEnabled = true
            pendingImportPath?.let {
                pendingImportPath = null
                importFromPath(it)
            }
            pendingCommand?.let {
                pendingCommand = null
                commandInput?.setText(it)
                submitCommand()
            }
            pendingExportPath?.let {
                pendingExportPath = null
                exportToPath(it)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            svc = null
            runButton.isEnabled = false
        }
    }

    private fun pickExport(name: String) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        runCatching { startActivityForResult(intent, REQ_EXPORT) }
            .onFailure { toastMsg("打不开保存对话框：" + (it.message ?: "?")) }
    }

    private fun pickImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        runCatching { startActivityForResult(intent, REQ_IMPORT) }
            .onFailure { toastMsg("打不开文件选择：" + (it.message ?: "?")) }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT -> doExport(uri)
            REQ_IMPORT -> doImport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        corpus = Corpus(applicationContext)
        setContentView(buildUi())
        bindService(Intent(this, EzLangService::class.java), conn, Context.BIND_AUTO_CREATE)

        // 调试期入口：真机验证要能被 adb 驱动，否则每次都得手点界面。
        // 只在 debuggable 构建里生效，正式版不会留这个后门。
        val path = intent?.getStringExtra(EXTRA_IMPORT_PATH)
        if (!path.isNullOrBlank() && debugEntry()) {
            pendingImportPath = path
        }
        val cmd = intent?.getStringExtra(EXTRA_RUN_COMMAND)
        if (!cmd.isNullOrBlank() && debugEntry()) {
            pendingCommand = cmd
        }
        val exportTo = intent?.getStringExtra(EXTRA_EXPORT_PATH)
        if (!exportTo.isNullOrBlank() && debugEntry()) {
            pendingExportPath = exportTo
        }
        val pick = intent?.getStringExtra(EXTRA_GAME)
        if (!pick.isNullOrBlank() && debugEntry()) {
            pendingGameKey = pick
        }
        reloadGames()
    }

    /**
     * 真机改完的规则/定稿要能回灌 PC 源表，否则端上就成了只进不出的黑洞。
     * 走 Binder 拿服务写好的 fd，再落到应用自己的外部目录，adb 直接 pull。
     */
    private fun exportToPath(path: String) {
        val s = svc ?: return toast(R.string.toast_no_service)
        val g = currentGame() ?: return toast(R.string.no_game)
        thread(name = "ltu-export") {
            val outcome = runCatching {
                s.exportBundle(g.platform, g.gameId, null).use { pfd ->
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        File(path).apply { parentFile?.mkdirs() }.outputStream().use { input.copyTo(it) }
                    }
                }
                File(path).length()
            }
            runOnUiThread {
                val n = outcome.getOrNull()
                if (n == null) toastMsg(getString(R.string.toast_export_failed, outcome.exceptionOrNull()?.message ?: "?"))
                else toastMsg("已导出 $path（$n 字节）")
            }
        }
    }

    private fun debugEntry(): Boolean =
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * Activity 被复用时 onCreate 不会再走，adb 发来的新指令会静静躺在 intent 里。
     * 之前连着发四条、只落地最后一条，就是这个原因。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!debugEntry()) return
        intent.getStringExtra(EXTRA_IMPORT_PATH)?.takeIf { it.isNotBlank() }?.let { path ->
            if (svc != null) importFromPath(path) else pendingImportPath = path
        }
        intent.getStringExtra(EXTRA_RUN_COMMAND)?.takeIf { it.isNotBlank() }?.let { cmd ->
            commandInput?.setText(cmd)
            if (svc != null) submitCommand() else pendingCommand = cmd
        }
        intent.getStringExtra(EXTRA_GAME)?.takeIf { it.isNotBlank() }?.let { key ->
            pendingGameKey = key
            selectGame(key)
        }
        intent.getStringExtra(EXTRA_EXPORT_PATH)?.takeIf { it.isNotBlank() }?.let { p ->
            if (svc != null) exportToPath(p) else pendingExportPath = p
        }
    }

    override fun onDestroy() {
        runCatching { unbindService(conn) }
        runCatching { corpus.close() }
        super.onDestroy()
    }

    // ---------- 界面 ----------

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

        gameSpinner = Spinner(this).apply { layoutParams = matchWrap() }
        root.addView(gameSpinner)

        filterGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            layoutParams = matchWrap()
        }
        for ((label, value) in listOf(
            getString(R.string.filter_all) to FILTER_ALL,
            getString(R.string.filter_pending) to FILTER_PENDING,
            getString(R.string.filter_rejected) to FILTER_REJECTED,
            getString(R.string.filter_ready) to FILTER_READY,
            getString(R.string.filter_manual) to FILTER_MANUAL,
        )) {
            filterGroup.addView(RadioButton(this).apply {
                text = label
                id = View.generateViewId()
                tag = value
                textSize = 12f
                isSingleLine = true
            })
        }
        filterGroup.check(filterGroup.getChildAt(0).id)
        filterGroup.setOnCheckedChangeListener { _, id ->
            filter = (filterGroup.findViewById<View>(id)?.tag as? Int) ?: FILTER_ALL
            reloadRows()
        }
        root.addView(filterGroup)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap()
        }
        runButton = Button(this).apply {
            text = getString(R.string.action_run)
            isEnabled = false
            setOnClickListener { runPending() }
        }
        actions.addView(runButton)
        actions.addView(Button(this).apply {
            text = getString(R.string.action_export)
            setOnClickListener {
                val g = currentGame() ?: return@setOnClickListener
                val safe = g.gameId.replace(Regex("[^A-Za-z0-9._-]"), "_")
                pickExport(getString(R.string.export_name, g.platform, safe))
            }
        })
        actions.addView(Button(this).apply {
            text = getString(R.string.action_import)
            setOnClickListener { pickImport() }
        })
        root.addView(actions)

        // 自然语言改翻译：一行输入 + 执行。写成输入框而不是按钮矩阵，是因为真正难表达的是
        // "这句在这里该译成突刺"这种带上下文的说法，控件列表永远枚举不完。
        val cmdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = matchWrap()
        }
        commandInput = EditText(this).apply {
            hint = getString(R.string.cmd_hint)
            textSize = 13f
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, _, _ -> submitCommand(); true }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cmdRow.addView(commandInput)
        cmdRow.addView(Button(this).apply {
            text = getString(R.string.action_cmd)
            isEnabled = false
            cmdButton = this
            setOnClickListener { submitCommand() }
        })
        root.addView(cmdRow)

        emptyView = TextView(this).apply {
            text = getString(R.string.no_game)
            setPadding(dp(8), dp(24), dp(8), dp(24))
            visibility = View.GONE
        }
        root.addView(emptyView)

        // ListView 自己滚动，所以外层不能再套 ScrollView。
        listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            dividerHeight = dp(1)
        }
        root.addView(listView)
        listView.setOnItemClickListener { _, _, position, _ ->
            selectedSource = rows[position].source
            editRow(rows[position])
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            selectedSource = rows[position].source
            toastMsg(getString(R.string.toast_selected, rows[position].source))
            true
        }
        return root
    }

    /**
     * 指令一律走 Binder 交给服务执行：闸门、词表、回刷都在服务里，
     * 界面自己算一份就会和模拟器查到的结果分叉。
     */
    private fun submitCommand() {
        val s = svc ?: return toast(R.string.toast_no_service)
        val input = commandInput?.text?.toString()?.trim().orEmpty()
        if (input.isEmpty()) return toast(R.string.toast_cmd_empty)
        val g = currentGame() ?: return toast(R.string.no_game)
        cmdButton?.isEnabled = false
        thread(name = "ltu-cmd") {
            val outcome = runCatching { s.runCommand(g.platform, g.gameId, input, selectedSource) }
            runOnUiThread {
                cmdButton?.isEnabled = svc != null
                val text = outcome.getOrNull()
                if (text.isNullOrBlank()) {
                    toastMsg(getString(R.string.toast_cmd_failed, outcome.exceptionOrNull()?.message ?: "?"))
                } else {
                    android.app.AlertDialog.Builder(this)
                        .setTitle(R.string.cmd_result)
                        .setMessage(text)
                        .setPositiveButton(android.R.string.ok) { d, _ -> d.dismiss() }
                        .show()
                    reloadGames()
                    reloadRows()
                }
            }
        }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun reloadGames() {
        games = corpus.games()
        gameSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            games.map { "${it.title} · ${it.ready}/${it.total}" },
        )
        pendingGameKey?.let { selectGame(it) }
        emptyView.visibility = if (games.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (games.isEmpty()) View.GONE else View.VISIBLE
        reloadRows()
    }

    /**
     * 按 adb 给的 key 选中游戏。找不到就明确失败，绝不退回到"随便第一个"——
     * 导出/重判/导入都作用于当前选中项，静默选错游戏等于把一个游戏的定稿灌进另一个。
     */
    private fun selectGame(key: String) {
        val k = key.trim()
        val idx = games.indexOfFirst { it.gameId == k || "${it.platform}/${it.gameId}" == k }
        if (idx < 0) {
            toastMsg("EzLang 里没有游戏 $k（现有：" + games.joinToString { it.gameId } + "）")
            return
        }
        if (gameSpinner.selectedItemPosition != idx) {
            gameSpinner.setSelection(idx)
            reloadRows()
        }
        pendingGameKey = null
    }

    private fun currentGame(): Corpus.Game? = games.getOrNull(gameSpinner.selectedItemPosition)

    private fun reloadRows() {
        val g = currentGame()
        if (g == null) {
            rows = emptyList()
            listView.adapter = null
            return
        }
        val all = corpus.review(g.platform, g.gameId, null, MAX_ROWS, 0)
        rows = when (filter) {
            FILTER_PENDING -> all.filter { it.status == TranslationResult.PENDING }
            FILTER_REJECTED -> all.filter { it.status == TranslationResult.REJECTED }
            FILTER_READY -> all.filter { it.injectable }
            FILTER_MANUAL -> all.filter { it.origin == TranslationResult.ORIGIN_MANUAL }
            else -> all
        }
        listView.adapter = object : ArrayAdapter<TranslationResult>(this, 0, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val r = getItem(position) ?: return View(context)
                val box = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(6), dp(9), dp(6), dp(9))
                    addView(TextView(context).apply { id = TAG_SRC; textSize = 12f })
                    addView(TextView(context).apply { id = TAG_DST; textSize = 15f })
                }
                box.findViewById<TextView>(TAG_SRC).text = r.source
                val badge = when {
                    r.origin == TranslationResult.ORIGIN_MANUAL -> getString(R.string.row_origin_manual)
                    r.status == TranslationResult.PENDING -> getString(R.string.row_status_pending)
                    r.status == TranslationResult.REJECTED -> getString(R.string.row_status_rejected)
                    r.status == TranslationResult.FOLDED -> getString(R.string.row_status_folded)
                    else -> getString(R.string.row_status_ready)
                }
                val extra = if (r.missing.isNotEmpty()) " ⚠ ${r.missing}" else ""
                box.findViewById<TextView>(TAG_DST).text = "$badge ｜ ${r.text}$extra"
                return box
            }
        }
    }

    // ---------- 交互 ----------

    private fun editRow(r: TranslationResult) {
        val g = currentGame() ?: return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        box.addView(TextView(this).apply { text = getString(R.string.dlg_source); textSize = 12f })
        box.addView(TextView(this).apply { text = r.source; textSize = 16f; setTextIsSelectable(true) })
        if (r.missing.isNotEmpty()) {
            box.addView(TextView(this).apply { text = getString(R.string.dlg_missing, r.missing); textSize = 12f })
        }
        val finalEdit = EditText(this).apply {
            hint = getString(R.string.dlg_final)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(r.text)
            setSelection(r.text.length)
        }
        box.addView(finalEdit)
        val hintEdit = EditText(this).apply {
            hint = getString(R.string.dlg_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        box.addView(hintEdit)

        AlertDialog.Builder(this)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.dlg_save) { _, _ ->
                val v = finalEdit.text.toString().trim()
                if (v.isNotEmpty()) {
                    runCatching { svc?.override(g.platform, g.gameId, r.source, v) }
                    toast(R.string.toast_saved)
                    reloadRows()
                }
            }
            .setNeutralButton(R.string.dlg_retry) { _, _ -> retranslate(g, r, hintEdit.text.toString().trim()) }
            .setNegativeButton(R.string.dlg_undo) { _, _ ->
                runCatching { svc?.override(g.platform, g.gameId, r.source, null) }
                toast(R.string.toast_cleared)
                reloadRows()
            }
            .show()
    }

    private fun retranslate(g: Corpus.Game, r: TranslationResult, hint: String) {
        val s = svc ?: return toast(R.string.toast_no_service)
        val sessionId = runCatching { s.beginSession(nsBundle(g)) }.getOrNull() ?: return toast(R.string.toast_no_service)
        val cb = object : ITranslateCallback.Stub() {
            override fun onStage(id: String?, stage: String?, info: Bundle?) {
                if (stage == EzLangService.STAGE_FAILED) toastMsg(info?.getString("message") ?: "failed")
            }

            override fun onBatch(id: String?, results: MutableList<TranslationResult>?) {
                val first = results?.firstOrNull() ?: return
                runOnUiThread {
                    if (first.injectable) {
                        // 直接落为人工定稿：用户是看着结果决定要不要用的，不再走一遍模型闸门。
                        runCatching { s.override(g.platform, g.gameId, first.source, first.text) }
                    }
                    toastMsg(if (first.injectable) first.text else getString(R.string.dlg_missing, first.missing.ifEmpty { first.status.toString() }))
                    reloadRows()
                }
            }

            override fun onDone(id: String?, stats: Bundle?) {}
            override fun onError(id: String?, code: Int, message: String?) = toastMsg(message ?: "error $code")
        }
        runCatching { s.requestReTranslate(sessionId, r.source, hint.ifEmpty { null }, r.text, cb) }
            .onSuccess { toast(R.string.toast_retranslate) }
            .onFailure { toastMsg(it.message ?: "failed") }
    }

    private fun runPending() {
        val g = currentGame() ?: return
        val s = svc ?: return toast(R.string.toast_no_service)
        val id = runCatching { s.beginSession(nsBundle(g)) }.getOrNull() ?: return
        val cb = object : ITranslateCallback.Stub() {
            override fun onStage(sessionId: String?, stage: String?, info: Bundle?) {
                if (stage == EzLangService.STAGE_DONE) {
                    val pass = info?.getInt("modelPass") ?: 0
                    val folded = info?.getInt("folded") ?: 0
                    val bad = info?.getInt("rejected") ?: 0
                    toastMsg("完成：直出 $pass，折叠 $folded，缺字 $bad")
                    runOnUiThread { reloadGames() }
                }
            }

            override fun onBatch(sessionId: String?, results: MutableList<TranslationResult>?) = runOnUiThread { reloadRows() }
            override fun onDone(sessionId: String?, stats: Bundle?) {}
            override fun onError(sessionId: String?, code: Int, message: String?) = toastMsg(message ?: "error $code")
        }
        runCatching { s.runSession(id, cb) }.onFailure { toastMsg(it.message ?: "failed") }
    }

    private fun nsBundle(g: Corpus.Game) = Bundle().apply {
        putString(EzLangService.KEY_PLATFORM, g.platform)
        putString(EzLangService.KEY_GAME, g.gameId)
        putString(EzLangService.KEY_TITLE, g.title)
    }

    // ---------- 导入导出 ----------

    private fun doExport(uri: Uri) {
        val g = currentGame() ?: return
        val s = svc ?: return toast(R.string.toast_no_service)
        thread(name = "ltu-export") {
            val outcome = runCatching {
                val pfd = s.exportBundle(g.platform, g.gameId, null)
                BufferedInputStream(ParcelFileDescriptor.AutoCloseInputStream(pfd)).use { input ->
                    contentResolver.openOutputStream(uri)?.buffered()?.use { output -> input.copyTo(output) }
                }
            }
            runOnUiThread {
                toastMsg(if (outcome.isSuccess) getString(R.string.toast_exported, g.total) else outcome.exceptionOrNull()?.message ?: "export failed")
            }
        }
    }

    private fun doImport(uri: Uri) {
        importStream { contentResolver.openInputStream(uri) }
    }

    /** adb 侧验证用：直接从应用私有目录读语料包。 */
    private fun importFromPath(path: String) {
        val f = File(path)
        if (!f.isFile) {
            toastMsg("找不到语料包：$path")
            return
        }
        importStream { f.inputStream() }
    }

    /**
     * 导入统一走 Binder：把输入流灌进管道写端，服务从读端取。
     * 不能让界面自己解析文件——那样等于绕过契约，验不出模拟器将来会遇到什么。
     */
    private fun importStream(open: () -> java.io.InputStream?) {
        val s = svc ?: return toast(R.string.toast_no_service)
        thread(name = "ltu-import") {
            val outcome = runCatching {
                val (read, write) = ParcelFileDescriptor.createPipe()
                val pump = thread(name = "ltu-pump") {
                    runCatching {
                        open()?.buffered()?.use { input ->
                            ParcelFileDescriptor.AutoCloseOutputStream(write).use { out -> input.copyTo(out) }
                        }
                    }
                }
                val stats = s.importBundle(read, false)
                pump.join(30_000)
                runCatching { read.close() }
                stats
            }
            runOnUiThread {
                val b = outcome.getOrNull()
                if (b != null) {
                    toastMsg(getString(R.string.toast_imported, b.getInt("imported"), b.getInt("skipped"), b.getInt("conflicts")))
                    reloadGames()
                } else {
                    toastMsg(getString(R.string.toast_import_failed, outcome.exceptionOrNull()?.message ?: "?"))
                }
            }
        }
    }

    private fun toast(res: Int) = toastMsg(getString(res))

    private fun toastMsg(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    companion object {
        private const val MAX_ROWS = 1500
        private const val FILTER_ALL = 0
        private const val FILTER_PENDING = 1
        private const val FILTER_REJECTED = 2
        private const val FILTER_READY = 3
        private const val FILTER_MANUAL = 4

        private const val REQ_EXPORT = 71
        private const val REQ_IMPORT = 72

        /** 仅 debug 构建识别：adb 驱动的语料包导入路径。 */
        const val EXTRA_IMPORT_PATH = "com.ezlang.extra.IMPORT_PATH"

        /** adb 驱动的指令入口，同样只在 debuggable 构建里生效。 */
        const val EXTRA_RUN_COMMAND = "com.ezlang.extra.RUN_COMMAND"

        /** 导出到指定路径（应用可读目录），供 adb 拉回 PC 对账。 */
        const val EXTRA_EXPORT_PATH = "com.ezlang.extra.EXPORT_PATH"

        /** 把指定游戏设为当前项，供 adb 驱动的导出/导入/重判使用。 */
        const val EXTRA_GAME = "com.ezlang.extra.GAME"

        // 列表行内 TextView 的固定 id，避免每次 getView 都新建视图。
        private const val TAG_SRC = 0x4c540001
        private const val TAG_DST = 0x4c540002
    }
}
