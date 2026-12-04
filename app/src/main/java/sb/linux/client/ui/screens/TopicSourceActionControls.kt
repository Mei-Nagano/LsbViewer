package sb.linux.client.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import sb.linux.client.domain.account.*
import sb.linux.client.domain.topic.*
import sb.linux.client.ui.feature.topic.TopicInteractionViewModel
import sb.linux.client.ui.session.Session

internal data class TopicSourceActionContext(val page: TopicPageData, val session: Session,
    val interactions: TopicInteractionViewModel, val onRefresh: () -> Unit,
    val onOpenSource: (String) -> Unit = {})
internal val LocalTopicSourceActions = staticCompositionLocalOf<TopicSourceActionContext?> { null }

/** 只有服务端下发的可操作表单才显示置顶／认可；不以本地称号名推算权限。 */
@Composable
internal fun TopicPostSourceActions(post: PostEntry) {
    val context = LocalTopicSourceActions.current ?: return
    if (!context.session.account.loginState.loggedIn || post.sourceActions.none { it.buttons.any { button -> button.enabled } }) return
    TopicActionForms(post.sourceActions, context)
}

@Composable
private fun TopicActionForms(forms: List<AccountForm>, context: TopicSourceActionContext) {
    val owner = context.session.accountIdentityVersion
    var busy by remember(forms, owner) { mutableStateOf(false) }
    CompositionLocalProvider(LocalAccountVerificationGateway provides context.session.accountVerificationGateway) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            forms.forEach { form -> NativeAccountForm(form, context.session.accountManagementRepository,
                !busy, onDirty = {}, onSubmit = { submitted, fields ->
                    if (!busy && context.session.accountIdentityVersion == owner) {
                        busy = true
                        context.interactions.submitSourceAction(context.page, submitted, fields) { result ->
                            if (context.session.accountIdentityVersion == owner) {
                                busy = false
                                result.onSuccess { value ->
                                    context.session.showToast(value.message)
                                    if (value.succeeded) { context.session.refreshSession(); context.onRefresh() }
                                }.onFailure { context.session.showToast(it.message ?: "操作失败") }
                            }
                        }
                    }
                }, embedded = true, compact = form.fields.isEmpty()) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TopicFooterSourceActions(page: TopicPageData, session: Session, interactions: TopicInteractionViewModel,
    onRefresh: () -> Unit) {
    val loggedIn = session.account.loginState.loggedIn
    if ((page.footerPanels.isEmpty() && page.footerActions.isEmpty()) || !loggedIn) return
    val owner = session.accountIdentityVersion
    var openInlineId by remember(page, owner) { mutableStateOf<String?>(null) }
    var openPanelUrl by remember(page, owner) { mutableStateOf<String?>(null) }
    var panel by remember(page, owner) { mutableStateOf<AccountManagementPage?>(null) }
    var loading by remember(page, owner) { mutableStateOf(false) }
    var error by remember(page, owner) { mutableStateOf<String?>(null) }
    val actionContext = TopicSourceActionContext(page, session, interactions, onRefresh)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 与源站 topic_footer_actions 一致：全部操作默认折叠成一排紧凑按钮，点击哪项才展开哪项。
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            page.footerActions.forEach { action ->
                val selected = openInlineId == action.id
                FooterActionToggleButton(label = action.label, selected = selected, enabled = !loading) {
                    openPanelUrl = null; panel = null; error = null
                    openInlineId = if (selected) null else action.id
                }
            }
            page.footerPanels.forEach { link ->
                val selected = openPanelUrl == link.url
                FooterActionToggleButton(label = link.label, selected = selected, enabled = !loading) {
                    openInlineId = null
                    if (selected && error == null) {
                        openPanelUrl = null; panel = null
                    } else {
                        openPanelUrl = link.url; panel = null; error = null; loading = true
                        interactions.loadSourcePanel(page, link.url) { result ->
                            if (session.accountIdentityVersion == owner) {
                                loading = false
                                result.onSuccess { panel = it }.onFailure { error = it.message ?: "读取操作失败" }
                            }
                        }
                    }
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        val openInline = page.footerActions.firstOrNull { it.id == openInlineId }
        if (openInline != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (openInline.notice.isNotBlank()) {
                        Text(openInline.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TopicActionForms(openInline.forms, actionContext)
                }
            }
        }
        panel?.let { value ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    value.nodes.filterIsInstance<AccountNode.Text>().forEach {
                        Text(it.value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TopicActionForms(value.nodes.filterIsInstance<AccountNode.Form>().map { it.value }, actionContext)
                }
            }
        }
    }
}

@Composable
private fun FooterActionToggleButton(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    if (selected) {
        FilledTonalButton(shape = RoundedCornerShape(12.dp), enabled = enabled, onClick = onClick) { Text(label) }
    } else {
        OutlinedButton(shape = RoundedCornerShape(12.dp), enabled = enabled, onClick = onClick) { Text(label) }
    }
}
