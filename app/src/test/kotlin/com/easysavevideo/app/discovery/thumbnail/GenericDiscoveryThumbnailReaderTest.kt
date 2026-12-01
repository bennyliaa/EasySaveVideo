package com.easysavevideo.app.discovery.thumbnail

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.zip.GZIPOutputStream
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class GenericDiscoveryThumbnailReaderTest {
    private fun source(name: String): String {
        val root = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }
        return File(root, "src/main/kotlin/com/easysavevideo/app/discovery/thumbnail/$name").readText()
    }

    @Test fun validatesArbitraryPublicHttpsUrlsAndRejectsUnsafeOrLocalTargets() {
        for (valid in listOf(
            "https://sepiasearch.org/lazy-static/previews/1234.jpg",
            "https://archive.org/services/img/BigBuckBunny_328",
            "https://cdn.peertube.example.net/thumbnails/thumb.webp?w=256",
        )) {
            assertEquals(valid, GenericDiscoveryThumbnailReader.validatePublicHttpsUrl(valid))
        }
        for (invalid in listOf(
            null,
            "",
            "   ",
            "http://archive.org/services/img/test",
            "https://localhost/thumb.jpg",
            "https://myhost.local/thumb.jpg",
            "https://127.0.0.1/thumb.jpg",
            "https://192.168.1.2/thumb.jpg",
            "https://user:pass@archive.org/services/img/test",
            "https://archive.org:443/services/img/test",
            "https://archive.org/services/img/test#fragment",
            "https://archive.org",
            "https://archive.org/../secret.jpg",
            "https://archive.org/services/img/bad%2fpath.jpg",
            "https://archive.org/services/img/bad\\path.jpg",
            "https://archive.org/services/img/bad\n.jpg",
            "https://archive.org/services/img/\uD800.jpg",
            "https://Archive.org/services/img/test",
            "https://archive.org/" + "a".repeat(4090),
        )) {
            assertNull(invalid ?: "<null>", GenericDiscoveryThumbnailReader.validatePublicHttpsUrl(invalid))
        }
    }

    @Test fun anonymousClientRejectsCookiesRedirectsProxiesAndNonPublicDnsOrPeers() {
        var delegateCalls = 0
        val publicIp = InetAddress.getByAddress(byteArrayOf(91, -58, -82, -64))
        var answers: List<InetAddress> = listOf(publicIp)
        val client = anonymousPublicImageClient(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                delegateCalls++
                return answers
            }
        })
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
        assertSame(Proxy.NO_PROXY, client.proxy)
        assertNull(client.cache)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertTrue(client.interceptors.isEmpty())
        assertEquals(1, client.networkInterceptors.size)
        assertEquals(5_000, client.connectTimeoutMillis)
        assertEquals(8_000, client.readTimeoutMillis)
        assertEquals(8_000, client.callTimeoutMillis)
        assertNotSame(Dns.SYSTEM, client.dns)

        val call = client.newCall(Request.Builder().url("https://archive.org/services/img/test").build())
        assertSame(EventListener.NONE, client.eventListenerFactory.create(call))
        val url = "https://archive.org/services/img/test".toHttpUrl()
        client.cookieJar.saveFromResponse(url, listOf(
            Cookie.Builder().name("session").value("secret").hostOnlyDomain(url.host).path("/").build(),
        ))
        assertTrue(client.cookieJar.loadForRequest(url).isEmpty())

        assertEquals(listOf(publicIp), client.dns.lookup("archive.org"))
        assertEquals(1, delegateCalls)

        for (badHost in listOf("localhost", "127.0.0.1", "printer.local")) {
            assertThrows(UnknownHostException::class.java) { client.dns.lookup(badHost) }
        }
        assertEquals(1, delegateCalls)

        for (badAnswer in listOf(
            emptyList(),
            listOf(publicIp, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))),
            listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))),
            listOf(InetAddress.getByAddress(byteArrayOf(100, 64, 0, 1))),
            listOf(InetAddress.getByAddress(byteArrayOf(-87, -2, 169.toByte(), 254.toByte()))),
            listOf(InetAddress.getByAddress(byteArrayOf(-64, -88, 1, 1))),
            listOf(InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })),
            listOf(InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xfc.toByte(); this[15] = 1 })),
        )) {
            answers = badAnswer
            assertThrows(UnknownHostException::class.java) { client.dns.lookup("archive.org") }
        }
    }

    @Test fun responseReaderSupportsIdentityAndGzipWhileRejectingZipBombsWrongMimeRedirectsAndCancellation() {
        val sample = ByteArray(1024) { (it % 251).toByte() }
        val gzipped = gzip(sample)
        assertArrayEquals(
            sample,
            GenericThumbnailPolicy.readResponseBytes(
                status = 200,
                priorResponsePresent = false,
                requestUrlMatches = true,
                contentTypeHeader = "image/webp; charset=binary",
                contentEncodingHeaders = listOf("gzip"),
                contentLengthHeader = gzipped.size.toString(),
                bodyStream = ByteArrayInputStream(gzipped),
                cancelled = { false },
            ),
        )
        assertArrayEquals(
            sample,
            GenericThumbnailPolicy.readResponseBytes(
                status = 200,
                priorResponsePresent = false,
                requestUrlMatches = true,
                contentTypeHeader = "image/jpeg",
                contentEncodingHeaders = emptyList(),
                contentLengthHeader = sample.size.toString(),
                bodyStream = ByteArrayInputStream(sample),
                cancelled = { false },
            ),
        )

        // Zip bomb exceeding 1 MiB decompressed from a small compressed payload must fail.
        val bomb = gzip(ByteArray(CommonsThumbnailPolicy.MAX_ENCODED + 1))
        assertTrue(bomb.size < CommonsThumbnailPolicy.MAX_ENCODED)
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                status = 200,
                priorResponsePresent = false,
                requestUrlMatches = true,
                contentTypeHeader = "image/png",
                contentEncodingHeaders = listOf("gzip"),
                contentLengthHeader = bomb.size.toString(),
                bodyStream = ByteArrayInputStream(bomb),
                cancelled = { false },
            )
        }

        // Unsupported encodings, duplicate encoding headers, redirects, wrong MIME, and mismatched length fail.
        for (badEnc in listOf(listOf("br"), listOf("deflate"), listOf("identity, gzip"), listOf("gzip", "gzip"))) {
            assertThrows(IllegalStateException::class.java) {
                GenericThumbnailPolicy.readResponseBytes(
                    200, false, true, "image/jpeg", badEnc, null, ByteArrayInputStream(sample), { false },
                )
            }
        }
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                200, true, true, "image/jpeg", emptyList(), null, ByteArrayInputStream(sample), { false },
            )
        }
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                200, false, false, "image/jpeg", emptyList(), null, ByteArrayInputStream(sample), { false },
            )
        }
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                200, false, true, "image/svg+xml", emptyList(), null, ByteArrayInputStream(sample), { false },
            )
        }
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                200, false, true, "image/jpeg", listOf("gzip"), (gzipped.size + 1).toString(), ByteArrayInputStream(gzipped), { false },
            )
        }
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                200, false, true, "image/jpeg", emptyList(), sample.size.toString(), ByteArrayInputStream(sample), { true },
            )
        }

        // Headerless image CDNs (e.g. thumbnails.lbry.com) succeed only when magic bytes match JPEG/PNG/WebP/GIF.
        val jfif = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        assertArrayEquals(
            jfif,
            GenericThumbnailPolicy.readResponseBytes(
                200, false, true, null, emptyList(), jfif.size.toString(), ByteArrayInputStream(jfif), { false },
            ),
        )
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)
        assertArrayEquals(
            webp,
            GenericThumbnailPolicy.readResponseBytes(
                200, false, true, "application/octet-stream", emptyList(), webp.size.toString(), ByteArrayInputStream(webp), { false },
            ),
        )
        val htmlBytes = "<html>not an image</html>".toByteArray(Charsets.UTF_8)
        assertThrows(IllegalStateException::class.java) {
            GenericThumbnailPolicy.readResponseBytes(
                200, false, true, null, emptyList(), htmlBytes.size.toString(), ByteArrayInputStream(htmlBytes), { false },
            )
        }
    }

    @Test fun perOriginCooldownIsolatesSlowOriginsAndExpiresCleanly() {
        val cooldowns = OriginRetryCooldown(maxOrigins = 2)
        cooldowns.recordSlowdown("https://a.example.org:443", "10", 1_000L)
        assertTrue(cooldowns.isCoolingDown("https://a.example.org:443", 5_000L))
        assertFalse(cooldowns.isCoolingDown("https://b.example.org:443", 5_000L))
        assertFalse(cooldowns.isCoolingDown("https://a.example.org:443", 11_000L))

        cooldowns.recordSlowdown("https://b.example.org:443", "5", 12_000L)
        cooldowns.recordSlowdown("https://c.example.org:443", "5", 12_000L)
        cooldowns.recordSlowdown("https://d.example.org:443", "5", 12_000L)
        assertFalse(cooldowns.isCoolingDown("https://b.example.org:443", 12_000L))
        assertTrue(cooldowns.isCoolingDown("https://c.example.org:443", 12_000L))
        assertTrue(cooldowns.isCoolingDown("https://d.example.org:443", 12_000L))
    }

    @Test fun genericReaderSourcePreservesBoundedSoftwareDecodeAndZeroAmbientCredentials() {
        val reader = source("GenericDiscoveryThumbnailReader.kt")
        for (required in listOf(
            "ImageLoader.Builder(app).memoryCache(null).diskCache(null).build()",
            "val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }",
            "CommonsThumbnailPolicy.sourceDimensions(bounds.outWidth, bounds.outHeight)",
            "ImageRequest.Builder(app).data(bytes)",
            ".scale(Scale.FIT).precision(Precision.EXACT)",
            ".allowHardware(false).allowRgb565(false).bitmapConfig(Bitmap.Config.ARGB_8888)",
            "CommonsThumbnailPolicy.output(",
            "Accept-Encoding\", \"gzip, identity\"",
        )) {
            assertTrue(required, reader.contains(required))
        }
        assertFalse(reader.contains(".data(url)"))
        for (forbidden in listOf("CookieManager", "WebView", "COMMONS_CONTACT", "android.util.Log", "HttpLoggingInterceptor")) {
            assertFalse(forbidden, reader.contains(forbidden))
        }
        val adapter = source("AndroidDiscoveryThumbnails.kt")
        assertTrue(adapter.contains("private object PublicImageProcess"))
        assertTrue(adapter.contains("fun readPublic(context: Context, url: String"))
    }

    @Test fun rewritesLegacyThePaperCdnPrefixesToActiveImageCloudHost() {
        assertEquals(
            "https://imagecloud.thepaper.cn/thepaper/image/84/788/681.jpeg?x-oss-process=image/resize,w_332",
            GenericThumbnailPolicy.rewriteLegacyPublicCdnUrl(
                "https://image.thepaper.cn/depository/image/84/788/681.jpeg?x-oss-process=image/resize,w_332",
            ),
        )
        assertEquals(
            "https://imagecloud.thepaper.cn/thepaper/image/208/572/166.jpg",
            GenericThumbnailPolicy.rewriteLegacyPublicCdnUrl("https://image.thepaper.cn/image/208/572/166.jpg"),
        )
        assertEquals(
            "https://imgpai.thepaper.cn/newpai/image/demo.png",
            GenericThumbnailPolicy.rewriteLegacyPublicCdnUrl("https://imgpai.thepaper.cn/newpai/image/demo.png"),
        )
    }

    private fun gzip(plain: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(plain) }
    }.toByteArray()
}
