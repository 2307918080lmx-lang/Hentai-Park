package com.hentaipark.hentai_park

import android.app.Application
import androidx.media3.common.util.Log
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ParkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        bypassLoopbackProxy()
        NativeCrashLog.install(this)
        RuntimeJournal.start(this)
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

    // 仅本机 HTTP 播放端口直连，远端媒体继续由原生传输层处理代理。
    private fun bypassLoopbackProxy() {
        val system = ProxySelector.getDefault() ?: return
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                if (uri.port > 0 && uri.scheme.equals("http", ignoreCase = true)) {
                    when (uri.host?.lowercase()) {
                        "127.0.0.1", "localhost", "::1", "[::1]" -> return listOf(Proxy.NO_PROXY)
                    }
                }
                return system.select(uri)
            }

            override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) {
                system.connectFailed(uri, address, failure)
            }
        })
    }
}
