@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

private suspend fun nativeCrashLines(context: Context): List<String> {
    val native = suspendCancellableCoroutine<List<Map<String, Any?>>> { continuation ->
        NativeCrashLog.read(context) { rows, error ->
            if (continuation.isActive) {
                if (error != null) continuation.resumeWithException(error) else continuation.resume(rows.orEmpty())
            }
        }
    }
    val lines = ArrayList<String>()
    for (record in native) {
        val fields = record["fields"] as? Map<*, *> ?: continue
        val line = StringBuilder()
        line.append(record["time"])
        for (key in listOf("event", "reason", "type", "exitStatus", "library")) {
            fields[key]?.let { line.append(' ').append(key).append('=').append(it) }
        }
        lines.add(line.toString())
    }
    return lines
}

private suspend fun pluginVersions(context: Context, prefs: ReaderPreferences, related: List<String>): Map<String, String> {
    if (related.isEmpty()) return emptyMap()
    return try {
        val wanted = related.toSet()
        val raw = sourceCall(context, prefs.proxy) { service, request -> service.pluginRegistry(request) }
        val rows = JSONObject(raw).optJSONArray("sources") ?: return emptyMap()
        val result = HashMap<String, String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val key = row.optString("key").takeIf { it.isNotBlank() } ?: continue
            if (key in wanted) result[key] = row.optString("version")
        }
        result
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        emptyMap()
    }
}

/** 报告头部：应用版本、代理是否设置、日志涉及的插件版本；脱敏模式隐藏系统详细版本、host 与插件名。 */
private suspend fun reportHeader(context: Context, prefs: ReaderPreferences, redacted: Boolean, related: List<String>): String {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val versionName = info.versionName.orEmpty()
    val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    val platform = if (redacted) "Android" else "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    val plugins = if (redacted) emptyMap() else pluginVersions(context, prefs, related)
    return buildString {
        appendLine("HentaiPark $versionName ($versionCode)")
        appendLine(platform)
        appendLine("ProxyConfigured: ${prefs.proxy.isNotBlank()}")
        appendLine("Plugins: ${RuntimeJournal.pluginSummary(redacted, related, plugins)}")
    }
}

private suspend fun diagnosticReport(context: Context, prefs: ReaderPreferences, redacted: Boolean): String {
    val related = RuntimeJournal.relatedSites(2000)
    val header = reportHeader(context, prefs, redacted, related)
    val recent = RuntimeJournal.recent(2000, redacted)
    val native = nativeCrashLines(context)
    return buildString {
        append(header)
        for (line in recent) append(line).append('\n')
        for (line in native) append(line).append('\n')
    }.trimEnd()
}

internal suspend fun exportDiagnosticReport(context: Context, prefs: ReaderPreferences) {
    val redacted = prefs.redactedLogs
    val related = RuntimeJournal.relatedSites(null)
    val header = reportHeader(context, prefs, redacted, related)
    val crashes = nativeCrashLines(context)
    val uri = withContext(Dispatchers.IO) {
        ExportFileProvider.shareDiagnostic(context) { writer ->
            writer.write(header)
            runBlocking { RuntimeJournal.exportLines(redacted, writer) }
            for (line in crashes) {
                writer.write(line)
                writer.write("\n")
            }
        }
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(context.contentResolver, "hentaipark_log.txt", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, prefs.tr("导出诊断日志")))
}

@Composable
internal fun RuntimeLogPage(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf<RuntimeJournal.Options?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var choice by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block(); error = null }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "操作失败，请重试" }
            finally { busy = false }
        }
    }
    LaunchedEffect(revision, prefs.redactedLogs) {
        report = null
        try {
            options = RuntimeJournal.options()
            report = diagnosticReport(context, prefs, prefs.redactedLogs)
            error = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "日志读取失败" }
    }
    BackHandler(onBack = dismiss)
    SettingsScrollPage(prefs, prefs.tr("运行日志"), dismiss) {
        FlowRow {
            ParkTool(prefs.tr("刷新"), R.drawable.refresh_action, enabled = !busy) { revision++ }
            val displayed = report
            ParkTool(prefs.tr("导出诊断日志"), R.drawable.settings_backup, enabled = !busy && displayed != null) {
                if (displayed != null) action { exportDiagnosticReport(context, prefs) }
            }
        }
        SettingsGroup {
            options?.let { value ->
                val description = when {
                    value.active -> "已开启，仅本次运行有效"
                    value.scheduled -> "将在下次启动时开启"
                    else -> "记录请求耗时、重试、缓存与播放器状态，不记录私人内容"
                }
                SettingsSwitch(prefs.tr("debug 日志"), value.active || value.scheduled, !busy, prefs.tr(description)) { enabled ->
                    if (enabled) choice = true else action { RuntimeJournal.setDebug(false, false); revision++ }
                }
                SettingsDivider()
                SettingsSwitch(prefs.tr("长效日志"), value.persistent, !busy,
                    prefs.tr("追加保存运行日志，达到 100 MiB 后淘汰最早记录；关闭后立即覆盖历史，仅保留本次运行的最近日志。")) { enabled ->
                    action { RuntimeJournal.retain(enabled); revision++ }
                }
                SettingsDivider()
            }
            SettingsSwitch(prefs.tr("脱敏模式"), prefs.redactedLogs, !busy) { value -> action { prefs.setRedactedLogs(value) } }
        }
        error?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
        report?.let { text ->
            SettingsGroup {
                SettingsInset {
                    SelectionContainer {
                        Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    if (choice) ModalBottomSheet(onDismissRequest = { choice = false }) {
        Text(prefs.tr("开启 debug 日志"), modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
        listOf(false to "仅本次开启", true to "仅下次开启").forEach { (next, label) ->
            TextButton(onClick = { choice = false; action { RuntimeJournal.setDebug(!next, next); revision++ } },
                modifier = Modifier.fillMaxWidth()) { Text(prefs.tr(label)) }
        }
    }
}
