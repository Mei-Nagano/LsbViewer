package sb.linux.client.data

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import sb.linux.client.common.network.Endpoints
import sb.linux.client.domain.account.AccountForm
import sb.linux.client.domain.account.AccountNode

/**
 * 源站帖子底部操作区（topic_footer_actions 插件）：
 * `.topic-footer-actions-item` 带 data-panel-url 的按需请求面板，不带的由源站直接渲染表单。
 * 能做什么完全由服务端下发的表单决定。
 */
internal object TopicSourceActionsParser {
    private const val ITEM_SELECTOR = "[data-topic-footer-actions] .topic-footer-actions-item"
    private const val REPLY_DELETE_FORM_ID = "topic-management-reply-delete-form"

    fun panels(doc: Document): List<AccountNode.Link> =
        doc.select("$ITEM_SELECTOR[data-panel-url], [data-topic-footer-action][data-panel-url]")
            .mapNotNull { panel ->
                val url = AccountManagementParser.resolve(Endpoints.BASE, panel.attr("data-panel-url"))
                if (url.isBlank()) return@mapNotNull null
                val label = panel.selectFirst("summary")?.text()?.trim().orEmpty()
                    .ifBlank { panel.attr("data-topic-footer-action").trim().ifBlank { "帖子操作" } }
                AccountNode.Link(label, url)
            }
            .distinctBy { it.url }

    fun inlineForms(doc: Document, base: String): List<AccountForm> =
        doc.select("$ITEM_SELECTOR:not([data-panel-url])").flatMap { forms(it, base) }

    /** 面板内可独立提交的表单；删除回帖的表单要先选中回帖，不能当成独立操作。 */
    fun forms(container: Element, base: String): List<AccountForm> =
        container.select("form[action]")
            .filter { form ->
                form.id() != REPLY_DELETE_FORM_ID &&
                    form.selectFirst("button[type=submit],button:not([type]),input[type=submit]") != null
            }
            .map { parseForm(it, base) }

    private fun parseForm(element: Element, base: String): AccountForm {
        val copy = element.clone()
        val redPacket = copy.attr("action").contains("red_packet")
        if (redPacket) {
            // JS 按红包类型启用这些字段，保留条件关系而不漏掉可切换的输入。
            copy.select("[data-red-packet-type-field]").forEach { field ->
                field.removeAttr("hidden"); field.select("[disabled]").removeAttr("disabled")
            }
        }
        // 源站用弹窗收集操作理由（至少 2 个字，最多 200），这里改成可直接填写的必填字段。
        copy.select("input[name=management_reason]").forEach { input ->
            input.attr("type", "text")
            input.attr("required", "")
            input.attr("maxlength", "200")
            input.attr("aria-label", "操作理由")
            input.attr("placeholder", "至少 2 个字，将通知帖子作者")
        }
        val parsed = AccountManagementParser.parseForm(copy, base)
        if (!redPacket) return parsed
        return parsed.copy(fields = parsed.fields.map { field ->
            when (field.name) {
                "red_packet_approval_condition", "red_packet_settlement_days" ->
                    field.copy(showWhenName = "red_packet_type", showWhenValue = "discussion")
                "red_packet_fixed_amount" ->
                    field.copy(showWhenName = "red_packet_type", showWhenValue = "random", showWhenDifferent = true)
                "red_packet_total_amount" -> field.copy(showWhenName = "red_packet_type", showWhenValue = "random")
                else -> field
            }
        })
    }
}
