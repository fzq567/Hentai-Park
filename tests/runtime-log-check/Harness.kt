package com.hentaipark.hentai_park

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

private var failures = 0
private fun check(condition: Boolean, message: String) {
    if (condition) println("PASS $message") else { failures++; println("FAIL $message") }
}

private class FakeContext(private val dir: File) : Context() {
    override val filesDir: File get() = dir
}

private fun sourceEvent(site: String, action: String, outcome: String, host: String = "cdn.example.com", code: String = "NETWORK") = JSONObject()
    .put("kind", "source_call")
    .put("site", site)
    .put("action", action)
    .put("outcome", outcome)
    .put("code", code)
    .put("status", 502)
    .put("reason", "CONNECTION")
    .put("host", host)
    .put("transport", "native")
    .put("elapsedMs", 123)
    .put("requestId", "12")
    .put("method", "GET")
    .put("bytes", 128)
    .put("cacheHit", "miss")
    .put("attempt", 1)
    .put("retry", true)
    .put("url", "https://evil.test/private?token=abc")
    .put("message", "topsecret")
    .toString()

private suspend fun scenarioBasic(root: File) {
    val context = FakeContext(root)
    val park = File(root, "park")
    RuntimeJournal.start(context)
    val logFile = File(park, "logs/runtime.log")
    RuntimeJournal.record(RuntimeJournal.Event.SourceFeed, RuntimeJournal.Code.NETWORK)
    delay(80)
    check(!logFile.isFile || !logFile.readText().contains("source_feed"), "批量写入：250ms 前不逐条落盘")
    delay(400)
    check(logFile.isFile && logFile.readText().contains("source_feed"), "批量写入：250ms 后落盘")

    RuntimeJournal.onRuntimeEvent(sourceEvent("hanime1", "feed", "failure"))
    RuntimeJournal.record(RuntimeJournal.Event.PlayerStart) // debug 事件，普通模式下丢弃
    delay(300)
    val full = RuntimeJournal.recent(2000, false)
    val text = full.joinToString("\n")
    check(text.contains("event=source_call outcome=failure"), "普通模式站点失败可见")
    check(text.contains("code=NETWORK") && text.contains("status=502") && text.contains("host=cdn.example.com"), "白名单字段写入并读回")
    check(text.contains("requestId=12") && text.contains("method=GET") && text.contains("bytes=128") && text.contains("cacheHit=miss") && text.contains("attempt=1"), "请求字段写入并读回")
    check(text.contains("event=source_retry outcome=retry"), "重试事件写入")
    check(!text.contains("evil.test") && !text.contains("token=abc") && !text.contains("topsecret") && !text.contains("url="), "自由文本与额外字段被丢弃")
    check(!text.contains("event=player"), "debug 关闭时 debug 事件不记录")
    val redacted = RuntimeJournal.recent(2000, true).joinToString("\n")
    check(!redacted.contains("host="), "脱敏模式隐藏 host")
    check(redacted.contains("event=source_call"), "脱敏模式仍展示事件")

    val out = StringBuilder()
    RuntimeJournal.exportLines(false, out)
    check(out.lines().filter { it.isNotBlank() }.size == full.size, "导出包含全部保留事件（小样本）")

    RuntimeJournal.setDebug(true, false)
    RuntimeJournal.record(RuntimeJournal.Event.PlayerStart)
    RuntimeJournal.startupStep(RuntimeJournal.Stage.STORAGE)
    val debugText = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(debugText.contains("event=player outcome=started level=debug"), "debug 开启后 debug 事件可见")
    check(debugText.contains("event=startup outcome=step level=debug") && debugText.contains("stage=storage"), "启动步骤记录")

    repeat(5) { RuntimeJournal.record(RuntimeJournal.Event.SourceSearch, RuntimeJournal.Code.TIMEOUT) }
    val merged = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(merged.contains("count=5"), "相同事件在合并窗口内合并计数")

    // 状态变化：失败→成功记录恢复，成功→成功不逐次记录；空列表只在状态变化时记录
    RuntimeJournal.onRuntimeEvent(sourceEvent("siteA", "feed", "failure"))
    RuntimeJournal.onRuntimeEvent(sourceEvent("siteA", "feed", "success"))
    val beforeRepeat = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(beforeRepeat.contains("event=source_call outcome=success"), "失败后恢复记录成功结果")
    val beforeCount = beforeRepeat.lines().count { it.contains("event=source_call outcome=success") && it.contains("site=siteA") }
    RuntimeJournal.onRuntimeEvent(sourceEvent("siteA", "feed", "success"))
    val afterRepeat = RuntimeJournal.recent(2000, false).joinToString("\n")
    val afterCount = afterRepeat.lines().count { it.contains("event=source_call outcome=success") && it.contains("site=siteA") }
    check(beforeCount == 1 && afterCount == 1, "连续成功不重复刷屏")
}

