package sb.linux.client.data

import java.util.concurrent.ConcurrentHashMap
import sb.linux.client.domain.community.HomeSessionObservation

import sb.linux.client.domain.community.HomeBrowseRepository
import sb.linux.client.domain.community.HomePage
import sb.linux.client.domain.community.FollowingView

internal class HomePageService(
    private val client: LsbClient,
    private val currentSessionVersion: () -> Long,
    private val observeSession: (HomeSessionObservation, Long) -> Unit,
    private val updateUnread: (Int) -> Unit,
) : HomeBrowseRepository {
    // 优选页只接受 before 游标翻页（?p= 会被源站忽略），按页码记住上一页给出的游标。
    private val rankingCursors = ConcurrentHashMap<Int, String>()

    override suspend fun load(sort: String, page: Int): HomePage {
        val path = if (sort == RANKING_SORT) {
            if (page <= 1) "/resource_vote_ranking"
            else {
                val cursor = rankingCursors[page] ?: error("优选翻页游标已过期，请刷新列表")
                "/resource_vote_ranking?before=$cursor"
            }
        } else buildPath(sort, page)
        return loadPath(path, sort, page)
    }

    override suspend fun loadFollowing(view: FollowingView, page: Int, userId: Long): HomePage {
        check(userId > 0) { "登录后查看我的关注" }
        return loadPath(
            "/index.php?sort=following&follow_view=${view.sourceValue}&follow_uid=$userId&p=$page",
            "following", page, followingView = view,
        )
    }

    private suspend fun loadPath(
        path: String,
        sort: String,
        requestedPage: Int,
        followingView: FollowingView? = null,
    ): HomePage {
        val responseVersion = currentSessionVersion()
        val response = client.get(path)
        observeSession(observeHomeSession(response.html, response.code), responseVersion)
        val document = SourceHtmlSupport.sourceDocument(response.html)
        if (followingView != null) {
            check(response.code in 200..299 && !response.url.contains("/login")) { "登录已失效，请重新登录" }
            check(document.selectFirst(".user-follow-subtabs") != null) { "未解析到关注分类，请重新加载" }
        }
        val (topics, sourcePagination) = TopicListParser.parseTopicList(response.html)
        // 优选没有页码，只有「下一页」带 before 游标的链接：把游标接到下一页，总页数按已知的下一页推算。
        val pagination = if (sort == RANKING_SORT) {
            if (requestedPage <= 1) rankingCursors.clear()
            val nextLink = document.select(".pagination-bar a[href*=before]")
                .let { links -> links.firstOrNull { it.text().contains("下一页") } ?: links.lastOrNull() }
            val next = Regex("[?&]before=([^&\"']+)").find(nextLink?.attr("href").orEmpty())
                ?.groupValues?.get(1)
                ?.takeIf { it != rankingCursors[requestedPage] }
            if (next != null) rankingCursors[requestedPage + 1] = next else rankingCursors.remove(requestedPage + 1)
            requestedPage to if (next != null) requestedPage + 1 else requestedPage
        } else sourcePagination
        if (currentSessionVersion() == responseVersion) updateUnread(NotificationHtmlParser.parseNotifyBadgeCount(response.html))
        val sidebar = runCatching { HomeSidebarHtmlParser.parseHomeSidebar(response.html) }.getOrNull()
        return HomePage(
            topics, pagination.first, pagination.second, sidebar,
            followingUsers = if (followingView != null && followingView != FollowingView.TOPICS)
                HomeFollowingParser.parseUsers(document) else emptyList(),
            emptyText = document.selectFirst(".main-panel .post-list > .empty-state")?.text().orEmpty(),
        )
    }

    private fun buildPath(sort: String, page: Int): String = when {
        sort == "hot" -> "/hot_discussions?p=$page"
        sort == "footprint" -> "/unread_topic_notice_footprint?p=$page"
        sort == "essence" -> "/topic_essence_review_list?p=$page"
        sort == "featured" && page <= 1 -> "/topic_featured"
        sort == "featured" -> "/topic_featured?p=$page"
        page <= 1 -> "/index.php?sort=$sort"
        else -> "/index.php?sort=$sort&p=$page"
    }

    private companion object {
        const val RANKING_SORT = "ranking"
    }
}
