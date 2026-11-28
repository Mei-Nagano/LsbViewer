package sb.linux.client.ui.content

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import sb.linux.client.LsbApp
import sb.linux.client.common.network.Endpoints
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

private val ANIMATABLE_EXT = Regex("""\.(?:gif|webp)(?:$|[?#])""", RegexOption.IGNORE_CASE)

/** ImageDecoder 头信息判定为非动图时的轻量哨兵：直接放弃解码，交给 AsyncImage 走自己的缓存 */
private object NotAnimatedImage : RuntimeException("静态图片不需要 ImageDecoder 动图解码") {
    override fun fillInStackTrace(): Throwable = this
}

/** GIF / WebP 魔数嗅探：先按字节确认，避免扩展名误判时白跑一次大图解码 */
private fun looksAnimatable(bytes: ByteArray): Boolean {
    fun u(i: Int) = bytes[i].toInt() and 0xFF
    return (bytes.size >= 4 && u(0) == 0x47 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x38) ||
        (bytes.size >= 12 && u(0) == 0x52 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x46 &&
            u(8) == 0x57 && u(9) == 0x45 && u(10) == 0x42 && u(11) == 0x50)
}

/**
 * 表情包图片展示：API 28+ 自动用系统 ImageDecoder 播放 GIF / 动态 WebP，其余情况走 Coil AsyncImage。
 *
 * 只有 URL 看起来能动图时才自己拉字节解码，静态图（含 .webp 静态资源）一律交给 AsyncImage，
 * 避免两路并发重复下载；解码前先按魔数与头信息确认真是动图，并按 [maxDecodePx] 降采样。
 */
@Composable
internal fun StickerAsyncImage(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    maxDecodePx: Int = 360,
) {
    val context = LocalContext.current
    val resolvedUrl = remember(url) { Endpoints.abs(url) }
    val mayAnimate = remember(resolvedUrl) {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ANIMATABLE_EXT.containsMatchIn(resolvedUrl)
    }
    var animatedDrawable by remember(resolvedUrl) { mutableStateOf<Drawable?>(null) }
    // 动图解码未完成前不挂 AsyncImage：否则同一张动图会被我们自己与 Coil 各拉一遍
    var decodeSettled by remember(resolvedUrl) { mutableStateOf(!mayAnimate) }

    LaunchedEffect(resolvedUrl, mayAnimate, maxDecodePx) {
        if (!mayAnimate || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            decodeSettled = true
            return@LaunchedEffect
        }
        val app = context.applicationContext as? LsbApp
        if (app == null) {
            decodeSettled = true
            return@LaunchedEffect
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = app.client.fetchBytes(resolvedUrl)
                if (!looksAnimatable(bytes)) return@runCatching null
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                    // 静态 WebP 等非动图：不解码成大图，直接退回 AsyncImage 那条路
                    if (!info.isAnimated) throw NotAnimatedImage
                    val longest = max(info.size.width, info.size.height)
                    if (longest > maxDecodePx) {
                        val scale = maxDecodePx.toFloat() / longest
                        decoder.setTargetSize(
                            max(1, (info.size.width * scale).roundToInt()),
                            max(1, (info.size.height * scale).roundToInt()),
                        )
                    }
                }
            }.getOrNull() as? AnimatedImageDrawable
        }
        if (decoded != null) animatedDrawable = decoded
        decodeSettled = true
    }

    val drawable = animatedDrawable
    if (drawable != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        DisposableEffect(drawable) {
            (drawable as? AnimatedImageDrawable)?.start()
            onDispose { (drawable as? AnimatedImageDrawable)?.stop() }
        }
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                ImageView(ctx).apply {
                    adjustViewBounds = true
                    this.scaleType = contentScale.toImageViewScaleType()
                    this.contentDescription = contentDescription
                    setImageDrawable(drawable)
                }
            },
            update = { view ->
                if (view.drawable !== drawable) view.setImageDrawable(drawable)
                view.scaleType = contentScale.toImageViewScaleType()
                view.contentDescription = contentDescription
            },
            onRelease = { view -> view.setImageDrawable(null) },
        )
    } else if (!decodeSettled) {
        // 动图解码中：留白等结果，避免与 AsyncImage 并发双拉
        Box(modifier)
    } else {
        AsyncImage(
            model = ImageRequest.Builder(context).data(resolvedUrl).crossfade(false).build(),
            contentDescription = contentDescription,
            contentScale = contentScale,
            modifier = modifier,
        )
    }
}

private fun ContentScale.toImageViewScaleType(): ImageView.ScaleType = when (this) {
    ContentScale.Crop -> ImageView.ScaleType.CENTER_CROP
    ContentScale.FillBounds -> ImageView.ScaleType.FIT_XY
    else -> ImageView.ScaleType.FIT_CENTER
}