private suspend fun scenarioOld(root: File) {
    val context = FakeContext(root)
    val park = File(root, "park")
    val logs = File(park, "logs")
    logs.mkdirs()
    File(park, "log_preferences.json").writeText("{\"persistent\":true}")
    File(logs, "runtime.log").writeText(listOf(
        "{\"time\":\"2026-12-15T08:00:00.000Z\",\"fields\":{\"event\":\"source_feed\",\"outcome\":\"failure\",\"level\":\"debug\",\"code\":\"UNSUPPORTED\",\"host\":\"evil.example\",\"token\":\"abc\"}}",
        "not json",
        "{\"time\":\"2026-12-15T08:01:00.000Z\",\"fields\":{\"event\":\"unknown\",\"outcome\":\"x\"}}",
        "{\"time\":\"2026-12-15T08:02:00.000Z\",\"fields\":{\"event\":\"source_feed\",\"outcome\":\"failure\",\"code\":\"NETWORK\",\"url\":\"https://secret.example/private\"}}"
    ).joinToString("\n") + "\n")
    File(logs, "runtime.log.1").writeText("{\"time\":\"2026-12-15T07:00:00.000Z\",\"fields\":{\"event\":\"session\",\"outcome\":\"started\"}}\n")
    RuntimeJournal.start(context)
    val lines = RuntimeJournal.recent(2000, false)
    val text = lines.joinToString("\n")
    check(text.contains("event=source_feed outcome=failure") && text.contains("code=UNSUPPORTED"), "旧格式 source_feed failure 兼容可读")
    check(text.contains("code=NETWORK"), "旧格式记录可读")
    check(text.contains("host=evil.example"), "白名单 host 保留")
    check(!text.contains("token") && !text.contains("url") && !text.contains("not json") && !text.contains("unknown"), "未知事件、畸形行与非白名单字段被丢弃")
    check(lines.firstOrNull()?.contains("event=session outcome=started") == true || lines.firstOrNull()?.contains("session") == true, "新事件（session started）排在最前")
    val disk = (logs.listFiles() ?: emptyArray()).filter { it.isFile }.joinToString("\n") { it.readText() }
    check(!disk.contains("\"token\"") && !disk.contains("\"url\"") && !disk.contains("not json"), "启动时按白名单重写存量日志")
    RuntimeJournal.onRuntimeEvent(sourceEvent("hanime1", "feed", "failure", host = "CDN.Example.com"))
    val redacted = RuntimeJournal.recent(2000, true).joinToString("\n")
    check(!redacted.contains("host="), "脱敏模式隐藏历史与新增 host")
}

private suspend fun scenarioCorrupt(root: File) {
    val context = FakeContext(root)
    val park = File(root, "park")
    park.mkdirs()
    File(park, "log_preferences.json").writeText("{broken json")
    RuntimeJournal.start(context)
    RuntimeJournal.record(RuntimeJournal.Event.SourceFeed, RuntimeJournal.Code.NETWORK)
    val text = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(text.contains("event=log_recovery outcome=complete"), "偏好损坏恢复默认并记录 log_recovery")
    check(text.contains("event=source_feed outcome=failure"), "偏好损坏后日志仍可用")
    val options = RuntimeJournal.options()
    check(!options.persistent && !options.active && !options.scheduled, "偏好损坏后使用默认选项")
}

