package com.easysavevideo.app.browser

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract test ensuring WebView / androidx.webkit have been completely removed from
 * production code, build files, dependency verification, and runtime admission,
 * while esv-gecko-bridge follows P2-DEC-01 (no page fetch/XHR hooking).
 */
class GeckoZeroWebViewContractTest {
    private val appRoot: File = listOf(File(".").canonicalFile, File("app").canonicalFile)
        .first { File(it, "src/main").isDirectory }
    private val repoRoot: File = appRoot.parentFile!!

    private fun stripCommentsPreservingStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var inString = false
        var stringDelimiter = '"'
        var inBlockComment = false
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            when {
                inBlockComment -> {
                    if (c == '*' && next == '/') {
                        inBlockComment = false
                        i += 2
                    } else {
                        if (c == '\n') out.append('\n')
                        i++
                    }
                }
                inString -> {
                    out.append(c)
                    if (c == '\\' && i + 1 < source.length) {
                        out.append(next)
                        i += 2
                    } else {
                        if (c == stringDelimiter) inString = false
                        i++
                    }
                }
                c == '/' && next == '/' -> {
                    while (i < source.length && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    inBlockComment = true
                    i += 2
                }
                c == '"' || c == '\'' -> {
                    inString = true
                    stringDelimiter = c
                    out.append(c)
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    @Test
    fun zeroWebViewOrWebkitApisOrDependenciesRemainInProduction() {
        val codeRoots = buildList {
            add(File(appRoot, "src/main"))
            File(repoRoot, "modules").listFiles()?.forEach { mod ->
                val mainDir = File(mod, "src/main")
                if (mainDir.isDirectory) add(mainDir)
            }
        }
        val forbiddenCodeTokens = listOf(
            "android.webkit",
            "androidx.webkit",
            "WebViewCompat",
            "CookieManager.getInstance",
            "WebSettingsCompat",
            "WebViewClient",
            "WebChromeClient",
            "shouldInterceptRequest",
            "shouldOverrideUrlLoading",
            "evaluateJavascript",
        )
        for (root in codeRoots) {
            root.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    val code = stripCommentsPreservingStrings(file.readText()).replace("firewebkit.com", "")
                    for (token in forbiddenCodeTokens) {
                        assertFalse(
                            "Forbidden WebView token '$token' in ${file.relativeTo(repoRoot)}",
                            code.contains(token),
                        )
                    }
                }
        }

        val buildFiles = listOf(
            File(appRoot, "build.gradle.kts"),
            File(repoRoot, "settings.gradle.kts"),
            File(repoRoot, "third_party/admitted-runtime.tsv"),
            File(repoRoot, "gradle/verification-metadata.xml"),
        )
        for (file in buildFiles) {
            val content = file.readText()
            assertFalse("androidx.webkit remained in ${file.name}", content.contains("androidx.webkit"))
            assertFalse("webkit-maven remained in ${file.name}", content.contains("webkit-maven"))
            assertFalse("vendor/webkit-maven directory should be deleted", File(repoRoot, "vendor/webkit-maven").exists())
        }
        assertTrue(File(appRoot, "build.gradle.kts").readText().contains("org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159"))
        assertTrue(File(appRoot, "build.gradle.kts").readText().contains("abiFilters += \"arm64-v8a\""))
    }

    @Test
    fun builtInGeckoExtensionAssetsExistAndNeverHookPageFetchOrXhr() {
        val extDir = File(appRoot, "src/main/assets/esv-gecko-bridge")
        val manifest = File(extDir, "manifest.json").readText()
        val background = File(extDir, "background.js").readText()
        val content = File(extDir, "content.js").readText()

        assertTrue(manifest.contains("esv-gecko-bridge@easysavevideo.local"))
        assertTrue(manifest.contains("\"incognito\": \"spanning\""))
        assertTrue(manifest.contains("\"webRequest\""))
        assertTrue(manifest.contains("\"webRequestBlocking\""))
        assertTrue(manifest.contains("\"nativeMessaging\""))
        assertTrue(manifest.contains("\"nativeMessagingFromContent\""))

        // P2-DEC-01: passive webRequest only; zero monkey-patching of window.fetch / XMLHttpRequest / WebView JS bridge.
        for (js in listOf(background, content)) {
            assertFalse(js.contains("window.fetch"))
            assertFalse(js.contains("globalThis.fetch"))
            assertFalse(js.contains("XMLHttpRequest.prototype"))
            assertFalse(js.contains("addJavascriptInterface"))
            assertFalse(js.contains("eval("))
        }
        assertTrue(background.contains("browser.webRequest.onBeforeSendHeaders.addListener"))
        assertTrue(background.contains("browser.webRequest.onHeadersReceived.addListener"))
    }
}
