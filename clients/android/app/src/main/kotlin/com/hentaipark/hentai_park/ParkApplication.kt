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

    // 本地播放服务只监听回环地址。系统 Wi-Fi 代理会把 127.0.0.1 的请求也转给代理，
    // 而代理通常在另一台设备上，无法回连本机端口，播放器只会收到 502。
    private fun bypassLoopbackProxy() {
        val system = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            private fun loopback(uri: URI) =
                uri.host?.lowercase() in setOf("127.0.0.1", "localhost", "::1", "[::1]")

            override fun select(uri: URI): List<Proxy> =
                if (loopback(uri)) listOf(Proxy.NO_PROXY)
                else system?.select(uri) ?: listOf(Proxy.NO_PROXY)

            override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) {
                system?.connectFailed(uri, address, failure)
            }
        })
    }
}