private suspend fun scenarioDebugNext(root: File) {
    val context = FakeContext(root)
    val park = File(root, "park")
    park.mkdirs()
    File(park, "log_preferences.json").writeText("{\"persistent\":false,\"debugNextLaunch\":true}")
    RuntimeJournal.start(context)
    val options = RuntimeJournal.options()
    check(options.active && !options.scheduled, "仅下次开启在启动时被消费并生效本次")
    val stored = JSONObject(File(park, "log_preferences.json").readText())
    check(!stored.optBoolean("debugNextLaunch"), "仅下次标志消费后落盘为 false")
    val notice = RuntimeJournal.takeStartupNotice()
    check(notice && !RuntimeJournal.takeStartupNotice(), "启动提示只取一次")
    RuntimeJournal.startupStep(RuntimeJournal.Stage.STORAGE)
    RuntimeJournal.record(RuntimeJournal.Event.PlayerStart)
    val text = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(text.contains("event=startup outcome=step level=debug") && text.contains("event=player"), "debug 模式生效后记录启动步骤与播放事件")
}

private suspend fun scenarioD1(root: File) {
    val context = FakeContext(root)
    RuntimeJournal.start(context)
    RuntimeJournal.onRuntimeEvent(sourceEvent("hanime1", "feed", "failure", code = "UNSUPPORTED"))
    RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceFeed, uniffi.park_ffi.SourceFailure.Unsupported())
    val text = RuntimeJournal.recent(2000, false).joinToString("\n")
    val failures = text.lines().filter { it.contains("event=source_call outcome=failure") }
    check(failures.size == 1, "D1 同一次站点失败只保留一条 source_call failure（实际 ${failures.size}）")
    check(!text.contains("event=source_feed outcome=failure"), "D1 旧 source_feed failure 不双写")
    check(failures.singleOrNull()?.let { line ->
        line.contains("site=hanime1") && line.contains("action=feed") && line.contains("host=cdn.example.com") &&
            line.contains("transport=native") && line.contains("requestId=12") &&
            line.contains("code=UNSUPPORTED") && line.contains("type=UNSUPPORTED") && line.contains("messageKey=source_failed")
    } == true, "D1 source_call 保留 site/action/host/transport/requestId 等诊断字段")
    RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceManifest, uniffi.park_ffi.SourceFailure.Parse())
    RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceHost, uniffi.park_ffi.SourceFailure.Configuration())
    val legacy = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(legacy.contains("event=source_manifest outcome=failure") && legacy.contains("event=source_host outcome=failure"), "D1 无 source_call 的兜底失败仍记录旧事件")
    RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceFeed, uniffi.park_ffi.SourceFailure.Unavailable())
    val fallback = RuntimeJournal.recent(2000, false).joinToString("\n")
    check(fallback.contains("event=source_feed outcome=failure") && fallback.contains("code=UNAVAILABLE"), "D1 无对应调用的站点失败仍补记旧事件")
}

private suspend fun scenarioD2(root: File) {
    val context = FakeContext(root)
    RuntimeJournal.start(context)
    check(RuntimeJournal.relatedSites(2000).isEmpty(), "D2 无站点事件时 relatedSites 为空")
    check(RuntimeJournal.pluginSummary(false, emptyList(), emptyMap()) == "-", "D2 无相关插件时报告头为 -")
    RuntimeJournal.onRuntimeEvent(sourceEvent("siteA", "feed", "failure"))
    RuntimeJournal.onRuntimeEvent(sourceEvent("siteB", "feed", "failure"))
    val related = RuntimeJournal.relatedSites(2000)
    check(related == listOf("siteB", "siteA"), "D2 只收集日志中出现的站点（新→旧：$related）")
    val versions = mapOf("siteA" to "1.2.3", "siteB" to "")
    check(RuntimeJournal.pluginSummary(false, related, versions) == "siteB, siteA@1.2.3", "D2 普通模式只列相关插件版本")
    check(RuntimeJournal.pluginSummary(true, related, versions) == "-", "D2 脱敏模式不列插件名")
    val many = (1..15).map { "site$it" }
    val summary = RuntimeJournal.pluginSummary(false, many, emptyMap())
    check(summary.startsWith("site1, site2") && summary.endsWith("+3"), "D2 相关插件过多时封顶（$summary）")
}

