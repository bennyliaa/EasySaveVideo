package com.easysavevideo.app.save

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class TaskPaginationAndCleanupTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile

    @Test fun paginateTaskListSlicesBoundsAndClampsAfterDeletion() {
        val empty = paginateTaskList(emptyList<Int>(), requestedPage = 3)
        assertEquals(0, empty.pageIndex)
        assertEquals(0, empty.totalPages)
        assertTrue(empty.items.isEmpty())

        val tasks = (1..25).toList()
        val page0 = paginateTaskList(tasks, requestedPage = 0, pageSize = 10)
        assertEquals(0, page0.pageIndex)
        assertEquals(3, page0.totalPages)
        assertEquals((1..10).toList(), page0.items)

        val page2 = paginateTaskList(tasks, requestedPage = 2, pageSize = 10)
        assertEquals(2, page2.pageIndex)
        assertEquals(3, page2.totalPages)
        assertEquals((21..25).toList(), page2.items)

        // Clamps down cleanly when deletions shrink total page count below current page.
        val afterDelete = paginateTaskList((1..15).toList(), requestedPage = 5, pageSize = 10)
        assertEquals(1, afterDelete.pageIndex)
        assertEquals(2, afterDelete.totalPages)
        assertEquals((11..15).toList(), afterDelete.items)
    }

    @Test fun taskTopBarRemovedButtonsAndPairedPagingStringsExist() {
        val screen = File(appRoot, "src/main/kotlin/com/easysavevideo/app/save/SaveTaskScreen.kt").readText()
        assertFalse(Regex("""R\.string\.flow_savetaskscreen_2\b""").containsMatchIn(screen))
        assertFalse(Regex("""R\.string\.ordinary_destination_history_title\b""").containsMatchIn(screen))
        assertTrue(screen.contains("item(key = \"esv:task-paging\")"))
        assertTrue(screen.contains("R.string.task_v3_page_summary"))
        assertTrue(screen.contains("R.string.task_v3_page_prev"))
        assertTrue(screen.contains("R.string.task_v3_page_next"))

        fun xml(locale: String): Map<String, String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File(appRoot, "src/main/res/$locale/tasks_v3.xml"))
            val nodes = doc.getElementsByTagName("string")
            return (0 until nodes.length).associate { i ->
                val n = nodes.item(i)
                n.attributes.getNamedItem("name").nodeValue to n.textContent
            }
        }
        val en = xml("values")
        val zh = xml("values-zh-rCN")
        assertEquals(en.keys, zh.keys)
        for (key in listOf("task_v3_page_summary", "task_v3_page_prev", "task_v3_page_next")) {
            assertTrue(key, en.containsKey(key))
            assertTrue(key, zh.getValue(key).isNotBlank())
        }
    }
}
