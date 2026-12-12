package com.hentaipark.hentai_park

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.util.Base64
import com.it_nomads.fluttersecurestorage.FlutterSecureStorage
import com.it_nomads.fluttersecurestorage.FlutterSecureStorageConfig
import com.it_nomads.fluttersecurestorage.SecurePreferencesCallback
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CompletableFuture
// 核心在恢复事务前须能认证本机站点文件。
import uniffi.park_ffi.setPrivateStorageKey
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.RecoveryBrowser
// 后台恢复任务按核心的存储错误类型决定是否重试。
import uniffi.park_ffi.StorageException

// 酒馆 API 密钥和本机数据密钥共用系统保险库，读取失败时保留原数据。
internal suspend fun vault(context: Context): FlutterSecureStorage = suspendCancellableCoroutine { continuation ->
    val backend = FlutterSecureStorage(context.applicationContext)
    backend.initialize(FlutterSecureStorageConfig(mapOf("resetOnError" to false)), object: SecurePreferencesCallback<Void> {
        override fun onSuccess(result: Void?) { continuation.resume(backend) }
        override fun onError(error: Exception) { continuation.resumeWithException(error) }
    })
}

// 前台、下载和订阅可能并发首次打开书库。写后读回并交给核心后才允许其他线程使用。
private object StorageKey {
    private var ready = false
    @Synchronized fun install(context: Context) {
        if (ready) return
        val backend = runBlocking { vault(context) }
        val ref = backend.addPrefixToKey("park_private_storage_v1")
        val stored = backend.read(ref) ?: run {
            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            backend.write(ref, Base64.encodeToString(key, Base64.NO_WRAP))
            checkNotNull(backend.read(ref))
        }
        setPrivateStorageKey(Base64.decode(stored, Base64.NO_WRAP))
        ready = true
    }
}

internal fun openLibrary(context: Context): ProgressStore {
    check(Looper.myLooper() != Looper.getMainLooper())
    try {
        StorageKey.install(context)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // 密钥读取、写后校验或解码失败时停止开库，让前台和后台走已有的存储错误处理。
        throw StorageException.IoFailure()
    }
    return ProgressStore.openLibraryWithBrowser(context.filesDir.absolutePath, AndroidRecoveryBrowser)
}

internal object AndroidRecoveryBrowser : RecoveryBrowser {
    override fun setCookie(source: String, url: String, header: String): Boolean {
        val acknowledged = CompletableFuture<Boolean>()
        val handler = Handler(Looper.getMainLooper())
        if (!handler.post {
            try {
                CookieManager.getInstance().setCookie(url, header) { acknowledged.complete(it) }
            } catch (_: RuntimeException) {
                acknowledged.complete(false)
            }
        }) return false
        return acknowledged.join()
    }

    override fun flush(): Boolean = try {
        CookieManager.getInstance().flush()
        true
    } catch (_: RuntimeException) {
        false
    }
}