private suspend fun scenarioD4(root: File) {
    val context = FakeContext(root)
    val park = File(root, "park")
    val logs = File(park, "logs").apply { mkdirs() }
    File(park, "log_preferences.json").writeText("{\"persistent\":true,\"debugNextLaunch\":false}")
    val base = System.currentTimeMillis() - 2_200_000L
    val format = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.ROOT).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }
    val fixture = (0 until 2100).map { index ->
        val time = format.format(java.util.Date(base + index * 1000L))
        val event = if (index % 2 == 0) "\"event\":\"app\",\"outcome\":\"foreground\"" else "\"event\":\"app\",\"outcome\":\"background\""
        "{\"time\":\"$time\",\"fields\":{$event}}"
    }
    File(logs, "runtime.log").writeText(fixture.joinToString("\n") + "\n")
    RuntimeJournal.start(context)
    RuntimeJournal.appForeground()
    val recent = RuntimeJournal.recent(2000, false)
    val first = recent.getOrNull(0).orEmpty()
    val second = recent.getOrNull(1).orEmpty()
    check(first.contains("event=app outcome=foreground") && second.contains("event=session outcome=started"),
        "D4 2100 条历史下页面顶部为 app foreground 再 session started")
    fun stamp(line: String): Long = runCatching {
        format.parse(line.substring(0, 24))?.time
    }.getOrNull() ?: 0L
    val tApp = stamp(first)
    val tStarted = stamp(second)
    check(tApp >= tStarted && tStarted > base + 2099 * 1000L, "D4 启动事件时间戳顺序正确且晚于存量历史")
    val raw = File(logs, "runtime.log").readLines()
    val startedIndex = raw.indexOfFirst { it.contains("\"event\":\"session\"") && it.contains("\"outcome\":\"started\"") }
    val appIndex = raw.indexOfLast { it.contains("\"event\":\"app\"") && it.contains("\"outcome\":\"foreground\"") }
    check(startedIndex >= 0 && appIndex > startedIndex, "D4 磁盘顺序为 session started 在 app foreground 之前")
    check(raw.size == 2102, "D4 存量 2100 条加两条启动事件保留（实际 ${raw.size} 行）")
}

private suspend fun scenarioLimit(root: File) {
    val context = FakeContext(root)
    RuntimeJournal.start(context)
    for (i in 0 until 2050) {
        RuntimeJournal.onRuntimeEvent(sourceEvent("site$i", "feed", "failure"))
    }
    val recent = RuntimeJournal.recent(2000, false)
    check(recent.size == 2000, "页面最近事件上限 2000（实际 ${recent.size}）")
    check(recent.first().contains("site=site2049"), "新事件在前（首行应为 site2049）")
    val out = StringBuilder()
    RuntimeJournal.exportLines(false, out)
    val exported = out.lines().filter { it.isNotBlank() }
    check(exported.size >= 2050, "导出包含全部保留日志（实际 ${exported.size} 行）")
}

fun main(args: Array<String>) = runBlocking {
    if (args.firstOrNull() == "freshinstall") {
        val support = File(args.getOrElse(1) { error("support dir required") })
        if (support.exists()) support.deleteRecursively()
        support.mkdirs()
        RuntimeJournal.start(FakeContext(support))
        RuntimeJournal.record(RuntimeJournal.Event.SourceFeed, RuntimeJournal.Code.NETWORK)
        val lines = RuntimeJournal.recent(2000, false)
        val park = File(support, "park")
        val log = File(park, "logs/runtime.log")
        check(!File(park, "park.db").exists(), "建库前 park.db 不存在")
        check(log.isFile && log.length() > 0, "RuntimeJournal 已先写入 park/logs/runtime.log")
        check(lines.any { it.contains("event=source_feed outcome=failure") }, "日志内容包含失败事件")
        println("FRESH_FIXTURE_SUPPORT=" + support.absolutePath)
        println("RESULT failures=" + failures)
        if (failures > 0) kotlin.system.exitProcess(1)
        return@runBlocking
    }
    val root = Files.createTempDirectory("rj-check-").toFile()
    try {
        when (args.firstOrNull() ?: "basic") {
            "basic" -> scenarioBasic(root)
            "old" -> scenarioOld(root)
            "corrupt" -> scenarioCorrupt(root)
            "debugnext" -> scenarioDebugNext(root)
            "d1" -> scenarioD1(root)
            "d2" -> scenarioD2(root)
            "d4" -> scenarioD4(root)
            "limit" -> scenarioLimit(root)
            else -> error("unknown scenario")
        }
    } finally {
        root.deleteRecursively()
    }
    println("RESULT failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
