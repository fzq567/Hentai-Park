package com.hentaipark.hentai_park

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 运行日志：只接受固定事件和固定白名单字段，不接收异常正文、账号、凭据、作品信息、本机路径或签名地址。
 * 写入和读回共用同一份白名单校验；普通模式每次启动覆盖、长效模式跨启动追加。
 */
internal object RuntimeJournal {
    private const val NORMAL_FILE_COUNT = 2
    private const val PERSISTENT_FILE_COUNT = 20
    private const val NORMAL_FILE_LIMIT = 1L * 1024 * 1024
    private const val PERSISTENT_FILE_LIMIT = 5L * 1024 * 1024
    private const val MAX_RECENT = 2000
    private const val BATCH_DELAY_MS = 250L
    private const val BATCH_MAX_ENTRIES = 512
    private const val MERGE_WINDOW_MS = 60_000L
    private const val MAX_ELAPSED_MS = 600_000L
    private const val MAX_BYTES = 4_294_967_295L
    private const val SOURCE_FAILURE_MATCH_MS = 10_000L
    private const val MAX_REPORT_PLUGINS = 12

    private data class SourceFailureNotice(val action: String, val code: Code?, val time: Long)

    internal enum class Level { NORMAL, DEBUG }

    internal enum class Event(val key: String, val outcome: String, val level: Level = Level.NORMAL) {
        Started("session", "started"),
        DebugOn("debug_mode", "started"),
        DebugOff("debug_mode", "complete"),
        Retain("log_retention", "started"),
        Discard("log_retention", "complete"),
        LogRecovered("log_recovery", "complete"),
        AppForeground("app", "foreground"),
        AppBackground("app", "background"),
        StartupStep("startup", "step", Level.DEBUG),
        StartupComplete("startup", "complete", Level.DEBUG),
        StartupFailed("startup", "failed"),
        PlayerStart("player", "started", Level.DEBUG),
        PlayerStop("player", "complete", Level.DEBUG),
        PlayerState("player", "state", Level.DEBUG),
        MediaWarning("media_warning", "failed"),
        MediaError("media_error", "failed"),
        MediaDocumentReady("media_document", "complete", Level.DEBUG),
        MediaDocumentFailure("media_document", "failed", Level.DEBUG),
        SourceHost("source_host", "failure"),
        SourceManifest("source_manifest", "failure"),
        SourceImages("source_images", "failure"),
        SourceFeed("source_feed", "failure"),
        SourceSearch("source_search", "failure"),
        SourceDetail("source_detail", "failure"),
        SourceProbe("source_probe", "failure"),
        Translation("translation", "failure"),
        SourceCallSuccess("source_call", "success"),
        SourceCallEmpty("source_call", "empty"),
        SourceCallFailure("source_call", "failure"),
        SourceCallOk("source_call", "ok", Level.DEBUG),
        SourceRetry("source_retry", "retry"),
        PluginInfo("plugin", "info"),
        PluginWarning("plugin", "warning"),
        PluginFailure("plugin", "failure"),
        DownloadFailure("download", "failure"),
        BackupFailure("backup", "failure"),
        ExportFailure("export", "failure"),
        SettingsFailure("settings", "failure"),
        PluginInstallFailure("plugin_install", "failure"),
        UpdateFailure("update", "failure"),
        ImageFailure("image", "failure")
    }

    /** 只允许既有和新增的固定错误代码，不接收自由文本。 */
    internal enum class Code {
        NETWORK, TIMEOUT, BLOCKED, PARSE, CONFIG, AUTH, UNSUPPORTED, CONFIRM_REQUIRED, UNKNOWN, LIMIT,
        STORAGE, UNAVAILABLE, CANCELLED, HTTP, NOT_FOUND, CLOUDFLARE, RECOVERY, SCHEMA, CORRUPT, MISSING
    }

    internal enum class Reason {
        CONNECTION, RECEIVE_TIMEOUT, FIREWALL_BLOCKED, DNS,
        TLS_CERTIFICATE, TLS_HANDSHAKE, TLS_HANDSHAKE_TERMINATED, CONNECT_TIMEOUT, SEND_TIMEOUT,
        RESPONSE_STREAM, NETWORK, UPSTREAM_EMPTY, NO_VIDEO, EMPTY_RESULT, CONTENT_FILTERED, SEARCH_ONLY
    }

    internal enum class ErrorType {
        NETWORK, TIMEOUT, POLICY, PARSE, CONFIG, AUTH, UNSUPPORTED, STORAGE, UNAVAILABLE, CANCELLED, PLATFORM, UNKNOWN
    }

    internal enum class Transport(val value: String) { NATIVE("native"), BROWSER("browser") }
    internal enum class CacheHit(val value: String) { HIT("hit"), MISS("miss") }
    internal enum class PlaybackState(val value: String) {
        IDLE("idle"), BUFFERING("buffering"), READY("ready"), ENDED("ended"), FAILED("failed")
    }
    internal enum class Stage(val value: String) { STORAGE("storage"), PREFERENCES("preferences"), LIBRARY("library"), PLUGINS("plugins") }

