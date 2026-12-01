package com.easysavevideo.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleQueryMatchFilterTest {
    @Test
    fun titleContainsQueryRejectsPartialCjkAndEmbeddedEnglishFalsePositives() {
        // Exact reproduction of phone mismatch for "罗智"
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("在小罗的雪地上，滑呀滑呀滑。", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("羅漢十三式气功 · 13 Luohan Style Qi Gong", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Wiwi 玩俄羅斯方塊 (2010)", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("王爺・佐羅編", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("罗翔老师的这段话值得拿出来再次回味", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery(null, "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("   ", "罗智"))

        assertTrue(QueryRelevanceMatcher.titleContainsQuery("[四川新闻]喜迎十九大·主播四川行（4） 罗智：追寻故乡的那一抹绿（下）", "罗智"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("暑假作业还没写完的张婉莹罗智莹小表妹", "罗智"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("当选中国工程院外籍院士 罗智泉：我在深圳找到了发挥力量的位置", "罗智"))

        // Short English query "cat": matches words & inflections, rejects embedded substrings
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Cat", "cat"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Cute Cats Playing", "cat"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("catto", "cat"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("in chinese, panda literally means &quot;bear cat&quot;", "cat"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("cat_mimicking_wall_clock", "cat"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("用電鋼琴練琴之後，「觸鍵」跑掉了？", "cat"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Higher Education Documentary", "cat"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Summer Vacation Vlog", "cat"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Product Catalog 2026", "cat"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Catching Fish at Dawn", "cat"))

        // Multi-word queries require all segments in title
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("CBA两届三分王罗智加盟上海", "罗智 三分"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("罗智加盟上海男篮", "罗智 三分"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Pet owner playing with a cute cat", "cute cat"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Pet owner playing with a dog", "cute cat"))

        // Blank query passes idle browse
        assertTrue(QueryRelevanceMatcher.titleContainsQuery(null, ""))
    }

    @Test
    fun titleContainsQuerySupportsTraditionalSimplifiedMixedCjkAsciiQuotesTechnicalTokensAndPunctuationBoundaries() {
        // Traditional <-> Simplified bidirectional matching without false positives
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("貓咪愛聽什麼音樂？", "猫咪"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("可爱小猫咪合集", "貓咪"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("羅智先：物流扮要角", "罗智"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("在家做飯超簡單", "做饭"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("羅漢十三式气功", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Wiwi 玩俄羅斯方塊", "罗智"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("小猫钓鱼动画", "猫咪"))

        // Mixed CJK + ASCII without spaces
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Python 教程：从零入门到实战", "Python教程"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Python 编程快速入门", "Python教程"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("4K 風景 航拍合集", "4K风景"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("14K金首饰风景展示", "4K风景"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("NBA 籃球十佳球", "NBA篮球"))

        // Technical symbols C++ / C# and short ASCII AI
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("零基础学习C++教程", "C++教程"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("[C++] 现代指针详解", "C++"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("C语言程序设计入门", "C++"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("abc++ test", "C++"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("C# 桌面开发入门", "C#"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("music#1 clip", "C#"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("用AI做视频全流程", "AI"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Daily Mountain Trail", "AI"))

        // Quotes, hashtags, book-title brackets, inline separators, and hyphenated compound words
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Pet owner playing with a cute cat", "\"cute cat\""))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Cute Cat Stretching", "#cat"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("经典动画：猫·和·老鼠", "《猫和老鼠》"))
        assertTrue(QueryRelevanceMatcher.titleContainsQuery("Spider-Man: No Way Home", "spiderman"))

        // Punctuation-only non-blank queries fail cleanly instead of matching punctuation in random titles
        assertFalse(QueryRelevanceMatcher.hasSearchableTerm("???"))
        assertFalse(QueryRelevanceMatcher.hasSearchableTerm("   "))
        assertTrue(QueryRelevanceMatcher.hasSearchableTerm("C++"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("什么？？？真的吗？", "???"))
        assertFalse(QueryRelevanceMatcher.titleContainsQuery("Amazing!!! Must Watch!", "!!!"))
    }

    @Test
    fun coordinatorWithRequireTitleMatchQueryDropsMismatchedTitlesAndScrubsRestoredCheckpoints() {
        val store = InMemoryDiscoveryStore()
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val provider = StubProvider(ProviderDescriptor("bing-videos", "v1", progressScope = ProviderProgressScope.SESSION))

        fun normResult(url: String, title: String): VideoSearchResult =
            ResultNormalizer.normalize(RawVideoResult(url, true, title = title), "bing-videos")!!

        // Pre-populate a stale checkpoint containing non-matching titles alongside 1 valid title
        val staleBad = normResult("https://pon.tv/videos/watch/1", "在小罗的雪地上，滑呀滑呀滑。")
        val staleGood = normResult("https://news.cctv.com/2017/09/24/VIDE1.shtml", "罗智：追寻故乡的那一抹绿")
        val oldStamp = SessionStamp("s-title", 1)
        store.transaction {
            putCheckpoint(
                DiscoveryCheckpoint(
                    stamp = oldStamp,
                    profile = SearchProfile("local", "罗智"),
                    pool = PoolState(
                        entries = listOf(PoolEntry(staleBad, 100L, 0L), PoolEntry(staleGood, 101L, 1L)),
                        pages = listOf(PageSnapshot(oldStamp, 0L, 0, listOf(staleBad.resultId, staleGood.resultId), 2)),
                        viewRevision = 0L,
                        nextOrder = 2L,
                    ),
                ),
            )
        }

        val limits = DiscoveryLimits(pageSize = 2, poolCapacity = 50)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(provider)),
            runtime = runtime,
            durableStore = store,
            timer = timer,
            clock = clock,
            limits = limits,
            progressivePageFill = true,
            requireTitleMatchQuery = true,
        )
        try {
            coordinator.setVisibility(true, true)
            assertTrue(coordinator.restore("s-title"))
            // Stale non-matching item scrubbed immediately on restore -> only 1 item (< pageSize 2), so Batch 1 launched!
            assertEquals(1, runtime.calls.size)

            // Batch 1 returns only mismatched titles -> dropped -> automatically launches Batch 2!
            runtime.calls[0].let { call ->
                call.delivered = true
                call.callback(
                    ProviderOutcome.Success(
                        ValidatedProviderPage(
                            results = listOf(
                                normResult("https://wiwi.video/w/1", "Wiwi 玩俄羅斯方塊 (2010)"),
                                normResult("https://810video.com/w/2", "王爺・佐羅編"),
                            ),
                            nextCursor = "ms:1:1",
                            cursorExpiresAtEpochMillis = null,
                            exhausted = false,
                        ),
                    ),
                )
            }
            assertEquals(2, runtime.calls.size)

            // Batch 2 returns genuine title-matched items -> Page 0 reaches pageSize=2 and stops!
            runtime.calls[1].let { call ->
                call.delivered = true
                call.callback(
                    ProviderOutcome.Success(
                        ValidatedProviderPage(
                            results = listOf(
                                normResult("https://www.sznews.com/v/2", "罗智泉院士深圳专访"),
                                normResult("https://xbeibeix.com/v/3", "张婉莹罗智莹合集"),
                            ),
                            nextCursor = null,
                            cursorExpiresAtEpochMillis = null,
                            exhausted = true,
                        ),
                    ),
                )
            }

            val page0 = coordinator.page(0)
            assertNotNull(page0)
            val results = coordinator.results(page0!!)
            assertEquals(2, results.size)
            assertTrue(results.all { QueryRelevanceMatcher.titleContainsQuery(it.title, "罗智") })
            assertTrue(results.none { it.canonicalPageUrl.contains("pon.tv") || it.canonicalPageUrl.contains("wiwi.video") })

            // Punctuation-only query short-circuits immediately to EXHAUSTED without firing provider calls
            val callsBefore = runtime.calls.size
            coordinator.start("s-title", SearchProfile("p-punct", "???"))
            assertEquals(callsBefore, runtime.calls.size)
            assertEquals(DiscoveryState.EXHAUSTED, coordinator.status().state)
        } finally {
            coordinator.close()
        }
    }
}
