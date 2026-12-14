package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import uniffi.park_ffi.SourceImages
import java.io.FileInputStream
import java.lang.ref.WeakReference
import java.security.MessageDigest

internal val LocalDecodedCovers = compositionLocalOf<DecodedCovers?> { null }
// 网络请求仍使用站点的并发上限。只限制同时做校验和像素解码的任务数。
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal val coverDecodeDispatcher = Dispatchers.IO.limitedParallelism(2)
internal data class CoverLoad(val bitmap: Bitmap, val reused: Boolean)

/** 只保留当前前台会话的列表封面。淘汰时视图可能还在使用图片，不主动 recycle。 */
internal class DecodedCovers {
    private class Entry(
        val bitmap: Bitmap, val fingerprint: ByteArray,
        val loader: WeakReference<SourceImages>, val row: WeakReference<JSONObject>,
    )

    private val limit = minOf(Runtime.getRuntime().maxMemory() / 8, 32L * 1024 * 1024).toInt()
    private val memory = object : LruCache<CoverKey, Entry>(limit) {
        override fun sizeOf(key: CoverKey, value: Entry) = value.bitmap.allocationByteCount.coerceAtLeast(256 * 1024)
    }
    private var generation = 0L

    @Synchronized
    fun clear() {
        generation++
        memory.evictAll()
    }

    // 仅同一个原生加载器、同一条结果可立即复用，刷新或切换账号后重新经过原生图片授权。
    fun current(origin: CoverOrigin, loader: SourceImages): Bitmap? {
        val row = origin.row ?: return null
        return memory.get(origin.key)?.takeIf {
            it.loader.get() === loader && it.row.get() === row && !it.bitmap.isRecycled
        }?.bitmap
    }

    // 返回主页时加载器可能已重建。原生授权返回的是临时文件，在持有租约时核对内容。
    fun load(key: CoverKey, row: JSONObject?, loader: SourceImages, path: String, decode: () -> Bitmap): CoverLoad {
        val version = synchronized(this) { generation }
        val hash = MessageDigest.getInstance("SHA-256")
        FileInputStream(path).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val length = input.read(buffer)
                if (length < 0) break
                hash.update(buffer, 0, length)
            }
        }
        val fingerprint = hash.digest()
        val hit = memory.get(key)?.takeIf {
            !it.bitmap.isRecycled && it.fingerprint.contentEquals(fingerprint)
        }?.bitmap
        val image = hit ?: decode()
        synchronized(this) {
            if (generation == version && image.allocationByteCount <= limit / 2) {
                memory.put(key, Entry(image, fingerprint, WeakReference(loader), WeakReference(row)))
            }
        }
        return CoverLoad(image, hit != null)
    }
}
