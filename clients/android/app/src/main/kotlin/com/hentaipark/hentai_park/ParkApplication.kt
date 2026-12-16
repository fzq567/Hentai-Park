package com.hentaipark.hentai_park

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.media3.common.util.Log

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ParkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        NativeCrashLog.install(this)
        // 在书库数据库和插件初始化之前消费“仅下次开启”的 debug 标志并开始记录启动步骤。
        RuntimeJournal.start(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (started == 0) RuntimeJournal.appForeground()
                started++
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) {
                    RuntimeJournal.appBackground()
                    RuntimeJournal.requestFlush()
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // 默认日志会拼接完整的异常栈、媒体地址和本地路径。
        Log.setLogger(object : Log.Logger {
            private val playerEvent = Regex("^(Init|Release) ([a-f0-9]{1,8}) \\[")
            override fun d(tag: String, message: String, throwable: Throwable?) = Unit
            override fun i(tag: String, message: String, throwable: Throwable?) {
                if (tag != "ExoPlayerImpl") return
                val match = playerEvent.find(message) ?: return
                RuntimeJournal.record(if (match.groupValues[1] == "Init") RuntimeJournal.Event.PlayerStart else RuntimeJournal.Event.PlayerStop)
                android.util.Log.i("ExoPlayerImpl", match.groupValues[1] + " " + match.groupValues[2])
            }
            override fun w(tag: String, message: String, throwable: Throwable?) {
                RuntimeJournal.record(RuntimeJournal.Event.MediaWarning)
                android.util.Log.w("ParkMedia", "event=media.warning")
            }
            override fun e(tag: String, message: String, throwable: Throwable?) {
                RuntimeJournal.record(RuntimeJournal.Event.MediaError)
                android.util.Log.e("ParkMedia", "event=media.error code=MEDIA_PLAYBACK_ERROR")
            }
        })
    }
}
