package sb.linux.client.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import sb.linux.client.common.error.LsbException
import sb.linux.client.common.network.Endpoints
import sb.linux.client.domain.topic.*
import java.net.URI
import java.net.URISyntaxException

internal class InviteRelayService(private val client: LsbClient) : InviteRelayRepository {

    override suspend fun loadView(url: String): InviteRelayViewData {
        val target = internalUrl(url)
        val json = try {
            client.getAjaxJsonForRepository(target)
        } catch (error: LsbException) {
            if (error.message == "AUTH_REQUIRED") throw LsbException("请先登录论坛，再参与邀请码接力")
            throw error
        }
        val ok = json.optBoolean("ok") || json.optInt("ok") == 1
        if (!ok) {
            throw LsbException(json.optString("message").ifBlank { "操作失败，请重试" })
        }
        val title = json.optString("title").trim().ifBlank { "邀请码接力" }
        val html = json.optString("html")
        return InviteRelayHtmlParser.parseViewHtml(target, title, html)
    }

    override suspend fun submitForm(
        actionUrl: String,
        fields: List<Pair<String, String>>,
        files: List<InviteRelayFileUpload>,
    ): InviteRelaySubmitResult = withContext(Dispatchers.IO) {
        val target = internalUrl(actionUrl)
        var csrfToken = fields.firstOrNull { it.first == "_csrf" }?.second?.trim().orEmpty()
        var refreshCsrf = csrfToken.isBlank()
        repeat(3) {
            if (refreshCsrf) {
                // 会话恢复/登录后旧令牌会失效，重建请求前先拿新令牌
                csrfToken = client.csrf(forceRefresh = csrfToken.isNotBlank())
                refreshCsrf = false
            }
            val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            fields.filterNot { it.first == "_csrf" }.forEach { (k, v) -> bodyBuilder.addFormDataPart(k, v) }
            bodyBuilder.addFormDataPart("_csrf", csrfToken)
            files.forEach { upload ->
                val media = upload.mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
                bodyBuilder.addFormDataPart(upload.fieldName, upload.fileName, upload.bytes.toRequestBody(media))
            }
            val req = Request.Builder()
                .url(target)
                .header("User-Agent", LsbClient.UA)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept", "application/json")
                .post(bodyBuilder.build())
                .build()

            client.http.newCall(req).execute().use { r ->
                val responseCode = r.code
                val text = r.body?.string() ?: ""
                if (r.request.url.encodedPath == "/login" || responseCode == 401) {
                    val msg = runCatching { JSONObject(text).optString("message") }.getOrNull().orEmpty()
                    throw LsbException(msg.ifBlank { "请先登录论坛，再参与邀请码接力" })
                }
                val json = runCatching { JSONObject(text.trim()) }.getOrNull()
                // 盾页/人机验证拦截（含 403/503 非 JSON 响应）：恢复访问后用新令牌重建请求重试
                if (ChallengePagePolicy.isChallenge(text) || (json == null && (responseCode == 403 || responseCode == 503))) {
                    if (!client.recoverAccess(r.request.url.toString(), text)) {
                        throw LsbException("已取消人机验证")
                    }
                    refreshCsrf = true
                    return@use
                }
                if (json == null) throw LsbException("提交失败，请重试")
                val ok = responseCode in 200..299 && (json.optBoolean("ok") || json.optInt("ok") == 1)
                if (!ok) {
                    val message = json.optString("message").trim()
                    if (isCsrfRejected(message)) {
                        refreshCsrf = true
                        return@use
                    }
                    throw LsbException(message.ifBlank { "操作失败，请重试" })
                }
                val topicId = json.optLong("topic_id", 0L)
                val panelHtml = json.optString("panel_html")
                val relativeViewUrl = json.optString("view_url").trim()
                // 源站偶尔给出不带前导 / 的路径（如 invite_relay/view/5），按站内根路径补全
                val viewUrl = if (relativeViewUrl.isBlank()) target
                else Endpoints.abs(
                    if (relativeViewUrl.startsWith("/") || "://" in relativeViewUrl) relativeViewUrl
                    else "/$relativeViewUrl",
                )
                val notice = json.optString("notice").trim()
                    .ifBlank { json.optString("tip").trim() }
                    .ifBlank { "已保存" }
                return@withContext InviteRelaySubmitResult(
                    topicId = topicId,
                    viewUrl = viewUrl,
                    notice = notice,
                    updatedPanel = InviteRelayHtmlParser.parsePanelHtml(panelHtml, topicId),
                )
            }
        }
        throw LsbException("提交失败，请重试")
    }

    /** 源站只会在令牌/会话失效时给出这类提示，需要换新令牌重试。 */
    private fun isCsrfRejected(message: String): Boolean {
        if (message.isBlank()) return false
        return message.contains("csrf", ignoreCase = true) ||
            message.contains("令牌") ||
            message.contains("表单已过期") ||
            message.contains("会话已过期")
    }

    private fun internalUrl(url: String): String {
        val resolved = Endpoints.abs(url)
        val uri = try {
            URI(resolved)
        } catch (_: URISyntaxException) {
            throw LsbException("请求地址无效")
        }
        if (uri.scheme != "https" || !Endpoints.isForumHost(uri.host) || uri.rawUserInfo != null) {
            throw LsbException("请求地址无效")
        }
        return resolved
    }
}
