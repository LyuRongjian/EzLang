package com.ezlang.service

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.ezlang.api.TranslationResult
import java.security.MessageDigest

/**
 * 语料库。命名空间是 (platform, gameId)，不存在跨游戏的条目——这修掉了旧实现里
 * 策略文件全 app 共享、一个游戏的译名污染其它游戏的问题。
 *
 * 索引键用源文本的 sha1（十六进制文本）而不是全文：游戏文本常有几百字符长句，
 * 直接拿全文建主键会让 DB 体积和写放大都失控。这里刻意存文本而非 BLOB，
 * 因为 SQLite 的 selectionArgs 只能绑 String，存 BLOB 每次查询都得绕过公开 API。
 */
class Corpus(context: Context) : SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
        super.onConfigure(db)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE unit(
              platform TEXT NOT NULL,
              game_id  TEXT NOT NULL,
              src_hash TEXT NOT NULL,
              source   TEXT NOT NULL,
              final    TEXT,
              origin   TEXT NOT NULL DEFAULT '${TranslationResult.ORIGIN_MODEL}',
              status   INTEGER NOT NULL DEFAULT ${TranslationResult.PENDING},
              missing  TEXT NOT NULL DEFAULT '',
              quality  INTEGER NOT NULL DEFAULT 0,
              notes    TEXT NOT NULL DEFAULT '',
              updated  INTEGER NOT NULL,
              PRIMARY KEY(platform, game_id, src_hash)
            )
            """.trimIndent(),
        )
        // 按状态过滤是校对界面的主查询，没索引的话几千条就是全表扫。
        db.execSQL("CREATE INDEX idx_unit_state ON unit(platform, game_id, status)")
        db.execSQL(
            """
            CREATE TABLE constraint_row(
              platform TEXT NOT NULL,
              game_id  TEXT NOT NULL,
              layer    TEXT NOT NULL,
              k        TEXT NOT NULL,
              v        TEXT NOT NULL,
              PRIMARY KEY(platform, game_id, layer, k)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS unit")
        db.execSQL("DROP TABLE IF EXISTS constraint_row")
        onCreate(db)
    }

    // ---------- 查表（热路径） ----------

    /** 单条查表，未定稿返回 null。人工定稿永远优先于模型结果。 */
    fun lookup(platform: String, gameId: String, source: String): String? {
        readableDatabase.rawQuery(
            "SELECT final, status FROM unit WHERE platform=? AND game_id=? AND src_hash=?",
            arrayOf(platform, gameId, digest(source)),
        ).use { c ->
            if (!c.moveToFirst()) return null
            val status = c.getInt(1)
            if (status != TranslationResult.READY && status != TranslationResult.FOLDED) return null
            return c.getString(0)
        }
    }

    /**
     * 批量查表。逐条 binder/SQL 往返在几千条语料上会成为瓶颈，所以一次取回，
     * 返回值顺序与入参严格一致（调用方靠下标对齐偏移）。
     */
    fun lookupBatch(platform: String, gameId: String, texts: List<String>): List<String?> {
        if (texts.isEmpty()) return emptyList()
        val out = arrayOfNulls<String>(texts.size)
        val byHash = HashMap<String, MutableList<Int>>()
        for (i in texts.indices) byHash.getOrPut(digest(texts[i])) { ArrayList() }.add(i)

        // 分块：SQLite 绑定参数上限 999，按 400 一片留余量。
        val hashes = byHash.keys.toList()
        var from = 0
        while (from < hashes.size) {
            val to = minOf(from + 400, hashes.size)
            val slice = hashes.subList(from, to)
            val marks = slice.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT src_hash, final, status FROM unit WHERE platform=? AND game_id=? AND src_hash IN ($marks)",
                arrayOf(platform, gameId) + slice,
            ).use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(2) != TranslationResult.READY && c.getInt(2) != TranslationResult.FOLDED) continue
                    val final = c.getString(1) ?: continue
                    val idx = byHash[c.getString(0)] ?: continue
                    for (i in idx) out[i] = final
                }
            }
            from = to
        }
        return out.toList()
    }

    // ---------- 写入 ----------

    /**
     * 落一条结果。[keepManual] 为真时不覆盖人工定稿——模型重跑不该冲掉人已确认的译名。
     * 返回是否真正写入。
     */
    fun put(platform: String, gameId: String, r: TranslationResult, keepManual: Boolean = true): Boolean {
        val hash = digest(r.source)
        if (keepManual) {
            readableDatabase.rawQuery(
                "SELECT origin FROM unit WHERE platform=? AND game_id=? AND src_hash=?",
                arrayOf(platform, gameId, hash),
            ).use { c ->
                if (c.moveToFirst() && c.getString(0) == TranslationResult.ORIGIN_MANUAL) return false
            }
        }
        writableDatabase.insertWithOnConflict(
            "unit", null,
            ContentValues().apply {
                put("platform", platform)
                put("game_id", gameId)
                put("src_hash", hash)
                put("source", r.source)
                put("final", r.text)
                put("origin", r.origin)
                put("status", r.status)
                put("missing", r.missing)
                put("quality", r.quality)
                put("updated", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        return true
    }

    /**
     * 规则变更后重刷一行：只更新文本与闸门结论，`origin` 保持原样。
     *
     * 不能用 [put]——它对人工定稿一律跳过，而"改一条字形规则要重刷 79 句"动的正是这些行；
     * 也不能走 [setManual]——那会把模型译文伪装成人工定稿，来源信息一旦污染就再也查不回来。
     */
    fun rebrush(platform: String, gameId: String, source: String, r: TranslationResult): Boolean {
        writableDatabase.update(
            "unit",
            ContentValues().apply {
                put("final", r.text)
                put("status", r.status)
                put("missing", r.missing)
                put("quality", r.quality)
                put("updated", System.currentTimeMillis())
            },
            "platform=? AND game_id=? AND src_hash=?",
            arrayOf(platform, gameId, digest(source)),
        )
        return true
    }

    /** 人工定稿；[final] 为 null 表示撤销。 */
    fun setManual(platform: String, gameId: String, source: String, final: String?) {
        val hash = digest(source)
        if (final == null) {
            writableDatabase.delete(
                "unit", "platform=? AND game_id=? AND src_hash=? AND origin=?",
                arrayOf(platform, gameId, hash, TranslationResult.ORIGIN_MANUAL),
            )
            return
        }
        writableDatabase.insertWithOnConflict(
            "unit", null,
            ContentValues().apply {
                put("platform", platform)
                put("game_id", gameId)
                put("src_hash", hash)
                put("source", source)
                put("final", final)
                put("origin", TranslationResult.ORIGIN_MANUAL)
                put("status", TranslationResult.READY)
                put("missing", "")
                put("quality", TranslationResult.QUALITY_LIKELY_OK)
                put("updated", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /** 把一条已有译文退回待翻：清空结果、重置为 model/pending。返回是否命中。 */
    fun requeue(platform: String, gameId: String, source: String): Boolean {
        val n = writableDatabase.update(
            "unit",
            ContentValues().apply {
                putNull("final")
                put("origin", TranslationResult.ORIGIN_MODEL)
                put("status", TranslationResult.PENDING)
                put("missing", "")
                put("quality", TranslationResult.QUALITY_UNKNOWN)
                put("updated", System.currentTimeMillis())
            },
            "platform=? AND game_id=? AND src_hash=?",
            arrayOf(platform, gameId, digest(source)),
        )
        return n > 0
    }

    /** 入队：只保证「见过这条原文」，不覆盖已有结果。返回新增条数。 */
    fun stage(platform: String, gameId: String, sources: List<String>): Int {
        if (sources.isEmpty()) return 0
        val db = writableDatabase
        var added = 0
        db.beginTransaction()
        try {
            for (s in sources) {
                val cv = ContentValues().apply {
                    put("platform", platform)
                    put("game_id", gameId)
                    put("src_hash", digest(s))
                    put("source", s)
                    put("origin", TranslationResult.ORIGIN_MODEL)
                    put("status", TranslationResult.PENDING)
                    put("missing", "")
                    put("quality", TranslationResult.QUALITY_UNKNOWN)
                    put("updated", System.currentTimeMillis())
                }
                // IGNORE 而不是 REPLACE：重复采集不能把已翻好的行重置成待翻。
                if (db.insertWithOnConflict("unit", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    // ---------- 约束层 ----------

    /** layer ∈ { glyphset, fold, glossary, rewrite, title }；glyphset/title 的 k 固定为 ""。 */
    fun constraints(platform: String, gameId: String, layer: String): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>()
        readableDatabase.rawQuery(
            "SELECT k, v FROM constraint_row WHERE platform=? AND game_id=? AND layer=? ORDER BY LENGTH(k) DESC",
            arrayOf(platform, gameId, layer),
        ).use { c -> while (c.moveToNext()) list += c.getString(0) to (c.getString(1) ?: "") }
        return list
    }

    /** 整层替换（先删后插）。逐条 upsert 在几千条词表上会慢一个数量级。 */
    fun setConstraints(platform: String, gameId: String, layer: String, entries: List<Pair<String, String>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("constraint_row", "platform=? AND game_id=? AND layer=?", arrayOf(platform, gameId, layer))
            for ((k, v) in entries) {
                db.insertWithOnConflict(
                    "constraint_row", null,
                    ContentValues().apply {
                        put("platform", platform)
                        put("game_id", gameId)
                        put("layer", layer)
                        put("k", k)
                        put("v", v)
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---------- 读取与概览 ----------

    /** 一个已登记的游戏命名空间。 */
    data class Game(val platform: String, val gameId: String, val title: String, val total: Int, val ready: Int, val pending: Int)

    fun pendingCount(platform: String, gameId: String): Int =
        count("SELECT COUNT(*) FROM unit WHERE platform=? AND game_id=? AND status=?", arrayOf(platform, gameId, TranslationResult.PENDING.toString()))

    fun unitCount(): Int = count("SELECT COUNT(*) FROM unit", null)

    fun pendingTotal(): Int = count("SELECT COUNT(*) FROM unit WHERE status=?", arrayOf(TranslationResult.PENDING.toString()))

    private fun count(sql: String, args: Array<String>?): Int =
        readableDatabase.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** 校对清单：按最近改动排序，状态为 null 表示不过滤。 */
    fun review(platform: String, gameId: String, status: Int?, limit: Int, offset: Int): List<TranslationResult> {
        val where = StringBuilder("platform=? AND game_id=?")
        val args = ArrayList<String>().apply { add(platform); add(gameId) }
        if (status != null) {
            where.append(" AND status=?")
            args.add(status.toString())
        }
        args.add(limit.toString())
        args.add(offset.toString())
        val out = ArrayList<TranslationResult>()
        readableDatabase.rawQuery(
            "SELECT source, final, status, missing, origin, quality FROM unit WHERE $where ORDER BY updated DESC LIMIT ? OFFSET ?",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) out += TranslationResult(
                source = c.getString(0) ?: "",
                text = c.getString(1) ?: "",
                status = c.getInt(2),
                missing = c.getString(3) ?: "",
                origin = c.getString(4) ?: TranslationResult.ORIGIN_MODEL,
                quality = c.getInt(5),
            )
        }
        return out
    }

    fun all(platform: String, gameId: String): List<TranslationResult> = review(platform, gameId, null, Int.MAX_VALUE, 0)

    /** 界面选择用：带标题与计数，按最近改动排序。 */
    fun games(): List<Game> {
        val out = ArrayList<Game>()
        readableDatabase.rawQuery(
            """
            SELECT platform, game_id, COUNT(*) AS total,
                   SUM(CASE WHEN status IN (${TranslationResult.READY},${TranslationResult.FOLDED}) THEN 1 ELSE 0 END) AS ready,
                   SUM(CASE WHEN status=${TranslationResult.PENDING} THEN 1 ELSE 0 END) AS pending
            FROM unit GROUP BY platform, game_id ORDER BY MAX(updated) DESC
            """.trimIndent(), null,
        ).use { c ->
            while (c.moveToNext()) {
                val platform = c.getString(0) ?: continue
                val gameId = c.getString(1) ?: continue
                out += Game(
                    platform = platform,
                    gameId = gameId,
                    title = constraints(platform, gameId, "title").firstOrNull()?.second ?: gameId,
                    total = c.getInt(2),
                    ready = c.getInt(3),
                    pending = c.getInt(4),
                )
            }
        }
        return out
    }

    companion object {
        private const val DATABASE_NAME = "ezlang.db"
        private const val DATABASE_VERSION = 1

        private val HEX = "0123456789abcdef".toCharArray()

        /** sha1 的十六进制表示，作为查表主键。 */
        fun digest(source: String): String {
            val md = MessageDigest.getInstance("SHA-1").digest(source.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(md.size * 2)
            for (b in md) {
                val v = b.toInt() and 0xFF
                sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
            return sb.toString()
        }
    }
}
