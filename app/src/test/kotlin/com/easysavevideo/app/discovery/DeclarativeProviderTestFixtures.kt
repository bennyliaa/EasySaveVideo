package com.easysavevideo.app.discovery

import com.easysavevideo.commons.CommonsLimits
import com.easysavevideo.commons.maintenance.ProviderPackageProtocol
import com.easysavevideo.commons.maintenance.ProviderRuleHttpSelfTestInput
import com.easysavevideo.commons.maintenance.ProviderRuleSelfTestVector
import com.easysavevideo.commons.maintenance.ProviderTarget
import com.easysavevideo.commons.maintenance.RepositoryPolicyProtocol
import com.easysavevideo.commons.rules.RuleHttpEndpoint
import com.easysavevideo.commons.rules.RuleInputSlot
import com.easysavevideo.commons.rules.RuleQueryAdmission
import com.easysavevideo.commons.rules.RuleResponseFormat
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.CandidateUrl
import com.easysavevideo.discovery.SourceReportedCandidateMetadata
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature

/** Ephemeral test-only signing and target fixtures; never used in production builds. */
internal object DeclarativeProviderTestFixtures {
    const val NOW = 1_800_000_000_000L
    const val PACKAGE_KEY_ID = "test-decl-pkg-key"
    const val POLICY_KEY_ID = "test-decl-policy-key"

    val packageKeyPair: KeyPair by lazy { generateRsa() }
    val policyKeyPair: KeyPair by lazy { generateRsa() }

