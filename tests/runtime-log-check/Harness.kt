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

private fun sourceEvent(site: String, action: String, outcome: String, host: String = "cdn.example.com") = JSONObject()
    .put("kind", "source_call")
    .put("site", site)
    .put("action", action)
    .put("outcome", outcome)
    .put("code", "NETWORK")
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
    check(!logFile.isFile || logFile.length() == 0L, "批量写入：250ms 前不逐条落盘")
    delay(400)
    check(logFile.isFile && logFile.readText().contains("event=source_feed") || logFile.readText().contains("source_feed"), "批量写入：250ms 后落盘")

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
            "limit" -> scenarioLimit(root)
            else -> error("unknown scenario")
        }
    } finally {
        root.deleteRecursively()
    }
    println("RESULT failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
