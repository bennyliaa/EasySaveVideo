package com.easysavevideo.app.discovery

import com.easysavevideo.app.R
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.MutableClock
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.NOW
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.PACKAGE_KEY_ID
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.POLICY_KEY_ID
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.htmlBody
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.httpHtmlEndpoint
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.httpHtmlRuleBytes
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.httpHtmlTarget
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.jsonBody
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.jsonRuleBytes
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.jsonTarget
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.packageKeyPair
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.policyKeyPair
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.sha256
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.signPackageV2
import com.easysavevideo.app.discovery.DeclarativeProviderTestFixtures.signPolicyV2
import com.easysavevideo.commons.CommonsIdentity
import com.easysavevideo.commons.maintenance.ProviderHealthPhase
import com.easysavevideo.commons.maintenance.ProviderPackageProtocol
import com.easysavevideo.commons.maintenance.ProviderRepositoryError
import com.easysavevideo.commons.maintenance.ProviderRepositoryResult
import com.easysavevideo.commons.maintenance.ProviderRepositoryState
import com.easysavevideo.commons.maintenance.ProviderTarget
import com.easysavevideo.commons.maintenance.ProviderUpdateCall
import com.easysavevideo.commons.maintenance.ProviderUpdateError
import com.easysavevideo.commons.maintenance.ProviderUpdateOutcome
import com.easysavevideo.commons.maintenance.ProviderUpdateSource
import com.easysavevideo.commons.rules.AnonymousRuleHttpSource
import com.easysavevideo.commons.rules.RuleResponseCall
import com.easysavevideo.commons.rules.RuleResponseRequest
import com.easysavevideo.commons.rules.RuleResponseSource
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryLimits
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.InMemoryDiscoveryStore
import com.easysavevideo.discovery.IsolatedProviderRuntime
import com.easysavevideo.discovery.JvmDiscoveryTimer
import com.easysavevideo.discovery.ProviderDescriptor
import com.easysavevideo.discovery.ProviderRegistry
import com.easysavevideo.discovery.SearchFilters
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SearchRequest
import com.easysavevideo.discovery.SessionCandidateAdmission
import com.easysavevideo.discovery.SessionStamp
import com.easysavevideo.discovery.ValidationPipeline
import com.easysavevideo.discovery.VideoDiscoveryCoordinator
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeclarativeProviderRegistrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun productionGateIsClosedByDefaultAndLeavesZeroProviderInvarianceIntact() {
        assertFalse(DeclarativeProviderRegistration.INTERPRETER_ENABLED)
        assertFalse(DeclarativeProviderRegistration.configured)
        assertEquals(0L, DeclarativeProviderRegistration.managementRevision)
        assertTrue(DeclarativeProviderRegistration.providers().isEmpty())
        assertTrue(DeclarativeProviderRegistration.sourceChoices(listOf(ProviderDescriptor("any-rule", "1"))).isEmpty())
        val status = DeclarativeProviderRegistration.status()
        assertFalse(status.interpreterEnabled)
        assertEquals(0, status.configuredTargetCount)
        assertEquals(0, status.activeTargetCount)
        assertFalse(status.packageRootsConfigured)
        assertFalse(status.policyRootsConfigured)
        assertFalse(status.updateEndpointConfigured)
        assertTrue(status.targetIds.isEmpty())
        assertEquals("DeclarativeProviderHostStatus([redacted])", status.toString())
        assertTrue(BuildDiscovery.registry(demoEnabled = false, commonsEnabled = false).all().isEmpty())
        var changed = 0
        DeclarativeProviderRegistration.subscribeChanges { changed++ }.close()
        assertEquals(0, changed)
    }

    @Test fun closedHostGateNeverTouchesDirectoryOrRunsUpdatesOrAdmitsProviders() {
        val root = temporary.newFolder("rules")
        val target = jsonTarget("decl-gated", "Gated JSON")
        val clock = MutableClock()
        var directoryCalls = 0
        var updateCalls = 0
        val spec = DeclarativeProviderSpec(
            admission = ProviderRepositoryAdmission(target, "decl-gated"),
            packageTrustedKeys = mapOf(PACKAGE_KEY_ID to packageKeyPair.public),
            policyTrustedKeys = mapOf(POLICY_KEY_ID to policyKeyPair.public),
            updatePackageSource = ProviderUpdateSource {
                updateCalls++
                error("GATE_MUST_PREVENT_SOURCE")
            },
        )
        DeclarativeProviderHost(
            interpreterEnabled = false,
            specs = listOf(spec),
            directoryProvider = { directoryCalls++; root },
            clock = clock,
        ).use { host ->
            host.initialize()
            assertEquals(0, directoryCalls)
            assertTrue(root.listFiles().orEmpty().isEmpty())
            assertTrue(host.providers().isEmpty())
            assertTrue(host.sourceChoices(listOf(ProviderDescriptor("decl-gated", "1"))).isEmpty())
            assertNull(host.managementBackend("decl-gated"))
            val outcome = awaitPackageUpdate(host, "decl-gated", clock.now + 5_000L)
            assertEquals(ProviderUpdateOutcome.Failure(ProviderUpdateError.SOURCE_UNAVAILABLE), outcome)
            assertEquals(0, updateCalls)
            assertFalse(host.status().interpreterEnabled)
            assertEquals(0, host.status().configuredTargetCount)
        }
    }

    @Test fun specAndHostEnforceReservedIdsUniquePathsMaxTargetsAndFailClosedDefaults() {
        val json = jsonTarget("decl-a", "A")
        val clock = MutableClock()
        for (reserved in listOf(CommonsIdentity.PROVIDER_ID, "local-demo", "searxng-1", "searxng-2", "searxng-3")) {
            try {
                val bad = jsonTarget(reserved, "Reserved")
                DeclarativeProviderSpec(ProviderRepositoryAdmission(bad, "dir-$reserved"))
                fail("Expected reserved ID rejection for $reserved")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(16, ProviderRepositoryOwner.MAX_RULE_TARGETS)
        val b = jsonTarget("decl-b", "B")
        val dir = temporary.newFolder()
        val maxSpecs = (1..ProviderRepositoryOwner.MAX_RULE_TARGETS).map { index ->
            DeclarativeProviderSpec(ProviderRepositoryAdmission(jsonTarget("decl-max-$index", "Max $index"), "d$index"))
        }
        DeclarativeProviderHost(true, maxSpecs, { dir }, clock).close()
        try {
            DeclarativeProviderHost(
                true,
                maxSpecs + DeclarativeProviderSpec(ProviderRepositoryAdmission(jsonTarget("decl-over", "Over"), "d-over")),
                { dir },
                clock,
            )
            fail("Expected MAX_RULE_TARGETS enforcement")
        } catch (_: IllegalArgumentException) {
        }
        try {
            DeclarativeProviderHost(
                true,
                listOf(
                    DeclarativeProviderSpec(ProviderRepositoryAdmission(json, "same")),
                    DeclarativeProviderSpec(ProviderRepositoryAdmission(b, "same")),
                ),
                { dir },
                clock,
            )
            fail("Expected duplicate directory rejection")
        } catch (_: IllegalArgumentException) {
        }

        val kind1Default = DeclarativeProviderSpec(
            admission = ProviderRepositoryAdmission(json, "json-dir"),
            packageTrustedKeys = mapOf(PACKAGE_KEY_ID to packageKeyPair.public),
        )
        assertEquals("DeclarativeProviderSpec([redacted])", kind1Default.toString())
        val defaultPkg = signPackageV2(json, jsonRuleBytes(1L), ProviderPackageProtocol.KIND_DECLARATIVE_JSON_CANDIDATES_V1)
        DeclarativeProviderHost(true, listOf(kind1Default), { temporary.newFolder("default-kind1") }, clock).use { defaultHost ->
            defaultHost.initialize()
            assertTrue(defaultHost.openRepository(json.providerId)!!.install(defaultPkg) is ProviderRepositoryResult.Success)
            val provider = defaultHost.providers().single()
            val expected = provider.descriptor
            val cancel = DiscoveryCancellation()
            val op = DiscoveryOperation(OperationContext("default-source", clock.now + 5_000L, cancel), cancel)
            val req = SearchRequest(SessionStamp("s-default", 1L), SearchProfile("p-def", "q", "und", SearchFilters(safeSearch = false)), null, expected)
            provider.acquire(req, op)!!.use { lease ->
                try {
                    lease.search(req, op)
                    fail("Expected kind-1 default source without host adapter to fail closed")
                } catch (failure: DiscoveryFailure) {
                    assertEquals(DiscoveryError.SOURCE_CONFIGURATION, failure.code)
                }
            }
        }

        val kind2Default = DeclarativeProviderSpec(ProviderRepositoryAdmission(httpHtmlTarget("decl-h"), "http-dir"))
        assertTrue(kind2Default.createResponseSource(clock) is AnonymousRuleHttpSource)
    }

    @Test fun enabledHostWiresSignedPackagesCoordinatorManagementQuarantineAndRollbackEndToEnd() {
        val clock = MutableClock()
        val jsonId = "decl-json"
        val jsonName = "Signed JSON"
        val jTarget = jsonTarget(jsonId, jsonName)
        val jRule = jsonRuleBytes(1L)
        val jPkgV1 = signPackageV2(jTarget, jRule, ProviderPackageProtocol.KIND_DECLARATIVE_JSON_CANDIDATES_V1, version = 1L, ruleVersion = 1L)
        val jPkgV2 = signPackageV2(jTarget, jsonRuleBytes(2L), ProviderPackageProtocol.KIND_DECLARATIVE_JSON_CANDIDATES_V1, version = 2L, ruleVersion = 2L)

        val httpId = "decl-http"
        val httpName = "Signed HTTP"
        val endpoint = httpHtmlEndpoint(httpId)
        val hTarget = httpHtmlTarget(httpId, httpName, endpoint)
        val hRule = httpHtmlRuleBytes(endpoint, 1L)
        val hPkgV1 = signPackageV2(hTarget, hRule, ProviderPackageProtocol.KIND_BOUNDED_HTTP_CANDIDATES_V1, version = 1L)
        val hKillSwitch = signPolicyV2(hTarget, version = 1L, enabled = false)

        val currentJsonPackage = AtomicReference<ByteArray>(byteArrayOf(1, 2, 3)) // malformed initially
        val jsonResponses = CopyOnWriteArrayList<RuleResponseRequest>()
        val forceJsonStructureFailure = AtomicBoolean(false)
        val currentHttpPackage = AtomicReference(hPkgV1)
        val currentHttpPolicy = AtomicReference(hKillSwitch)
        val httpRequests = CopyOnWriteArrayList<RuleResponseRequest>()

        val jSpec = DeclarativeProviderSpec(
            admission = ProviderRepositoryAdmission(jTarget, "decl-json-dir"),
            packageTrustedKeys = mapOf(PACKAGE_KEY_ID to packageKeyPair.public),
            policyTrustedKeys = mapOf(POLICY_KEY_ID to policyKeyPair.public),
            responseSourceFactory = { _, _ ->
                RuleResponseSource { req ->
                    jsonResponses += req
                    val payload = if (forceJsonStructureFailure.get()) {
                        """{"items":[{"url":123,"title":"bad"}]}""".toByteArray(Charsets.UTF_8)
                    } else if (req.cursor == null) {
                        jsonBody(jsonId, index = 1, next = "j-page-2", sourceName = jsonName)
                    } else {
                        jsonBody(jsonId, index = 2, next = null, sourceName = jsonName)
                    }
                    bytesCall(payload)
                }
            },
            updatePackageSource = bytesSource { currentJsonPackage.get() },
        )

        val hSpec = DeclarativeProviderSpec(
            admission = ProviderRepositoryAdmission(hTarget, "decl-http-dir"),
            packageTrustedKeys = mapOf(PACKAGE_KEY_ID to packageKeyPair.public),
            policyTrustedKeys = mapOf(POLICY_KEY_ID to policyKeyPair.public),
            responseSourceFactory = { _, _ ->
                RuleResponseSource { req ->
                    httpRequests += req
                    val payload = if (req.cursor == null) {
                        htmlBody(httpId, index = 1, next = "h-page-2")
                    } else {
                        htmlBody(httpId, index = 2, next = null)
                    }
                    bytesCall(payload)
                }
            },
            updatePackageSource = bytesSource { currentHttpPackage.get() },
            updatePolicySource = bytesSource { currentHttpPolicy.get() },
        )

        val root = temporary.newFolder("provider-rules")
        DeclarativeProviderHost(
            interpreterEnabled = true,
            specs = listOf(jSpec, hSpec),
            directoryProvider = { root },
            clock = clock,
        ).use { host ->
            val changes = AtomicInteger(0)
            host.subscribeChanges { changes.incrementAndGet() }

            host.initialize()
            assertTrue(host.providers().isEmpty())
            assertEquals(0, host.status().activeTargetCount)
            assertEquals(2, host.status().configuredTargetCount)
            assertTrue(host.status().packageRootsConfigured)
            assertTrue(host.status().policyRootsConfigured)
            assertTrue(host.status().updateEndpointConfigured)

            // Malformed package stays disabled.
            val badUpdate = awaitPackageUpdate(host, jsonId, clock.now + 5_000L)
            assertTrue(badUpdate is ProviderUpdateOutcome.Completed)
            assertTrue((badUpdate as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Failure)
            assertTrue(host.providers().isEmpty())

            // Install valid signed v1 packages for both JSON and HTTP HTML targets.
            val revBefore = host.managementRevision
            val jInstall = awaitPackageUpdate(host, jsonId, clock.now + 5_000L) {
                currentJsonPackage.set(jPkgV1)
            }
            assertTrue((jInstall as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Success)
            val hInstall = awaitPackageUpdate(host, httpId, clock.now + 5_000L)
            assertTrue((hInstall as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Success)
            assertTrue(host.managementRevision > revBefore)
            assertTrue(changes.get() >= 2)

            val providers = host.providers()
            assertEquals(setOf(jsonId, httpId), providers.map { it.descriptor.id }.toSet())
            assertEquals(2, host.status().activeTargetCount)
            assertTrue(providers.all { it.requiresAuthority })
            assertTrue(host.providers(disabledIds = setOf(httpId)).map { it.descriptor.id } == listOf(jsonId))

            // BuildDiscovery & SearxngSourceRegistration keep requiresAuthority descriptors untouched.
            val boundRegistry = BuildDiscovery.registry(
                demoEnabled = false,
                commonsEnabled = false,
                searxng = null,
                declarativeProviders = providers,
            )
            assertEquals(
                providers.map { it.descriptor }.toSet(),
                boundRegistry.all().map { it.descriptor }.toSet(),
            )

            // safeSearch = true refuses with zero calls.
            val unsafeProfile = SearchProfile("p-unsafe", "ocean", locale = "und", filters = SearchFilters(safeSearch = true))
            assertTrue(providers.all { it.refusal(unsafeProfile) == DiscoveryError.UNSUPPORTED_FILTER })
            assertEquals(0, jsonResponses.size)
            assertEquals(0, httpRequests.size)

            // Filter presentation admits active declarative choices (non-demo only).
            val descriptors = boundRegistry.all().map { it.descriptor }
            val choices = host.sourceChoices(descriptors)
            val admitted = DiscoveryFilterPresentationPolicy.admittedSources(descriptors, demo = false, declarativeChoices = choices)
            assertEquals(setOf(jsonId, httpId), admitted.map { it.namespace }.toSet())
            assertTrue(DiscoveryFilterPresentationPolicy.admittedSources(descriptors, demo = true, declarativeChoices = choices).isEmpty())
            assertTrue(DiscoveryFilterPresentationPolicy.capabilityText(admitted.first()).joinToString().contains("安全搜索能力尚未核验"))

            // End-to-end Coordinator execution across both JSON & HTTP HTML targets (2 pages each, pending candidates only).
            val timer = JvmDiscoveryTimer()
            val store = InMemoryDiscoveryStore()
            val sessionAdmission = SessionCandidateAdmission(boundRegistry)
            val runtime = IsolatedProviderRuntime(
                ValidationPipeline(clock = clock, retainUnvalidatedCandidates = true, sessionAdmission = sessionAdmission),
                timer,
                clock,
            )
            val coordinator = VideoDiscoveryCoordinator(boundRegistry, runtime, store, timer, clock, sessionAdmission = sessionAdmission)
            try {
                coordinator.setVisibility(true, true)
                coordinator.start("s1", SearchProfile("p1", "ocean", locale = "und", filters = SearchFilters(safeSearch = false)),
                    allowSessionCandidateVerification = true)
                waitUntil { coordinator.pendingCandidates().size == 4 && coordinator.status().inFlightCount == 0 }
                assertTrue(coordinator.status().providers.none { it.lastError != null })
                assertEquals(listOf(null, "j-page-2"), jsonResponses.map { it.cursor })
                assertEquals(listOf(null, "h-page-2"), httpRequests.map { it.cursor })
                assertTrue(httpRequests.all { it.encodedPathOrUrlPresent() })
                assertEquals(setOf("https://$jsonId.example.org/watch/1", "https://$jsonId.example.org/watch/2",
                    "https://$httpId.example.org/video/1", "https://$httpId.example.org/video/2"),
                    coordinator.pendingCandidates().map { it.canonicalPageUrl }.toSet())

                // Trigger 1 more fresh JSON call -> 3 consecutive fresh successes promote JSON v1 to HEALTHY!
                coordinator.start("s2", SearchProfile("p2", "coral", locale = "und", filters = SearchFilters(safeSearch = false)),
                    allowSessionCandidateVerification = true)
                waitUntil { coordinator.status().inFlightCount == 0 && coordinator.pendingCandidates().size >= 4 }
                val jSnapAfter3 = host.managementBackend(jsonId)!!.inspect()
                assertEquals(ProviderRepositoryState.ACTIVE, jSnapAfter3.state)
                assertEquals(ProviderHealthPhase.HEALTHY, jSnapAfter3.health.phase)
                assertEquals(1L, jSnapAfter3.lastKnownGoodVersion)
            } finally {
                coordinator.close()
                runtime.close()
                timer.close()
            }

            // Install JSON v2 candidate (probation) and drive 3 consecutive structural failures -> quarantine back to v1!
            currentJsonPackage.set(jPkgV2)
            assertTrue((awaitPackageUpdate(host, jsonId, clock.now + 5_000L) as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Success)
            assertEquals(2L, host.managementBackend(jsonId)!!.inspect().pendingVersion)

            forceJsonStructureFailure.set(true)
            val jsonProvider = host.providers().single { it.descriptor.id == jsonId }
            repeat(3) { attempt ->
                val expected = jsonProvider.descriptor
                val cancellation = DiscoveryCancellation()
                val op = DiscoveryOperation(
                    context = OperationContext("fail-$attempt", clock.now + 5_000L, cancellation),
                    cancellation = cancellation,
                )
                val req = SearchRequest(
                    SessionStamp("s-fail", attempt + 1L),
                    SearchProfile("pf-$attempt", "test", "und", SearchFilters(safeSearch = false)),
                    progress = null,
                    expectedDescriptor = expected,
                )
                val lease = jsonProvider.acquire(req, op)!!
                lease.use {
                    try {
                        it.search(req, op)
                        fail("Expected failure")
                    } catch (f: DiscoveryFailure) {
                        assertEquals(if (attempt < 2) DiscoveryError.INVALID_RESULT else DiscoveryError.CANCELLED, f.code)
                    }
                }
            }
            val quarantinedSnap = host.managementBackend(jsonId)!!.inspect()
            assertEquals(ProviderRepositoryState.DISABLED, quarantinedSnap.state)
            assertEquals(ProviderRepositoryError.ROLLBACK_NOT_AUTHORIZED, quarantinedSnap.error)
            assertNull(quarantinedSnap.activeVersion)
            assertEquals(1L, quarantinedSnap.lastKnownGoodVersion)
            assertTrue(quarantinedSnap.quarantinedVersions.any { it.version == 2L })
            assertEquals(listOf(httpId), host.providers().map { it.descriptor.id })

            // Install JSON v3 then reject candidate explicitly via ProviderManagementController, and test authorized rollback!
            forceJsonStructureFailure.set(false)
            val jPkgV3 = signPackageV2(jTarget, jsonRuleBytes(3L), ProviderPackageProtocol.KIND_DECLARATIVE_JSON_CANDIDATES_V1, version = 3L, ruleVersion = 3L)
            val jPkgV4 = signPackageV2(jTarget, jsonRuleBytes(4L), ProviderPackageProtocol.KIND_DECLARATIVE_JSON_CANDIDATES_V1, version = 4L, ruleVersion = 4L)
            currentJsonPackage.set(jPkgV3)
            assertTrue((awaitPackageUpdate(host, jsonId, clock.now + 5_000L) as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Success)

            // Promote v3 cleanly to LKG via 3 coordinator searches OR test explicit rejectCandidate on v3:
            val worker = Executors.newSingleThreadExecutor()
            try {
                lateinit var published: ProviderManagementState
                val inspectLatch = CountDownLatch(1)
                val rejectLatch = CountDownLatch(1)
                val mgmt = ProviderManagementController(
                    backend = host.managementBackend(jsonId)!!,
                    worker = worker,
                    dispatch = { action -> action() },
                    publish = { state ->
                        published = state
                        if (!state.busy && state.completed == ProviderManagementOperation.INSPECT) inspectLatch.countDown()
                        if (!state.busy && state.completed == ProviderManagementOperation.REJECT_CANDIDATE) rejectLatch.countDown()
                    },
                    now = { clock.now },
                )
                try {
                    mgmt.setActive(true)
                    assertTrue(inspectLatch.await(5, TimeUnit.SECONDS))
                    assertEquals(3L, published.snapshot?.pendingVersion)
                    mgmt.rejectCandidate()
                    assertTrue(rejectLatch.await(5, TimeUnit.SECONDS))
                    assertEquals(ProviderRepositoryState.DISABLED, published.snapshot?.state)
                    assertEquals(ProviderRepositoryError.ROLLBACK_NOT_AUTHORIZED, published.snapshot?.error)
                    assertNull(published.snapshot?.activeVersion)
                    assertNull(published.snapshot?.pendingVersion)
                    assertTrue(published.snapshot!!.quarantinedVersions.any { it.version == 3L })
                } finally {
                    mgmt.close()
                }
            } finally {
                worker.shutdownNow()
            }

            // Now install v4, promote to ACTIVE/HEALTHY so LKG=4 and previous=1, then authorize rollback to v1 via policy!
            currentJsonPackage.set(jPkgV4)
            assertTrue((awaitPackageUpdate(host, jsonId, clock.now + 5_000L) as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Success)
            val v4Provider = host.providers().single { it.descriptor.id == jsonId }
            repeat(3) { n ->
                val expected = v4Provider.descriptor
                val cancellation = DiscoveryCancellation()
                val op = DiscoveryOperation(OperationContext("promote-$n", clock.now + 5_000L, cancellation), cancellation)
                val req = SearchRequest(SessionStamp("s-v4", n + 1L), SearchProfile("pv4-$n", "q", "und", SearchFilters(safeSearch = false)), null, expected)
                v4Provider.acquire(req, op)!!.use { it.search(req, op) }
            }
            // Install rollback-granting policy targeting v1.
            val rollbackPolicy = signPolicyV2(
                target = jTarget,
                version = 1L,
                enabled = true,
                rollbackTargetVersion = 1L,
                rollbackTargetDigest = sha256(jPkgV1),
            )
            assertTrue(host.openRepository(jsonId)!!.installPolicy(rollbackPolicy) is ProviderRepositoryResult.Success)
            val preRollback = host.managementBackend(jsonId)!!.inspect()
            assertTrue(preRollback.canRollback)
            val rolledBack = host.managementBackend(jsonId)!!.rollback(preRollback.generation) {}
            assertTrue(rolledBack is ProviderRepositoryResult.Success)
            val rolledBackSnap = (rolledBack as ProviderRepositoryResult.Success).snapshot
            assertEquals(ProviderRepositoryState.ACTIVE, rolledBackSnap.state)
            assertEquals(1L, rolledBackSnap.activeVersion)

            // Kill-switch ESVS v2 policy disables the HTTP target immediately while JSON remains active.
            assertTrue((awaitPolicyUpdate(host, httpId, clock.now + 5_000L) as ProviderUpdateOutcome.Completed).result is ProviderRepositoryResult.Success)
            assertEquals(listOf(jsonId), host.providers().map { it.descriptor.id })
            assertEquals(1, host.status().activeTargetCount)
        }
    }

    @Test fun presentationPolicyCoversEveryGateRootAndTargetCombination() {
        val closed = DeclarativeProviderPresentationPolicy.present(
            DeclarativeProviderHostStatus(
                interpreterEnabled = false,
                configuredTargetCount = 0,
                activeTargetCount = 0,
                packageRootsConfigured = false,
                policyRootsConfigured = false,
                updateEndpointConfigured = false,
            ),
        )
        assertEquals(R.string.declarative_provider_title, closed.titleRes)
        assertEquals(R.string.declarative_provider_note, closed.noteRes)
        assertEquals(
            listOf(
                DeclarativeProviderLine.Resource(R.string.declarative_provider_gate_closed),
                DeclarativeProviderLine.Resource(R.string.declarative_provider_targets_none),
                DeclarativeProviderLine.Resource(R.string.declarative_provider_roots_missing),
                DeclarativeProviderLine.Resource(R.string.declarative_provider_endpoint_missing),
            ),
            closed.lines,
        )

        val partial = DeclarativeProviderPresentationPolicy.present(
            DeclarativeProviderHostStatus(
                interpreterEnabled = true,
                configuredTargetCount = 2,
                activeTargetCount = 1,
                packageRootsConfigured = true,
                policyRootsConfigured = false,
                updateEndpointConfigured = true,
                targetIds = listOf("a", "b"),
            ),
        )
        assertEquals(
            listOf(
                DeclarativeProviderLine.Resource(R.string.declarative_provider_gate_open),
                DeclarativeProviderLine.TargetCounts(R.string.declarative_provider_targets_count, 2, 1),
                DeclarativeProviderLine.Resource(R.string.declarative_provider_roots_partial),
                DeclarativeProviderLine.Resource(R.string.declarative_provider_endpoint_configured),
            ),
            partial.lines,
        )

        val bothRoots = DeclarativeProviderPresentationPolicy.present(
            DeclarativeProviderHostStatus(
                interpreterEnabled = true,
                configuredTargetCount = 1,
                activeTargetCount = 1,
                packageRootsConfigured = true,
                policyRootsConfigured = true,
                updateEndpointConfigured = false,
            ),
        )
        assertTrue(bothRoots.lines.contains(DeclarativeProviderLine.Resource(R.string.declarative_provider_roots_configured)))
    }

    private fun awaitPackageUpdate(
        host: DeclarativeProviderHost,
        providerId: String,
        deadline: Long,
        beforeExecute: () -> Unit = {},
    ): ProviderUpdateOutcome {
        beforeExecute()
        val done = CountDownLatch(1)
        val out = AtomicReference<ProviderUpdateOutcome>()
        host.executePackageUpdate(providerId, deadline) { out.set(it); done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return out.get()!!
    }

    private fun awaitPolicyUpdate(
        host: DeclarativeProviderHost,
        providerId: String,
        deadline: Long,
    ): ProviderUpdateOutcome {
        val done = CountDownLatch(1)
        val out = AtomicReference<ProviderUpdateOutcome>()
        host.executePolicyUpdate(providerId, deadline) { out.set(it); done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return out.get()!!
    }

    private fun bytesSource(bytes: () -> ByteArray) = ProviderUpdateSource {
        val snapshot = bytes().copyOf()
        object : ProviderUpdateCall {
            override fun execute(): InputStream = ByteArrayInputStream(snapshot)
            override fun cancel() = Unit
        }
    }

    private fun bytesCall(bytes: ByteArray) = object : RuleResponseCall {
        override fun execute(): InputStream = ByteArrayInputStream(bytes)
        override fun cancel() = Unit
    }

    private fun RuleResponseRequest.encodedPathOrUrlPresent(): Boolean =
        toString() == "RuleResponseRequest([redacted])" && maximumBytes == 65_536L

    private fun waitUntil(check: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < until) Thread.sleep(5)
        assertTrue("Declarative integration fixture did not settle", check())
    }
}
