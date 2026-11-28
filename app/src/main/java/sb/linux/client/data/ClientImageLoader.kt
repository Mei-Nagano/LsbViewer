package sb.linux.client.data

import android.content.Context
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import sb.linux.client.common.error.LsbException

internal class ClientImageLoader(
    private val context: Context,
    private val http: OkHttpClient,
    private val solveChallenge: suspend (String, String) -> Boolean,
    private val isValidImage: (ByteArray) -> Boolean,
    private val hasChallenge: (String) -> Boolean,
    private val userAgent: String,
) {
    private data class CachedImage(val bytes: ByteArray, val fetchedAt: Long) {
        fun isFresh(now: Long): Boolean = now - fetchedAt in 0 until 60_000L
    }
    /** 头像内存缓存：按字节数淘汰（LRU），避免大图/动图把进程内存顶爆 */
    private val avatarMemoryCache = object : LruCache<String, CachedImage>(AVATAR_CACHE_BYTES) {
        override fun sizeOf(key: String, value: CachedImage): Int = value.bytes.size
    }

    /** 表情动图内存缓存：与头像缓存完全隔离，只驻留 <= 2MB 的动图字节 */
    private val animatedMemoryCache = object : LruCache<String, ByteArray>(ANIMATED_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }
    private val avatarInFlight = java.util.concurrent.ConcurrentHashMap<Pair<Long, String>, CompletableDeferred<ByteArray>>()
    private val cacheLock = Any()
    private var cacheGeneration = 0L
    private val avatarCacheDir: File by lazy { File(context.cacheDir, "lsb_avatar_cache").apply { mkdirs() } }
    /**
     * 拉取图片原始字节（源站头像等静态资源被 /FL/CC/VALIDATOR 重定向验证盾保护，
     * OkHttp 自动跟随 302 验证链）。
     * 三重防护：并发去重（同 URL 只发一次请求）、魔数校验（防验证页 HTML 混入缓存）、
     * 磁盘缓存读取时再校验（历史坏缓存自动删除自愈，不再永久显示失败）。
     */
    /** 同步窥探头像内存缓存（无网络/磁盘 IO）：列表滚动时缓存命中的头像首帧直接出图，
     *  免去 IO 协程调度与占位符→图片的跳变（快滑掉帧与头像闪现的主因） */
    fun peekAvatarBytes(url: String): ByteArray? = avatarMemoryCache.get(url)?.bytes

    fun cacheSize(): Long = synchronized(cacheLock) {
        avatarCacheDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    fun clearCache() = synchronized(cacheLock) {
        cacheGeneration++
        avatarMemoryCache.evictAll()
        animatedMemoryCache.evictAll()
        avatarCacheDir.listFiles()?.filter { it.isFile }?.forEach { file ->
            check(file.delete() || !file.exists()) { "头像缓存清理失败" }
        }
    }

    suspend fun fetchBytes(url: String): ByteArray =
        // 动图默认走独立缓存：单张动图动辄几 MB，不能挤进头像 LRU
        if (looksAnimatedUrl(url)) fetchAnimatedBytes(url) else fetchCached(url, storeInAvatarCache = true)

    /** 表情动图字节：只把 <= 2MB 的动图放进独立 LRU，超过阈值的直接用后即释放，不驻留内存缓存 */
    suspend fun fetchAnimatedBytes(url: String): ByteArray {
        animatedMemoryCache.get(url)?.let { return it }
        val bytes = fetchCached(url, storeInAvatarCache = false)
        if (bytes.size <= ANIMATED_ENTRY_MAX_BYTES) animatedMemoryCache.put(url, bytes)
        return bytes
    }

    private suspend fun fetchCached(url: String, storeInAvatarCache: Boolean): ByteArray = withContext(Dispatchers.IO) {
        // v3 不继承旧版忽略版本参数写入的永久缓存。
        val cacheFile = File(avatarCacheDir, "v3_${url.hashCode().toString(16)}.dat")
        val generation = synchronized(cacheLock) {
            val now = System.currentTimeMillis()
            val memEntry = if (storeInAvatarCache) avatarMemoryCache.get(url) else null
            memEntry?.takeIf { it.isFresh(now) }?.let { return@withContext it.bytes }
            if (memEntry == null && cacheFile.exists()) {
                val cached = runCatching { cacheFile.readBytes() }.getOrDefault(ByteArray(0))
                if (isValidImage(cached)) {
                    val entry = CachedImage(cached, cacheFile.lastModified())
                    if (storeInAvatarCache) avatarMemoryCache.put(url, entry)
                    if (entry.isFresh(now)) return@withContext cached
                } else runCatching { cacheFile.delete() }
            }
            cacheGeneration
        }
        // 并发去重：首个请求完成前，同 URL 的后续请求共享其结果
        val mine = CompletableDeferred<ByteArray>()
        val requestKey = generation to url
        val existing = avatarInFlight.putIfAbsent(requestKey, mine)
        if (existing != null) return@withContext existing.await()
        try {
            val bytes = fetchImageBytes(url)
            synchronized(cacheLock) {
                if (generation == cacheGeneration) {
                    if (storeInAvatarCache) {
                        avatarMemoryCache.put(url, CachedImage(bytes, System.currentTimeMillis()))
                    }
                    runCatching { cacheFile.writeBytes(bytes) }
                }
            }
            mine.complete(bytes)
            bytes
        } catch (e: Exception) {
            // 首个请求被取消不能连累等待者：等待者收到普通异常后仍可走 URL 兜底
            mine.completeExceptionally(
                if (e is kotlinx.coroutines.CancellationException) LsbException("图片请求中断") else e
            )
            throw e
        } finally {
            avatarInFlight.remove(requestKey, mine)
        }
    }

    /** 图片网络拉取：魔数校验为准（不信任 Content-Type）；?v= 参数 504 时去参重试；验证页触发 solveUam 后重试 */
    private suspend fun fetchImageBytes(url: String): ByteArray {
        // 保留源站版本参数；只有原地址失败才使用历史网关兼容路径。
        val candidates = if (url.contains('?')) listOf(url, url.substringBefore('?')) else listOf(url)

        var result: ByteArray? = null
        for (candidate in candidates) {
            val req = Request.Builder().url(candidate)
                .header("User-Agent", userAgent)
                .header("Accept", "image/avif,image/webp,image/svg+xml,image/*,*/*;q=0.8")
                .header("Cache-Control", "max-age=0")
                .tag(ImageTraffic::class.java, ImageTraffic)
                .build()
            run attempt@{
                repeat(3) {
                    http.newCall(req).execute().use { r ->
                        val b = r.body?.bytes() ?: ByteArray(0)
                        if (isValidImage(b)) {
                            result = b
                            return@attempt
                        }
                        // 内容不是图片：仅真正命中验证特征时才触发验证恢复
                        // （504 空体等网关错误不该弹验证页，直接重试/换候选）
                        val html = String(b, Charsets.UTF_8)
                        if (hasChallenge(html)) {
                            val resolved = runCatching {
                                solveChallenge(r.request.url.toString(), html)
                            }.getOrDefault(false)
                            // 用户取消：别再为这张图重复弹验证，交给外层兜底逻辑
                            if (!resolved) return@attempt
                        }
                    }
                }
            }
            if (result != null) break
        }
        return result ?: throw LsbException("图片加载失败")
    }

    private fun looksAnimatedUrl(url: String): Boolean =
        ANIMATABLE_URL.containsMatchIn(url)

    private companion object {
        const val AVATAR_CACHE_BYTES = 8 * 1024 * 1024
        const val ANIMATED_CACHE_BYTES = 4 * 1024 * 1024
        const val ANIMATED_ENTRY_MAX_BYTES = 2 * 1024 * 1024
        val ANIMATABLE_URL = Regex("""\.(?:gif|webp)(?:$|[?#])""", RegexOption.IGNORE_CASE)
    }
}
