package com.easysavevideo.verification.local

import com.easysavevideo.discovery.SiteBlacklistPolicy
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale

data class ExtractedFriendLink(
    val rootUrl: String,
    val host: String,
    val anchorText: String? = null,
) {
    override fun toString(): String = "ExtractedFriendLink([redacted])"
}

/**
 * Extracts bounded external partner/friend-link homepages from HTML documents while strictly
 * excluding social/login/share portals, ICP/government filings, app stores, ad trackers, and
 * blacklisted domains.
 */
object SiteFriendLinkExtractor {
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9\\u4e00-\\u9fff]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val FRIEND_TEXT_MARKERS = listOf(
        "友情链接", "友链", "合作网站", "合作站点", "相关网站", "推荐网站", "合作伙伴", "友情站点", "推荐站点",
        "friendlink", "friend link", "friend links", "partner site", "partner sites", "partners",
        "blogroll", "friends", "links",
    )

    private val FRIEND_ATTR_TOKENS = setOf(
        "friend", "friends", "friendlink", "friendlinks", "flink", "flinks",
        "partner", "partners", "blogroll", "linklist",
    )

    private val FRIEND_REL_TOKENS = setOf("friend", "acquaintance", "colleague", "partner")

    private val EXCLUDED_EXACT_HOSTS = setOf(
        "beian.miit.gov.cn", "miit.gov.cn", "beian.gov.cn", "12377.cn",
        "facebook.com", "fb.com", "m.facebook.com", "l.facebook.com",
        "twitter.com", "x.com", "t.co", "mobile.twitter.com",
        "instagram.com", "linkedin.com", "pinterest.com", "reddit.com",
        "tiktok.com", "weibo.com", "t.cn", "qq.com", "connect.qq.com",
        "weixin.qq.com", "wechat.com", "t.me", "telegram.me", "telegram.org",
        "discord.gg", "discord.com", "vk.com", "ok.ru", "line.me",
        "github.com", "gitlab.com", "bitbucket.org",
        "play.google.com", "apps.apple.com", "itunes.apple.com",
        "appgallery.huawei.com", "f-droid.org", "apps.microsoft.com",
        "sj.qq.com", "wandoujia.com", "coolapk.com",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "googletagmanager.com", "taboola.com",
        "outbrain.com", "adnxs.com", "criteo.com", "moatads.com", "pubmatic.com",
        "cnzz.com", "51.la", "hm.baidu.com", "analytics.google.com",
        "w3.org", "schema.org", "creativecommons.org", "cloudflare.com",
        "wordpress.org", "wordpress.com", "typecho.org", "zblogcn.com", "discuz.net", "comsenz.com",
        "dedecms.com", "empirecms.net", "maccms.la", "maccms.pro", "applecms.cc", "seacms.net",
        "apache.org", "nginx.org", "php.net", "mysql.com", "jquery.com", "getbootstrap.com",
        "letsencrypt.org", "cpanel.net", "plesk.com",
    )

    private val EXCLUDED_HOST_SUFFIXES = listOf(
        ".gov.cn", ".miit.gov.cn", ".gov", ".edu", ".edu.cn", ".wordpress.org",
        ".doubleclick.net", ".googlesyndication.com",
        ".googleadservices.com", ".fbcdn.net", ".twimg.com",
    )

    private val AD_HOST_LABELS = setOf(
        "ad", "ads", "adserver", "adservice", "adsystem", "tracker", "analytics", "telemetry",
    )

    private val EXCLUDED_PATH_TOKENS = listOf(
        "/login", "/signin", "/sign-in", "/register", "/signup", "/oauth", "/auth/",
        "/share", "/sharer", "/intent/", "/privacy", "/terms", "/tos", "/dmca",
        "/cookie", "/cookies", "/contact", "/feedback", "/report", "/abuse",
        "/download-app", "/app-download",
    )

    private val EXCLUDED_ASSET_EXTENSIONS = setOf(
        ".apk", ".ipa", ".exe", ".dmg", ".msi", ".zip", ".rar", ".7z",
        ".pdf", ".doc", ".docx", ".jpg", ".jpeg", ".png", ".gif", ".webp",
        ".svg", ".ico", ".css", ".js", ".xml", ".json", ".txt",
    )

    private val EXCLUDED_ANCHOR_KEYWORDS = listOf(
        "icp备", "公网安备", "备案", "网警", "举报", "隐私", "条款", "协议", "免责声明",
        "联系我们", "关于我们", "广告合作", "下载app", "客户端下载", "安卓下载", "苹果下载",
        "privacy", "terms", "cookie policy", "dmca", "contact us", "login", "sign in",
        "register", "share on", "tweet", "follow us", "app store", "google play",
        "powered by", "wordpress", "theme by", "designed by", "sitemap", "网站地图",
    )

    private val HOME_INDEX_PATHS = setOf(
        "", "/", "/index", "/index.html", "/index.htm", "/index.php", "/index.jsp", "/home",
    )

    fun extract(
        html: String,
        basePageUrl: String,
        blockedDomains: Set<String> = emptySet(),
        maxLinks: Int = 8,
    ): List<ExtractedFriendLink> = extract(
        document = Jsoup.parse(html, basePageUrl),
        basePageUrl = basePageUrl,
        blockedDomains = blockedDomains,
        maxLinks = maxLinks,
    )

    fun extract(
        document: Document,
        basePageUrl: String,
        blockedDomains: Set<String> = emptySet(),
        maxLinks: Int = 8,
        explicitOnly: Boolean = false,
    ): List<ExtractedFriendLink> {
        if (maxLinks <= 0) return emptyList()
        val baseUri = safeHttpUri(basePageUrl) ?: return emptyList()
        val baseKey = originKey(baseUri) ?: return emptyList()

        val collected = linkedMapOf<String, ExtractedFriendLink>()

        // Tier 1: Explicit friend-link containers, heading sections, or XFN rel links.
        for (container in document.select("section, div, ul, ol, dl, nav, aside, footer, p, table").take(256)) {
            if (collected.size >= maxLinks) break
            if (!isExplicitFriendContainer(container)) continue
            val anchors = container.select("a[href]")
            if (anchors.size > 64) continue
            for (anchor in anchors) {
                if (collected.size >= maxLinks) break
                extractCandidate(anchor, baseUri, baseKey, blockedDomains, requireHomepageUrl = false)?.let { link ->
                    collected.putIfAbsent(link.host + "@" + originPortKey(link.rootUrl), link)
                }
            }
        }

        for (anchor in document.select("a[href][rel]").take(128)) {
            if (collected.size >= maxLinks) break
            val relTokens = anchor.attr("rel").trim().lowercase(Locale.ROOT).split(WHITESPACE_REGEX)
            if (relTokens.any { it in FRIEND_REL_TOKENS }) {
                extractCandidate(anchor, baseUri, baseKey, blockedDomains, requireHomepageUrl = false)?.let { link ->
                    collected.putIfAbsent(link.host + "@" + originPortKey(link.rootUrl), link)
                }
            }
        }

        if (explicitOnly) {
            return collected.values.take(maxLinks)
        }

        // Tier 2: Footer / aside / bottom bar external homepage links.
        val footerLike = document.select("footer, aside, [id*=footer], [class*=footer], [id*=flink], [class*=flink], [class*=bottom-links]")
        for (section in footerLike.take(32)) {
            if (collected.size >= maxLinks) break
            for (anchor in section.select("a[href]").take(64)) {
                if (collected.size >= maxLinks) break
                extractCandidate(anchor, baseUri, baseKey, blockedDomains, requireHomepageUrl = true)?.let { link ->
                    collected.putIfAbsent(link.host + "@" + originPortKey(link.rootUrl), link)
                }
            }
        }

        return collected.values.take(maxLinks)
    }

    private fun isExplicitFriendContainer(element: Element): Boolean {
        val attrSummary = buildString {
            append(element.id()).append(' ')
            append(element.className()).append(' ')
            append(element.attr("aria-label")).append(' ')
            append(element.attr("data-section")).append(' ')
            append(element.attr("data-module"))
        }.lowercase(Locale.ROOT)
        val tokens = attrSummary.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }
        if (tokens.any { it in FRIEND_ATTR_TOKENS }) return true
        if ("friendlink" in attrSummary || "friend-link" in attrSummary || "blogroll" in attrSummary) return true
        if (element.id().equals("links", ignoreCase = true) || element.className().trim().equals("links", ignoreCase = true)) {
            return true
        }

        val headingText = collectHeadingCue(element) ?: return false
        return matchesFriendMarker(headingText)
    }

    private fun collectHeadingCue(element: Element): String? {
        val childHeading = element.select("> h1, > h2, > h3, > h4, > h5, > h6, > dt, > th, > caption, > header, > .title, > .heading, > strong, > b, > label")
            .firstOrNull()?.text()
        if (!childHeading.isNullOrBlank() && childHeading.length <= 80) return childHeading

        val prev = element.previousElementSibling()
        if (prev != null && prev.tagName() in setOf("h1", "h2", "h3", "h4", "h5", "h6", "dt", "p", "div", "span", "strong")) {
            val prevText = prev.text().trim()
            if (prevText.isNotEmpty() && prevText.length <= 80) return prevText
        }

        val own = element.ownText().trim()
        if (own.isNotEmpty() && own.length <= 80) return own
        return null
    }

    private fun matchesFriendMarker(rawText: String): Boolean {
        val norm = rawText.trim().lowercase(Locale.ROOT).replace(WHITESPACE_REGEX, " ")
        if (norm.isEmpty() || norm.length > 80) return false
        for (marker in FRIEND_TEXT_MARKERS) {
            if (marker == "links" || marker == "friends") {
                val words = norm.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }
                if (marker in words) return true
            } else if (marker in norm) {
                return true
            }
        }
        return false
    }

    private fun extractCandidate(
        anchor: Element,
        baseUri: URI,
        baseOriginKey: String,
        blockedDomains: Set<String>,
        requireHomepageUrl: Boolean,
    ): ExtractedFriendLink? {
        val rawHref = anchor.attr("href").trim()
        if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.length > 2048) return null
        val lowerHref = rawHref.lowercase(Locale.ROOT)
        if (lowerHref.startsWith("javascript:") || lowerHref.startsWith("mailto:") ||
            lowerHref.startsWith("tel:") || lowerHref.startsWith("data:") || lowerHref.startsWith("blob:")) {
            return null
        }
        val relTokens = anchor.attr("rel").trim().lowercase(Locale.ROOT).split(WHITESPACE_REGEX)
        if ("sponsored" in relTokens) return null

        val resolved = try {
            baseUri.resolve(rawHref)
        } catch (_: Exception) {
            return null
        }
        val targetUri = safeHttpUri(resolved.toString().substringBefore('#')) ?: return null
        val targetOriginKey = originKey(targetUri) ?: return null
        if (targetOriginKey == baseOriginKey) return null

        val normalizedHost = SiteBlacklistPolicy.normalizeHost(targetUri.toString()) ?: return null
        if (SiteBlacklistPolicy.isBlocked(targetUri.toString(), blockedDomains) ||
            SiteBlacklistPolicy.isBlocked(normalizedHost, blockedDomains)) {
            return null
        }

        if (isExcludedHost(normalizedHost, targetUri.host.lowercase(Locale.ROOT))) return null

        val path = targetUri.rawPath.orEmpty().lowercase(Locale.ROOT)
        val rawQuery = targetUri.rawQuery.orEmpty().lowercase(Locale.ROOT)
        if (EXCLUDED_ASSET_EXTENSIONS.any { path.endsWith(it) }) return null
        if (EXCLUDED_PATH_TOKENS.any { it in path }) return null
        if ("share=" in rawQuery || "redirect_uri=" in rawQuery || "utm_source=" in rawQuery && "share" in rawQuery) return null

        val anchorText = anchor.text().trim().replace(WHITESPACE_REGEX, " ").take(80)
        val titleAttr = anchor.attr("title").trim().replace(WHITESPACE_REGEX, " ").take(80)
        val combinedText = "$anchorText $titleAttr".lowercase(Locale.ROOT)
        if (EXCLUDED_ANCHOR_KEYWORDS.any { it in combinedText }) return null

        if (requireHomepageUrl) {
            if (anchorText.isEmpty()) return null
            if (path !in HOME_INDEX_PATHS || targetUri.rawQuery != null) return null
        } else {
            val segments = path.split('/').filter { it.isNotEmpty() }
            if (segments.size > 2) return null
        }

        val cleanTargetUrl = buildCleanLandingUrl(targetUri) ?: return null
        return ExtractedFriendLink(
            rootUrl = cleanTargetUrl,
            host = normalizedHost,
            anchorText = anchorText.ifEmpty { titleAttr.ifEmpty { null } },
        )
    }

    private fun isExcludedHost(normalizedHost: String, rawHost: String): Boolean {
        for (candidate in listOf(normalizedHost, rawHost)) {
            if (candidate in EXCLUDED_EXACT_HOSTS) return true
            if (EXCLUDED_EXACT_HOSTS.any { candidate.endsWith(".$it") }) return true
            if (EXCLUDED_HOST_SUFFIXES.any { candidate.endsWith(it) }) return true
            val labels = candidate.split('.')
            if (labels.any { it in AD_HOST_LABELS }) return true
        }
        return false
    }

    private fun safeHttpUri(raw: String): URI? {
        if (raw.length > 4096 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.rawUserInfo != null || uri.host.isNullOrBlank()) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return uri
    }

    private fun originKey(uri: URI): String? {
        val host = SiteBlacklistPolicy.normalizeHost(uri.toString()) ?: return null
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            else -> 80
        }
        return "$host:$port"
    }

    private fun originPortKey(url: String): String = try {
        val uri = URI(url)
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        port.toString()
    } catch (_: Exception) {
        "0"
    }

    private fun buildCleanLandingUrl(uri: URI): String? {
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val host = uri.host.lowercase(Locale.ROOT)
        val portPart = when {
            uri.port <= 0 -> ""
            scheme == "https" && uri.port == 443 -> ""
            scheme == "http" && uri.port == 80 -> ""
            else -> ":${uri.port}"
        }
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return "$scheme://$host$portPart$path$query"
    }
}
