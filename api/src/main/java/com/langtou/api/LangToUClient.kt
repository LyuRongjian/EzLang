package com.langtou.api

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 模拟器侧的调用门面。所有模拟器项目只需要依赖这个类，不直接接触 AIDL。
 *
 * 设计取向：绑定失败绝不抛异常，一律返回 null / 空结果，让调用方自然退回
 * 「应用内自带翻译」。这样 LangToU 没装、被卸载、版本不匹配都不会让模拟器起不来。
 */
class LangToUClient(private val context: Context) {

    @Volatile
    private var service: ILangToU? = null

    @Volatile
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val api = ILangToU.Stub.asInterface(binder)
            service = api
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }

        override fun onBindingDied(name: ComponentName) {
            service = null
            connected.countDown()
        }
    }

    private val connected = CountDownLatch(1)

    /** 非阻塞发起绑定；已连接则直接返回。 */
    fun connect(): Boolean {
        if (bound) return service != null
        val intent = Intent(ACTION).setPackage(SERVICE_PACKAGE)
        bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) return false
        connected.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        return service != null && versionOk()
    }

    fun disconnect() {
        if (bound) runCatching { context.unbindService(connection) }
        bound = false
        service = null
    }

    private fun versionOk(): Boolean = runCatching { (service?.protocolVersion() ?: 0) == PROTOCOL_VERSION }.getOrDefault(false)

    /** 服务在、且协议匹配、且后端模型可用。 */
    fun isUsable(): Boolean {
        val api = service ?: return false
        return runCatching {
            api.protocolVersion() == PROTOCOL_VERSION &&
                api.capabilities().getBoolean("modelReady", false)
        }.getOrDefault(false)
    }

    fun capabilities(): Bundle? = runCatching { service?.capabilities() }.getOrNull()

    /**
     * 热路径查表。刻意提供同步版本：内部只是一次哈希查找， binder 往返在微秒级，
     * 比异步化更简单，也不会因为协程调度给游戏帧循环引入抖动。
     */
    fun lookup(platform: String, gameId: String, text: String): String? =
        runCatching { service?.lookup(platform, gameId, text) }.getOrNull()

    fun lookupBatch(platform: String, gameId: String, texts: List<String>): List<String?> =
        runCatching { service?.lookupBatch(platform, gameId, texts) ?: emptyList() }.getOrDefault(emptyList())

    /** 上报这个游戏字图集能画哪些字——服务的闸门据此收敛，取代 Shift_JIS 代理判据。 */
    fun setGlyphSet(platform: String, gameId: String, glyphs: String): Boolean =
        runCatching { service?.setGlyphSet(platform, gameId, glyphs); true }.getOrDefault(false)

    fun beginSession(config: Bundle): String? = runCatching { service?.beginSession(config) }.getOrNull()

    fun submit(sessionId: String, texts: List<String>): Int =
        runCatching { service?.submitTexts(sessionId, texts) ?: 0 }.getOrDefault(0)

    fun run(sessionId: String, cb: ITranslateCallback): Boolean =
        runCatching { service?.runSession(sessionId, cb); true }.getOrDefault(false)

    fun reTranslate(sessionId: String, text: String, hint: String, previous: String?, cb: ITranslateCallback): Boolean =
        runCatching { service?.requestReTranslate(sessionId, text, hint, previous, cb); true }.getOrDefault(false)

    fun override(platform: String, gameId: String, text: String, final: String?): Boolean =
        runCatching { service?.override(platform, gameId, text, final); true }.getOrDefault(false)

    /** 自然语言改翻译。同步返回给人看的说明；服务没连上返回 null。 */
    fun runCommand(platform: String, gameId: String, input: String, selected: String? = null): String? =
        runCatching { service?.runCommand(platform, gameId, input, selected) }.getOrNull()

    fun stats(): Bundle? = runCatching { service?.stats() }.getOrNull()

    companion object {
        const val ACTION = "com.langtou.api.ILangToU"
        const val SERVICE_PACKAGE = "com.langtou"

        /** 改接口语义时必须 +1，客户端据此拒绝旧服务。 */
        const val PROTOCOL_VERSION = 2  // v2: 新增 runCommand

        private const val BIND_TIMEOUT_MS = 2000L
    }
}