    private fun generateRsa(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2_048) }.generateKeyPair()

    class MutableClock(@Volatile var now: Long = NOW) : EpochClock {
        override fun nowMillis(): Long = now
    }

    fun jsonTarget(id: String = "decl-json", sourceName: String = "Fixture JSON"): ProviderTarget =
        ProviderTarget.declarativeJson(
            providerId = id,
            providerVersion = "1",
            sourceName = sourceName,
            selfTestVectors = listOf(
                ProviderRuleSelfTestVector(
                    responseBytes = jsonBody(id, index = 1, next = null, sourceName = sourceName),
                    expectedCandidates = listOf(
                        CandidateUrl(
                            pageUrl = "https://$id.example.org/watch/1",
                            sourceReported = SourceReportedCandidateMetadata(
                                title = "Video 1",
                                sourceName = sourceName,
                            ),
                        ),
                    ),
                ),
            ),
        )

    fun jsonRuleBytes(ruleVersion: Long = 1L): ByteArray =
        """{"schemaVersion":1,"ruleVersion":$ruleVersion,"itemsPath":["items"],"fields":{"pageUrl":["url"],"title":["title"]},"nextCursorPath":["next"]}"""
            .toByteArray(Charsets.UTF_8)

    fun jsonBody(id: String, index: Int = 1, next: String? = null, sourceName: String = "Fixture JSON"): ByteArray {
        val nextJson = next?.let { "\"$it\"" } ?: "null"
        return """{"items":[{"url":"https://$id.example.org/watch/$index","title":"Video $index"}],"next":$nextJson}"""
            .toByteArray(Charsets.UTF_8)
    }

    fun httpHtmlEndpoint(id: String = "decl-http"): RuleHttpEndpoint =
        RuleHttpEndpoint.https(
            host = "$id.example.org",
            path = "/search",
            format = RuleResponseFormat.HTML,
            allowedLocales = setOf("und"),
            query = linkedMapOf(
                "q" to RuleQueryAdmission.Input(RuleInputSlot.QUERY),
                "lang" to RuleQueryAdmission.Input(RuleInputSlot.LOCALE),
                "after" to RuleQueryAdmission.Input(RuleInputSlot.CURSOR),
            ),
        )

    fun httpHtmlTarget(
        id: String = "decl-http",
        sourceName: String = "Fixture HTTP HTML",
        endpoint: RuleHttpEndpoint = httpHtmlEndpoint(id),
    ): ProviderTarget = ProviderTarget.httpCandidates(
        providerId = id,
        providerVersion = "1",
        sourceName = sourceName,
        endpoint = endpoint,
        selfTestVectors = listOf(
            ProviderRuleSelfTestVector(
                responseBytes = htmlBody(id, index = 1, next = null),
                expectedCandidates = listOf(
                    CandidateUrl(
                        pageUrl = "https://$id.example.org/video/1",
                        sourceReported = SourceReportedCandidateMetadata(
                            title = "HTML Video 1",
                            sourceName = sourceName,
                        ),
                    ),
                ),
                httpRequest = ProviderRuleHttpSelfTestInput(
                    query = "self",
                    locale = "und",
                    cursor = null,
                    expectedEncodedPathAndQuery = "/search?q=self&lang=und",
                ),
            ),
            ProviderRuleSelfTestVector(
                responseBytes = htmlBody(id, empty = true),
                expectedCandidates = emptyList(),
                httpRequest = ProviderRuleHttpSelfTestInput(
                    query = "self",
                    locale = "und",
                    cursor = "two",
                    expectedEncodedPathAndQuery = "/search?q=self&lang=und&after=two",
                ),
            ),
        ),
    )

    fun httpHtmlRuleBytes(endpoint: RuleHttpEndpoint, ruleVersion: Long = 1L): ByteArray {
        val response = """{"format":"html","container":[{"axis":"descendant","tag":"main","id":"results"}],"items":[{"axis":"child","tag":"article","class":"result"}],"fields":{"pageUrl":{"path":[{"axis":"child","tag":"a","class":"page"}],"attribute":"href"},"title":{"path":[{"axis":"child","tag":"h2"}],"text":true}},"nextCursor":{"path":[{"axis":"child","tag":"a","id":"next"}],"attribute":"data-cursor"}}"""
        return """{"schemaVersion":1,"ruleVersion":$ruleVersion,"request":{"endpointId":"${endpoint.endpointId}","path":"/search","query":[{"name":"q","input":"query"},{"name":"lang","input":"locale"},{"name":"after","input":"cursor"}]},"response":$response}"""
            .toByteArray(Charsets.UTF_8)
    }

    fun htmlBody(id: String, index: Int = 1, next: String? = null, empty: Boolean = false): ByteArray {
        val card = if (empty) "" else """<article class="result"><a class="page" href="/video/$index">open</a><h2>HTML Video $index</h2></article>"""
        val cursor = next?.let { """<a id="next" data-cursor="$it">next</a>""" }.orEmpty()
        return """<html><head><base href="https://untrusted.invalid/"></head><body><main id="results">$card$cursor</main></body></html>"""
            .toByteArray(Charsets.UTF_8)
    }

    fun signPackageV2(
        target: ProviderTarget,
        ruleBytes: ByteArray,
        kind: Int,
        version: Long = 1L,
        ruleVersion: Long = 1L,
        enabled: Boolean = true,
        issued: Long = NOW - 1_000L,
        expires: Long = NOW + 60_000L,
        limits: CommonsLimits = target.localLimits,
        keyId: String = PACKAGE_KEY_ID,
        signingKey: PrivateKey = packageKeyPair.private,
    ): ByteArray {
        val ruleDigest = sha256(ruleBytes)
        val payload = write {
            writeInt(ProviderPackageProtocol.SCHEMA_V2)
            writeInt(kind)
            string(target.providerId)
            string(target.providerVersion)
            writeLong(version)
            writeLong(issued)
            writeLong(expires)
            writeByte(if (enabled) 1 else 0)
            writeInt(limits.pageSize)
            writeLong(limits.maxResponseBytes)
            writeLong(limits.deadlineMillis)
            writeLong(limits.cacheTtlMillis)
            writeInt(limits.cacheEntries)
            writeInt(target.specVersion)
            writeInt(target.runtimeVersion)
            writeInt(target.appVersionCode)
            writeInt(1)
            writeLong(ruleVersion)
            write(ruleDigest)
            writeInt(ruleBytes.size)
            write(ruleBytes)
        }
        return envelope(
            magic = ProviderPackageProtocol.MAGIC,
            format = ProviderPackageProtocol.FORMAT_V2,
            keyId = keyId,
            payload = payload,
            signingKey = signingKey,
        )
    }

    fun signPolicyV2(
        target: ProviderTarget,
        version: Long = 1L,
        enabled: Boolean = true,
        issued: Long = NOW - 1_000L,
        expires: Long = NOW + 60_000L,
        minimumSafePackageVersion: Long = 0L,
        revokedPackageVersions: List<Long> = emptyList(),
        revokedPackageKeyIds: List<String> = emptyList(),
        rollbackTargetVersion: Long? = null,
        rollbackTargetDigest: ByteArray = ByteArray(RepositoryPolicyProtocol.PACKAGE_DIGEST_BYTES),
        keyId: String = POLICY_KEY_ID,
        signingKey: PrivateKey = policyKeyPair.private,
    ): ByteArray {
        val payload = write {
            writeInt(RepositoryPolicyProtocol.SCHEMA_V2)
            string(target.providerId)
            string(target.providerVersion)
            writeLong(version)
            writeLong(issued)
            writeLong(expires)
            writeByte(if (enabled) 1 else 0)
            writeLong(minimumSafePackageVersion)
            writeInt(revokedPackageVersions.size)
            revokedPackageVersions.forEach { writeLong(it) }
            writeInt(revokedPackageKeyIds.size)
            revokedPackageKeyIds.forEach { string(it) }
            writeByte(if (rollbackTargetVersion != null) 1 else 0)
            if (rollbackTargetVersion != null) {
                writeLong(rollbackTargetVersion)
                write(rollbackTargetDigest)
            }
        }
        return envelope(
            magic = RepositoryPolicyProtocol.MAGIC,
            format = RepositoryPolicyProtocol.FORMAT_V2,
            keyId = keyId,
            payload = payload,
            signingKey = signingKey,
        )
    }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun envelope(
        magic: Int,
        format: Int,
        keyId: String,
        payload: ByteArray,
        signingKey: PrivateKey,
    ): ByteArray {
        val prefix = write {
            writeInt(magic)
            writeInt(format)
            string(keyId)
            writeInt(payload.size)
            write(payload)
        }
        val signature = Signature.getInstance(ProviderPackageProtocol.SIGNATURE_ALGORITHM).run {
            initSign(signingKey)
            update(prefix)
            sign()
        }
        return write {
            write(prefix)
            writeInt(signature.size)
            write(signature)
        }
    }

    private fun write(block: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use(block)
    }.toByteArray()

    private fun DataOutputStream.string(value: String) {
        val utf8 = value.toByteArray(Charsets.UTF_8)
        writeInt(utf8.size)
        write(utf8)
    }
}