    data class Options(val persistent: Boolean, val scheduled: Boolean, val active: Boolean)

    private val eventPairs: Set<Pair<String, String>> = Event.entries.map { it.key to it.outcome }.toSet()
    private val codeNames = Code.entries.map { it.name }.toSet()
    private val reasonNames = Reason.entries.map { it.name }.toSet()
    private val typeNames = ErrorType.entries.map { it.name }.toSet()
    private val messageKeys = setOf(
        "source_failed", "network_failed", "webview_unsupported", "download_failed", "backup_failed",
        "export_failed", "settings_failed", "plugin_failed", "plugin_install_failed", "storage_failed",
        "update_failed", "image_failed", "log_recovery", "translation_failed"
    )
    private val siteRegex = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")
    private val actionRegex = Regex("[A-Za-z][A-Za-z0-9_.-]{0,31}")
    private val hostRegex = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*")
    private val requestIdRegex = Regex("[0-9]{1,12}")
    private val isoTime = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?Z")
    private val httpMethods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")

    private data class Entry(
        var time: Long,
        val event: Event,
        val debugFlag: Boolean = event.level == Level.DEBUG,
        val code: Code? = null,
        val reason: Reason? = null,
        var status: Int? = null,
        var elapsedMs: Long? = null,
        val host: String? = null,
        val transport: Transport? = null,
        val type: ErrorType? = null,
        val site: String? = null,
        val action: String? = null,
        val messageKey: String? = null,
        val requestId: String? = null,
        val method: String? = null,
        val bytes: Long? = null,
        val cacheHit: CacheHit? = null,
        val playbackState: PlaybackState? = null,
        val attempt: Int? = null,
        val stage: Stage? = null,
        var count: Int = 1,
        var firstTime: Long = time
    ) {
        fun mergeKey(): String = listOf(
            event.key, event.outcome, code?.name, reason?.name, status?.toString(), site, action,
            host, transport?.value, type?.name, stage?.value, method, messageKey
        ).joinToString("|")

        fun canMerge(other: Entry): Boolean = event.level == Level.NORMAL &&
            event == other.event && mergeKey() == other.mergeKey() &&
            other.time >= firstTime && other.time - firstTime <= MERGE_WINDOW_MS
    }

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "runtime-journal").apply { isDaemon = true }
    }
    private val dispatcher = worker.asCoroutineDispatcher()
    private lateinit var root: File
    private val timeLock = Any()
    private val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    @Volatile private var initialized = false
    @Volatile private var startupNotice = false
    private var current = Options(false, false, false)
    private val pending = ArrayList<Entry>()
    private var pendingBytes = 0
    private var flushScheduled = false
    private val sourceStates = HashMap<String, String>()
    private val sourceFailureNotices = ArrayDeque<SourceFailureNotice>()

    private val preferences get() = AtomicFile(File(root, "log_preferences.json"))
    private fun log(index: Int) = File(root, if (index == 0) "logs/runtime.log" else "logs/runtime.log.$index")
    private fun now() = System.currentTimeMillis()
    private fun formatTime(ms: Long): String = synchronized(timeLock) { timestamp.format(Date(ms)) }

    /** 在 Application 启动、书库和插件初始化之前调用；任何日志故障都不能阻断启动。 */
    fun start(context: Context) {
        if (initialized) return
        try {
            root = File(context.filesDir, "park")
            val startedAt = now()
            val (stored, recovered) = readPreferences()
            val persistent = stored.optBoolean("persistent")
            val next = stored.optBoolean("debugNextLaunch")
            val options = Options(persistent, false, next)
            current = options
            startupNotice = next
            if (next) runCatching { persist(options) }
            if (!persistent) clearHistory()
            initialized = true
            val persistentAtStart = persistent
            worker.execute {
                runCatching {
                    if (recovered) enqueueLocked(Entry(startedAt, Event.LogRecovered, messageKey = "log_recovery"))
                    enqueueLocked(Entry(startedAt, Event.Started))
                    // 启动事件先落盘，再重写存量日志，避免大历史清理阻塞启动日志并造成时间顺序倒挂。
                    flushLocked()
                    if (persistentAtStart) sanitizeExistingLocked()
                }
            }
        } catch (_: Throwable) {
            initialized = true
        }
    }

    private fun readPreferences(): Pair<JSONObject, Boolean> {
        return try {
            try {
                val stored = preferences.openRead().bufferedReader().use { JSONObject(it.readText()) }
                stored to false
            } catch (_: java.io.FileNotFoundException) {
                JSONObject() to false
            }
        } catch (_: Throwable) {
            runCatching {
                preferences.delete()
                val base = preferences.baseFile
                if (base != null && base.exists()) base.delete()
            }
            JSONObject() to true
        }
    }

    private fun persist(options: Options) {
        if (!root.isDirectory) root.mkdirs()
        val file = preferences
        val stream = file.startWrite()
        try {
            stream.write(
                JSONObject().put("persistent", options.persistent)
                    .put("debugNextLaunch", options.scheduled).toString().toByteArray()
            )
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun clearHistory() {
        for (i in 0 until PERSISTENT_FILE_COUNT) runCatching { log(i).delete() }
    }

    /** 启动时按白名单重写已有日志与轮转文件（DEVELOPMENT.md:135）。 */
    private fun sanitizeExistingLocked() {
        for (i in 0 until PERSISTENT_FILE_COUNT) {
            val file = log(i)
            if (!file.isFile) continue
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            var changed = false
            val kept = ArrayList<String>(lines.size)
            for (line in lines) {
                val entry = parseLine(line)
                if (entry == null) {
                    changed = true
                    continue
                }
                val clean = serialize(entry)
                if (clean != line) changed = true
                kept.add(clean)
            }
            if (!changed) continue
            runCatching {
                val parent = file.parentFile
                if (parent != null && !parent.isDirectory) parent.mkdirs()
                val temp = File(parent, file.name + ".rewrite")
                temp.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n")
                if (!temp.renameTo(file)) {
                    file.writeText(temp.readText())
                    temp.delete()
                }
            }
        }
    }

    suspend fun takeStartupNotice(): Boolean = withContext(dispatcher) {
        val notice = startupNotice
        startupNotice = false
        notice
    }

    suspend fun options(): Options = withContext(dispatcher) { current }

    suspend fun setDebug(active: Boolean, next: Boolean): Options = withContext(dispatcher) {
        val updated = current.copy(active = active, scheduled = next)
        runCatching { persist(updated) }
        current = updated
        if (!next) enqueueLocked(Entry(now(), if (active) Event.DebugOn else Event.DebugOff))
        updated
    }

    suspend fun retain(enabled: Boolean): Options = withContext(dispatcher) {
        val updated = current.copy(persistent = enabled)
        runCatching { persist(updated) }
        if (!enabled) {
            pending.clear()
            pendingBytes = 0
            clearHistory()
        }
        current = updated
        enqueueLocked(Entry(now(), if (enabled) Event.Retain else Event.Discard))
        updated
    }

    private fun enqueue(entry: Entry) {
        if (!initialized) return
        try {
            worker.execute { runCatching { enqueueLocked(entry) } }
        } catch (_: Throwable) {
        }
    }

    private fun enqueueLocked(entry: Entry) {
        if (entry.event.level == Level.DEBUG && !current.active) return
        if (entry.event.level == Level.NORMAL && pending.isNotEmpty()) {
            val last = pending.lastOrNull()
            if (last != null && last.canMerge(entry)) {
                last.count += 1
                last.time = entry.time
                if (entry.elapsedMs != null) last.elapsedMs = entry.elapsedMs
                if (entry.status != null) last.status = entry.status
                scheduleFlushLocked()
                return
            }
        }
        pending.add(entry)
        pendingBytes += 200
        if (pending.size >= BATCH_MAX_ENTRIES || pendingBytes >= 512 * 1024) {
            flushLocked()
        } else {
            scheduleFlushLocked()
        }
    }

    private fun scheduleFlushLocked() {
        if (flushScheduled) return
        flushScheduled = true
        worker.schedule({ runCatching { flushLocked() } }, BATCH_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun flushLocked() {
        flushScheduled = false
        if (pending.isEmpty()) return
        val entries = pending.toList()
        pending.clear()
        pendingBytes = 0
        val builder = StringBuilder()
        for (entry in entries) builder.append(serialize(entry)).append('\n')
        runCatching { appendBatchLocked(builder.toString().toByteArray(Charsets.UTF_8)) }
    }

    private fun appendBatchLocked(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (!root.isDirectory) root.mkdirs()
        val file = log(0)
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val count = if (current.persistent) PERSISTENT_FILE_COUNT else NORMAL_FILE_COUNT
        val limit = if (current.persistent) PERSISTENT_FILE_LIMIT else NORMAL_FILE_LIMIT
        if (file.length() + bytes.size > limit) {
            val last = log(count - 1)
            runCatching { if (last.exists()) last.delete() }
            for (i in count - 2 downTo 0) {
                val prior = log(i)
                runCatching { if (prior.exists()) prior.renameTo(log(i + 1)) }
            }
        }
        file.appendBytes(bytes)
    }

    fun record(event: Event, code: Code? = null, reason: Reason? = null) {
        enqueue(Entry(now(), event, code = code, reason = reason))
    }

    fun mediaDocument(success: Boolean, elapsedMs: Long, status: Int) {
        enqueue(
            Entry(
                now(), if (success) Event.MediaDocumentReady else Event.MediaDocumentFailure,
                code = if (success) null else Code.TIMEOUT,
                elapsedMs = elapsedMs.coerceIn(0, MAX_ELAPSED_MS),
                status = status.takeIf { it in 100..599 }
            )
        )
    }

    /** 站点失败入口：只按异常类型映射固定代码，绝不读取异常 message。 */
    fun sourceFailure(event: Event, error: Exception) {
        if (error is kotlinx.coroutines.CancellationException || error is ManualReadDismissed) return
        if (error is uniffi.park_ffi.SourceFailure.Cancelled) return
        val code = errorCode(error)
        val reason = when (error) {
            is uniffi.park_ffi.SourceFailure.FirewallBlocked -> Reason.FIREWALL_BLOCKED
            is uniffi.park_ffi.SourceFailure.Connection -> Reason.CONNECTION
            is uniffi.park_ffi.SourceFailure.Dns -> Reason.DNS
            is uniffi.park_ffi.SourceFailure.ReceiveTimeout -> Reason.RECEIVE_TIMEOUT
            else -> null
        }
        val messageKey = when (event) {
            Event.Translation -> "translation_failed"
            Event.SourceHost -> "source_failed"
            else -> if (code == Code.NETWORK || code == Code.TIMEOUT) "network_failed" else "source_failed"
        }
        val entry = Entry(now(), event, code = code, reason = reason, type = errorType(error), messageKey = messageKey)
        if (!initialized) return
        val action = when (event) {
            Event.SourceFeed, Event.SourceProbe -> "feed"
            Event.SourceSearch -> "search"
            Event.SourceDetail -> "detail"
            else -> null
        }
        try {
            worker.execute {
                runCatching {
                    // 同一次站点调用失败已由 Rust 的 source_call failure 记录（含 site/action/host/transport/requestId），
                    // 旧 UI 兜底事件不再重复写入；仅对没有对应 source_call 的失败补记旧事件。
                    if (action != null && consumeSourceFailureNotice(action, code, entry.time)) return@runCatching
                    enqueueLocked(entry)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun consumeSourceFailureNotice(action: String, code: Code?, time: Long): Boolean {
        while (sourceFailureNotices.isNotEmpty() &&
            kotlin.math.abs(sourceFailureNotices.first().time - time) > SOURCE_FAILURE_MATCH_MS) {
            sourceFailureNotices.removeFirst()
        }
        val index = sourceFailureNotices.indexOfFirst { notice ->
            notice.action == action && notice.code == code &&
                kotlin.math.abs(notice.time - time) <= SOURCE_FAILURE_MATCH_MS
        }
        if (index < 0) return false
        sourceFailureNotices.removeAt(index)
        return true
    }

    private fun errorTypeForCode(code: Code): ErrorType = when (code) {
        Code.NETWORK -> ErrorType.NETWORK
        Code.TIMEOUT -> ErrorType.TIMEOUT
        Code.BLOCKED, Code.CONFIRM_REQUIRED, Code.LIMIT -> ErrorType.POLICY
        Code.CONFIG -> ErrorType.CONFIG
        Code.AUTH -> ErrorType.AUTH
        Code.PARSE -> ErrorType.PARSE
        Code.UNSUPPORTED -> ErrorType.UNSUPPORTED
        Code.STORAGE -> ErrorType.STORAGE
        Code.UNAVAILABLE -> ErrorType.UNAVAILABLE
        Code.CANCELLED -> ErrorType.CANCELLED
        else -> ErrorType.UNKNOWN
    }

    private fun errorCode(error: Throwable): Code = when (error) {
        is uniffi.park_ffi.SourceFailure.FirewallBlocked, is uniffi.park_ffi.SourceFailure.AccessDenied -> Code.BLOCKED
        is uniffi.park_ffi.SourceFailure.Timeout, is uniffi.park_ffi.SourceFailure.ReceiveTimeout -> Code.TIMEOUT
        is uniffi.park_ffi.SourceFailure.Network, is uniffi.park_ffi.SourceFailure.Connection -> Code.NETWORK
        is uniffi.park_ffi.SourceFailure.Dns -> Code.NETWORK
        is uniffi.park_ffi.SourceFailure.Limit -> Code.LIMIT
        is uniffi.park_ffi.SourceFailure.Parse, is org.json.JSONException -> Code.PARSE
        is uniffi.park_ffi.SourceFailure.Configuration -> Code.CONFIG
        is uniffi.park_ffi.SourceFailure.LoginRequired -> Code.AUTH
        is uniffi.park_ffi.SourceFailure.ConfirmationRequired -> Code.CONFIRM_REQUIRED
        is uniffi.park_ffi.SourceFailure.Unsupported -> Code.UNSUPPORTED
        is uniffi.park_ffi.SourceFailure.Storage -> Code.STORAGE
        is uniffi.park_ffi.SourceFailure.Unavailable -> Code.UNAVAILABLE
        is java.io.IOException -> Code.STORAGE
        is SecurityException -> Code.BLOCKED
        else -> Code.UNKNOWN
    }

    private fun errorType(error: Throwable?): ErrorType = when (error) {
        null -> ErrorType.UNKNOWN
        is uniffi.park_ffi.SourceFailure.FirewallBlocked, is uniffi.park_ffi.SourceFailure.AccessDenied -> ErrorType.POLICY
        is uniffi.park_ffi.SourceFailure.Timeout, is uniffi.park_ffi.SourceFailure.ReceiveTimeout -> ErrorType.TIMEOUT
        is uniffi.park_ffi.SourceFailure.Network, is uniffi.park_ffi.SourceFailure.Connection,
        is uniffi.park_ffi.SourceFailure.Dns -> ErrorType.NETWORK
        is uniffi.park_ffi.SourceFailure.Limit -> ErrorType.POLICY
        is uniffi.park_ffi.SourceFailure.Parse, is org.json.JSONException -> ErrorType.PARSE
        is uniffi.park_ffi.SourceFailure.Configuration -> ErrorType.CONFIG
        is uniffi.park_ffi.SourceFailure.LoginRequired -> ErrorType.AUTH
        is uniffi.park_ffi.SourceFailure.ConfirmationRequired -> ErrorType.POLICY
        is uniffi.park_ffi.SourceFailure.Unsupported -> ErrorType.UNSUPPORTED
        is uniffi.park_ffi.SourceFailure.Storage, is java.io.IOException -> ErrorType.STORAGE
        is uniffi.park_ffi.SourceFailure.Unavailable -> ErrorType.UNAVAILABLE
        is uniffi.park_ffi.SourceFailure.Cancelled, is kotlinx.coroutines.CancellationException -> ErrorType.CANCELLED
        is SecurityException -> ErrorType.POLICY
        else -> ErrorType.UNKNOWN
    }

    /** 下载、备份、设置、插件等可恢复失败的统一入口。 */
    fun failure(event: Event, error: Throwable? = null, messageKey: String? = null) {
        if (error is kotlinx.coroutines.CancellationException) return
        val code = if (error == null) Code.UNKNOWN else errorCode(error)
        val key = (messageKey ?: when (event) {
            Event.DownloadFailure -> "download_failed"
            Event.BackupFailure -> "backup_failed"
            Event.ExportFailure -> "export_failed"
            Event.SettingsFailure -> "settings_failed"
            Event.PluginInstallFailure, Event.PluginFailure -> "plugin_install_failed"
            Event.UpdateFailure -> "update_failed"
            Event.ImageFailure -> "image_failed"
            else -> "source_failed"
        }).takeIf { it in messageKeys }
        enqueue(Entry(now(), event, code = code, type = errorType(error), messageKey = key))
    }

    fun startupStep(stage: Stage, attempt: Int = 1) {
        enqueue(Entry(now(), Event.StartupStep, stage = stage, attempt = attempt.coerceIn(0, 9), type = ErrorType.PLATFORM))
    }

    fun startupFailed(stage: Stage, code: Code, attempt: Int = 1) {
        enqueue(Entry(now(), Event.StartupFailed, stage = stage, code = code, type = ErrorType.STORAGE, attempt = attempt.coerceIn(0, 9), messageKey = if (code == Code.SCHEMA || code == Code.CORRUPT || code == Code.MISSING || code == Code.STORAGE) "storage_failed" else "source_failed"))
    }

    fun startupComplete() {
        enqueue(Entry(now(), Event.StartupComplete, type = ErrorType.PLATFORM))
    }

    fun appForeground() {
        enqueue(Entry(now(), Event.AppForeground))
    }

    fun appBackground() {
        enqueue(Entry(now(), Event.AppBackground))
    }

    fun playerState(state: PlaybackState) {
        enqueue(Entry(now(), Event.PlayerState, playbackState = state))
    }

    /** 接收 Rust/JS 宿主回传的已净化事件；在此再按同一白名单校验一次。 */
    fun onRuntimeEvent(payload: String) {
        if (!initialized) return
        val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val kind = obj.optString("kind")
        try {
            worker.execute { runCatching { handleRuntimeEventLocked(kind, obj) } }
        } catch (_: Throwable) {
        }
    }

    private fun handleRuntimeEventLocked(kind: String, obj: JSONObject) {
        when (kind) {
            "source_call" -> {
                val site = optMatch(obj, "site", siteRegex) ?: return
                val action = optMatch(obj, "action", actionRegex) ?: return
                val outcome = obj.optString("outcome")
                val code = parseCode(obj.optString("code"))
                val reason = parseReason(obj.optString("reason"))
                val status = optInt(obj, "status", 100, 599)
                val elapsed = optLong(obj, "elapsedMs", 0, MAX_ELAPSED_MS)
                val host = parseHost(obj.optString("host"))
                val transport = parseTransport(obj.optString("transport"))
                val requestId = obj.optString("requestId").takeIf { requestIdRegex.matches(it) }
                val method = obj.optString("method").uppercase(Locale.ROOT).takeIf { it in httpMethods }
                val bytes = optLong(obj, "bytes", 0, MAX_BYTES)
                val cacheHit = parseCacheHit(obj.optString("cacheHit"))
                val attempt = optInt(obj, "attempt", 0, 9)
                val retry = obj.optBoolean("retry", false) || (attempt != null && attempt > 0)
                val parsedType = parseType(obj.optString("type"))
                val parsedMessageKey = obj.optString("messageKey").takeIf { it in messageKeys }
                val type = parsedType ?: if (outcome == "failure") code?.let(::errorTypeForCode) else null
                val messageKey = parsedMessageKey ?: if (outcome == "failure") {
                    if (code == Code.NETWORK || code == Code.TIMEOUT) "network_failed" else "source_failed"
                } else null
                if (retry) {
                    enqueueLocked(
                        Entry(
                            now(), Event.SourceRetry, code = code, reason = reason, host = host, transport = transport,
                            type = type, site = site, action = action, messageKey = messageKey,
                            requestId = requestId, method = method, attempt = attempt
                        )
                    )
                }
                val key = "$site|$action"
                val previous = sourceStates[key]
                fun entry(event: Event) = Entry(
                    now(), event, code = code, reason = reason, status = status, elapsedMs = elapsed,
                    host = host, transport = transport, type = type, site = site, action = action,
                    messageKey = messageKey, requestId = requestId, method = method, bytes = bytes,
                    cacheHit = cacheHit, attempt = attempt
                )
                when (outcome) {
                    "failure" -> {
                        enqueueLocked(entry(Event.SourceCallFailure))
                        sourceStates[key] = "failure"
                        val observedAt = now()
                        sourceFailureNotices.addLast(SourceFailureNotice(action, code, observedAt))
                        while (sourceFailureNotices.isNotEmpty() &&
                            observedAt - sourceFailureNotices.first().time > SOURCE_FAILURE_MATCH_MS) {
                            sourceFailureNotices.removeFirst()
                        }
                    }
                    "empty" -> {
                        if (previous != "empty") enqueueLocked(entry(Event.SourceCallEmpty))
                        else if (current.active) enqueueLocked(entry(Event.SourceCallOk))
                        sourceStates[key] = "empty"
                    }
                    "success" -> {
                        if (previous == "failure" || previous == "empty") enqueueLocked(entry(Event.SourceCallSuccess))
                        else if (current.active) enqueueLocked(entry(Event.SourceCallOk))
                        sourceStates[key] = "success"
                    }
                }
            }
            "plugin_log" -> {
                val site = optMatch(obj, "source", siteRegex) ?: return
                val level = obj.optString("level")
                val event = when (level) {
                    "warning" -> Event.PluginWarning
                    "error", "failure" -> Event.PluginFailure
                    else -> Event.PluginInfo
                }
                val fields = obj.optJSONObject("fields") ?: JSONObject()
                val code = parseCode(fields.optString("code"))
                val reason = parseReason(fields.optString("reason"))
                val status = optInt(fields, "status", 100, 599)
                val host = parseHost(fields.optString("host"))
                val transport = parseTransport(fields.optString("transport"))
                val action = optMatch(fields, "action", actionRegex)
                enqueueLocked(
                    Entry(
                        now(), event, code = code, reason = reason, status = status, host = host,
                        transport = transport, site = site, action = action
                    )
                )
            }
        }
    }

    private fun optMatch(obj: JSONObject, key: String, regex: Regex): String? {
        val value = obj.optString(key, "")
        return value.takeIf { regex.matches(it) }
    }

    private fun optInt(obj: JSONObject, key: String, min: Int, max: Int): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.optInt(key, Int.MIN_VALUE)
        return value.takeIf { it in min..max }
    }

    private fun optLong(obj: JSONObject, key: String, min: Long, max: Long): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.optLong(key, Long.MIN_VALUE)
        return value.takeIf { it in min..max }
    }

    private fun parseCode(raw: String): Code? {
        val upper = raw.uppercase(Locale.ROOT)
        val mapped = when (upper) {
            "LOGIN_REQUIRED" -> "AUTH"
            "ACCESS_DENIED" -> "BLOCKED"
            "ADMIN_REQUIRED" -> "AUTH"
            else -> upper
        }
        return mapped.takeIf { it in codeNames }?.let { Code.valueOf(it) }
    }
    private fun parseReason(raw: String): Reason? = raw.uppercase(Locale.ROOT).takeIf { it in reasonNames }?.let { Reason.valueOf(it) }
    private fun parseType(raw: String): ErrorType? = raw.uppercase(Locale.ROOT).takeIf { it in typeNames }?.let { ErrorType.valueOf(it) }
    private fun parseHost(raw: String): String? {
        val value = raw.lowercase(Locale.ROOT)
        return value.takeIf { it.length in 1..253 && hostRegex.matches(it) && it.any(Char::isLetter) }
    }
    private fun parseTransport(raw: String): Transport? = Transport.entries.firstOrNull { it.value == raw }
    private fun parseCacheHit(raw: String): CacheHit? = CacheHit.entries.firstOrNull { it.value == raw }

    private fun serialize(entry: Entry): String {
        val fields = JSONObject().put("event", entry.event.key).put("outcome", entry.event.outcome)
        if (entry.debugFlag) fields.put("level", "debug")
        entry.code?.let { fields.put("code", it.name) }
        entry.reason?.let { fields.put("reason", it.name) }
        entry.status?.let { fields.put("status", it) }
        entry.elapsedMs?.let { fields.put("elapsedMs", it) }
        entry.host?.let { fields.put("host", it) }
        entry.transport?.let { fields.put("transport", it.value) }
        entry.type?.let { fields.put("type", it.name) }
        entry.site?.let { fields.put("site", it) }
        entry.action?.let { fields.put("action", it) }
        entry.messageKey?.let { fields.put("messageKey", it) }
        entry.requestId?.let { fields.put("requestId", it) }
        entry.method?.let { fields.put("method", it) }
        entry.bytes?.let { fields.put("bytes", it) }
        entry.cacheHit?.let { fields.put("cacheHit", it.value) }
        entry.playbackState?.let { fields.put("playbackState", it.value) }
        entry.attempt?.let { fields.put("attempt", it) }
        entry.stage?.let { fields.put("stage", it.value) }
        if (entry.count > 1) {
            fields.put("count", entry.count)
            fields.put("firstTime", formatTime(entry.firstTime))
        }
        return JSONObject().put("time", formatTime(entry.time)).put("fields", fields).toString()
    }

    private fun parseLine(line: String): Entry? {
        val obj = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val timeText = obj.optString("time", "")
        if (!isoTime.matches(timeText)) return null
        val fields = obj.optJSONObject("fields") ?: return null
        val key = fields.optString("event", "")
        val outcome = fields.optString("outcome", "")
        if ((key to outcome) !in eventPairs) return null
        val event = Event.entries.firstOrNull { it.key == key && it.outcome == outcome } ?: return null
        val levelRaw = fields.optString("level", "")
        if (levelRaw.isNotEmpty() && levelRaw != "debug") return null
        val parsedTime = parseIsoTime(timeText) ?: return null
        val count = optInt(fields, "count", 1, 1_000_000) ?: 1
        val firstTime = fields.optString("firstTime", "").takeIf { isoTime.matches(it) }?.let(::parseIsoTime) ?: parsedTime
        return Entry(
            time = parsedTime,
            event = event,
            debugFlag = event.level == Level.DEBUG || levelRaw == "debug",
            code = fields.optString("code", "").takeIf { it.isNotEmpty() }?.let(::parseCode),
            reason = fields.optString("reason", "").takeIf { it.isNotEmpty() }?.let(::parseReason),
            status = optInt(fields, "status", 100, 599),
            elapsedMs = optLong(fields, "elapsedMs", 0, MAX_ELAPSED_MS),
            host = parseHost(fields.optString("host", "")),
            transport = parseTransport(fields.optString("transport", "")),
            type = parseType(fields.optString("type", "")),
            site = optMatch(fields, "site", siteRegex),
            action = optMatch(fields, "action", actionRegex),
            messageKey = fields.optString("messageKey", "").takeIf { it in messageKeys },
            requestId = fields.optString("requestId", "").takeIf { requestIdRegex.matches(it) },
            method = fields.optString("method", "").uppercase(Locale.ROOT).takeIf { it in httpMethods },
            bytes = optLong(fields, "bytes", 0, MAX_BYTES),
            cacheHit = parseCacheHit(fields.optString("cacheHit", "")),
            playbackState = PlaybackState.entries.firstOrNull { it.value == fields.optString("playbackState", "") },
            stage = Stage.entries.firstOrNull { it.value == fields.optString("stage", "") },
            attempt = optInt(fields, "attempt", 0, 9),
            count = count,
            firstTime = firstTime
        )
    }

    private fun parseIsoTime(text: String): Long? {
        val pattern = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
        return runCatching {
            synchronized(timeLock) {
                SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(text)?.time
            }
        }.getOrNull()
    }

    private fun format(entry: Entry, redacted: Boolean): String {
        val builder = StringBuilder()
        builder.append(formatTime(entry.time))
            .append(" event=").append(entry.event.key)
            .append(" outcome=").append(entry.event.outcome)
        if (entry.debugFlag) builder.append(" level=debug")
        entry.code?.let { builder.append(" code=").append(it.name) }
        entry.reason?.let { builder.append(" reason=").append(it.name) }
        entry.status?.let { builder.append(" status=").append(it) }
        entry.elapsedMs?.let { builder.append(" elapsedMs=").append(it) }
        entry.site?.let { builder.append(" site=").append(it) }
        entry.action?.let { builder.append(" action=").append(it) }
        entry.method?.let { builder.append(" method=").append(it) }
        entry.requestId?.let { builder.append(" requestId=").append(it) }
        entry.bytes?.let { builder.append(" bytes=").append(it) }
        entry.cacheHit?.let { builder.append(" cacheHit=").append(it.value) }
        entry.type?.let { builder.append(" type=").append(it.name) }
        entry.messageKey?.let { builder.append(" messageKey=").append(it) }
        entry.transport?.let { builder.append(" transport=").append(it.value) }
        if (!redacted) entry.host?.let { builder.append(" host=").append(it) }
        entry.playbackState?.let { builder.append(" playbackState=").append(it.value) }
        entry.attempt?.let { builder.append(" attempt=").append(it) }
        entry.stage?.let { builder.append(" stage=").append(it.value) }
        if (entry.count > 1) {
            builder.append(" count=").append(entry.count)
            builder.append(" firstTime=").append(formatTime(entry.firstTime))
        }
        return builder.toString()
    }

    private fun readNewestFirst(limit: Int?, emit: (Entry) -> Unit) {
        var read = 0
        var held: Entry? = null
        fun flushHeld() {
            held?.let(emit)
            held = null
        }
        outer@ for (i in 0 until PERSISTENT_FILE_COUNT) {
            val file = log(i)
            if (!file.isFile) continue
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            for (j in lines.indices.reversed()) {
                val entry = parseLine(lines[j]) ?: continue
                val current = held
                if (current != null && current.event == entry.event &&
                    current.event.level == Level.NORMAL && current.mergeKey() == entry.mergeKey() &&
                    kotlin.math.abs(current.time - entry.time) <= MERGE_WINDOW_MS
                ) {
                    // 同一事件在合并窗口内合并计数，保留首次时间与总次数。
                    current.count += entry.count
                    current.firstTime = minOf(current.firstTime, entry.firstTime)
                } else {
                    flushHeld()
                    held = entry
                }
                read++
                if (limit != null && read >= limit) break@outer
            }
        }
        flushHeld()
    }

    /** 页面展示用：最近 limit 条（默认 2000），新事件在前；会先刷出缓冲中的批量写入。 */
    suspend fun recent(limit: Int = MAX_RECENT, redacted: Boolean = false): List<String> = withContext(dispatcher) {
        flushLocked()
        val cap = limit.coerceIn(1, MAX_RECENT)
        val out = ArrayList<String>(minOf(cap, 2000))
        readNewestFirst(cap) { entry -> out.add(format(entry, redacted)) }
        out
    }

    /** 导出用：流式读取全部保留日志，不构造完整字符串；新事件在前，并应用脱敏模式。 */
    suspend fun exportLines(redacted: Boolean, out: Appendable) = withContext(dispatcher) {
        flushLocked()
        readNewestFirst(null) { entry ->
            out.append(format(entry, redacted)).append('\n')
        }
    }

    /** 报告中涉及的插件：只取日志条目里出现过的 site，不枚举全部已安装插件。 */
    suspend fun relatedSites(limit: Int? = null): List<String> = withContext(dispatcher) {
        flushLocked()
        val cap = limit?.coerceIn(1, MAX_RECENT)
        val sites = LinkedHashSet<String>()
        readNewestFirst(cap) { entry -> entry.site?.let(sites::add) }
        sites.toList()
    }

    /** 报告头插件行：脱敏模式不列插件名；普通模式只列日志涉及的插件并按条数封顶。 */
    fun pluginSummary(redacted: Boolean, related: List<String>, versions: Map<String, String>): String {
        if (redacted || related.isEmpty()) return "-"
        val shown = related.take(MAX_REPORT_PLUGINS).map { key ->
            val version = versions[key]?.takeIf { it.isNotBlank() }
            if (version == null) key else "$key@$version"
        }.toMutableList()
        if (related.size > MAX_REPORT_PLUGINS) shown.add("+${related.size - MAX_REPORT_PLUGINS}")
        return shown.joinToString(", ")
    }

    suspend fun flush() = withContext(dispatcher) { flushLocked() }

    /** 生命周期回调里同步请求刷盘（不阻塞调用线程）。 */
    fun requestFlush() {
        if (!initialized) return
        try {
            worker.execute { runCatching { flushLocked() } }
        } catch (_: Throwable) {
        }
    }
}
