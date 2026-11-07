package com.easysavevideo.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Test-only lookup of a string resource's text in one locale folder, by its generated id. */
internal object ResourceTextFixture {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val cache = mutableMapOf<String, Map<String, String>>()
    private fun strings(folder: String) = cache.getOrPut(folder) {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        File(res, folder).listFiles { f -> f.extension == "xml" }.orEmpty().flatMap { file ->
            val nodes = factory.newDocumentBuilder().parse(file).getElementsByTagName("string")
            (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent }
        }.toMap()
    }
    fun name(id: Int): String = R.string::class.java.fields.first { it.getInt(null) == id }.name
    fun text(id: Int, folder: String = "values-zh-rCN"): String = strings(folder).getValue(name(id))
}
