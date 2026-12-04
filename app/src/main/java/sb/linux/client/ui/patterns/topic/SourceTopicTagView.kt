package sb.linux.client.ui.patterns.topic

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import sb.linux.client.domain.topic.SourceTopicTag
import sb.linux.client.domain.topic.TitleBadge
import sb.linux.client.ui.theme.LocalDarkTheme
import sb.linux.client.ui.theme.sourceTitleColor
import sb.linux.client.ui.theme.sourceTitleSurface

/** plugins.css 的标签语义与日夜变量；不把源站状态重新染成应用主题色。 */
@Composable
internal fun SourceTopicTagView(tag: SourceTopicTag, modifier: Modifier = Modifier,
    textStyle: TextStyle = MaterialTheme.typography.labelSmall) {
    val classes = tag.classes.split(' ').toSet()
    val dark = LocalDarkTheme.current
    val role = when {
        "is-ended" in classes || "finished" in classes -> "text-muted"
        "drawn" in classes -> "success"
        "rejected" in classes || ("red-packet-title-status" in classes && "is-random" !in classes) -> "danger"
        "pending" in classes && "community-lottery-title-status" in classes -> "brand"
        "pending" in classes || "is-random" in classes || "pinned" in classes || "hot-discussions-badge" in classes ||
            "topic-management-featured-badge" in classes || "community-lottery-title-status" in classes -> "warning"
        // 失活在源站是灰底弱化态，不跟着主题色报错。
        "topic-management-inactive-badge" in classes -> "text-muted"
        else -> "brand"
    }
    val backgroundRole = if (role == "text-muted") "line-soft" else "$role-soft"
    fun variable(name: String, fallback: Color) = sourceTitleColor(
        TitleBadge(name = "", sourceStyle = "--gacha-color:var(--$name)"), "color", fallback, dark)
    var foreground = variable(role, MaterialTheme.colorScheme.onSurfaceVariant)
    var background = variable(backgroundRole, MaterialTheme.colorScheme.surfaceContainerHigh)
    if (dark && role == "brand") { foreground = Color(0xFF586779); background = Color(0xFF1F2937) }
    if (dark && role == "text-muted") background = Color(0xFF1E2332)
    if ("community-lottery-title-status" in classes && "open" in classes) {
        foreground = Color.White; background = Color(0xFFDC2626)
    }
    if ("jubaopen-title-badge" in classes) {
        foreground = Color(0xFFF1F5F9); background = Color(0xFF7C3AED)
    }
    if ("resource_vote-rate" in classes) {
        foreground = when {
            "resource_vote-rate-high" in classes -> Color(0xFF15803D)
            "resource_vote-rate-low" in classes -> Color(0xFFDC2626)
            else -> Color(0xFFA16207)
        }
        background = foreground.copy(alpha = 0.12f)
    }
    val inline = tag.style.split(';').mapNotNull { item -> item.split(':', limit = 2)
        .takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
    fun inlineColor(name: String, fallback: Color) = inline[name]?.let { raw -> sourceTitleColor(
        TitleBadge(name = "", sourceStyle = "--gacha-color:$raw"), "color", fallback, dark) } ?: fallback
    foreground = inlineColor("color", foreground)
    background = inlineColor("background", inlineColor("background-color", background))
    // 半透明标签底色叠到源站面板色上，避免透出应用动态卡片色。
    if (background.alpha < 1f) background = background.compositeOver(sourceTitleSurface(dark))
    if ("virtual-card-list-price" in classes) {
        Text(tag.label, modifier, color = foreground, style = textStyle, fontWeight = FontWeight.SemiBold)
    } else Surface(modifier = modifier, shape = if ("hot-discussions-badge" in classes) RoundedCornerShape(6.dp) else CircleShape, color = background) {
        Text(tag.label, Modifier.padding(horizontal = 7.dp, vertical = 2.dp), color = foreground,
            style = textStyle, fontWeight = FontWeight.Bold)
    }
}
