package sb.linux.client.data

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import sb.linux.client.common.network.Endpoints
import sb.linux.client.domain.account.AccountForm
import sb.linux.client.domain.account.AccountNode
import sb.linux.client.domain.topic.TopicFooterAction

/**
 * 源站帖子底部操作区（topic_footer_actions 插件）：
 * `.topic-footer-actions-item` 带 data-panel-url 的按需请求面板，不带的由源站直接渲染表单；
 * 两者在源站都是默认折叠的 <details>，客户端同样保持折叠为横排按钮，点击后再展开。
 */
internal object TopicSourceActionsParser {
    private const val ITEM_SELECTOR = "[data-topic-footer-actions] .topic-footer-actions-item"
    private const val REPLY_DELETE_FORM_ID = "topic-management-reply-delete-form"
    // 这些能力已有独立原生界面，不在底部通用操作区重复暴露。
    private val NATIVE_HANDLED_ACTIONS = listOf(
        "topic_forum_move", "topic_collection", "topic_collections",
        "topic_essence_review", "resource_vote", "invite_relay",
    )

    fun panels(doc: Document): List<AccountNode.Link> =
        doc.select("$ITEM_SELECTOR[data-panel-url], [data-topic-footer-action][data-panel-url]")
            .mapNotNull { panel ->
                val actionKey = panel.attr("data-topic-footer-action").trim()
                val url = AccountManagementParser.resolve(Endpoints.BASE, panel.attr("data-panel-url"))
                if (url.isBlank() || isNativeHandled(actionKey, url)) return@mapNotNull null
                val label = panel.selectFirst("summary")?.text()?.trim().orEmpty()
                    .ifBlank { actionKey.ifBlank { "帖子操作" } }
                AccountNode.Link(label, url)
            }
            .distinctBy { it.url }

    fun inlineActions(doc: Document, base: String): List<TopicFooterAction> =
        doc.select("$ITEM_SELECTOR:not([data-panel-url])").mapIndexedNotNull { itemIndex, item ->
            val actionKey = item.attr("data-topic-footer-action").trim()
            if (isNativeHandled(actionKey, "")) return@mapIndexedNotNull null
            val parsedForms = forms(item, base, prefix = "footer:$itemIndex")
            if (parsedForms.isEmpty()) return@mapIndexedNotNull null
            val label = item.selectFirst("summary")?.text()?.trim().orEmpty()
                .ifBlank { parsedForms.firstOrNull()?.buttons?.firstOrNull()?.label.orEmpty() }
                .ifBlank { actionKey.ifBlank { "帖子操作" } }
            val notice = item.clone().apply { select("summary, form").remove() }
                .select("p").eachText().map(String::trim).filter(String::isNotBlank).joinToString("\n")
            TopicFooterAction(
                id = item.id().ifBlank { "footer-item:$itemIndex:$label" },
                label = label,
                notice = notice,
                forms = parsedForms,
            )
        }

    /** 面板内可独立提交的表单；删除回帖的表单要先选中回帖，不能当成独立操作。 */
    fun forms(container: Element, base: String, prefix: String = "panel"): List<AccountForm> =
        container.select("form[action]")
            .filter { form ->
                form.id() != REPLY_DELETE_FORM_ID &&
                    !isNativeHandled("", form.attr("action")) &&
                    form.selectFirst("button[type=submit],button:not([type]),input[type=submit]") != null
            }
            .mapIndexed { formIndex, form -> parseForm(form, base, "$prefix:$formIndex") }

    private fun isNativeHandled(actionKey: String, urlOrAction: String): Boolean =
        NATIVE_HANDLED_ACTIONS.any { key ->
            actionKey.equals(key, ignoreCase = true) || urlOrAction.contains(key, ignoreCase = true)
        }

    private fun parseForm(element: Element, base: String, scopePrefix: String): AccountForm {
        val copy = element.clone()
        val redPacket = copy.attr("action").contains("red_packet")
        if (redPacket) {
            // JS 按红包类型启用这些字段，保留条件关系而不漏掉可切换的输入。
            copy.select("[data-red-packet-type-field]").forEach { field ->
                field.removeAttr("hidden"); field.select("[disabled]").removeAttr("disabled")
            }
        }
        // 源站 JS 仅在 management_reason 为空时弹窗收集理由（2~200 字），这里改成可直接填写的必填字段。
        copy.select("input[name=management_reason]").forEach { input ->
            if (input.attr("value").isBlank()) {
                input.attr("type", "text")
                input.attr("required", "")
                input.attr("maxlength", "200")
                input.attr("aria-label", "操作理由")
                input.attr("placeholder", "至少 2 个字，将通知帖子作者")
            }
        }
        val parsed = AccountManagementParser.parseForm(copy, base)
        val scoped = if (element.id().isBlank()) parsed.copy(id = "$scopePrefix:${parsed.id}") else parsed
        if (!redPacket) return scoped
        return scoped.copy(fields = scoped.fields.map { field ->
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
