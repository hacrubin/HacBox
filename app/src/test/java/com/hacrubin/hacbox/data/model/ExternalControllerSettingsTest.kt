package com.hacrubin.hacbox.data.model

import com.hacrubin.hacbox.data.repo.SingBoxDashboardAssets
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalControllerSettingsTest {
    @Test
    fun controllerIsLocalAndOptIn() {
        val defaults = AppSettings().externalController
        assertFalse(defaults.enabled)
        assertEquals("127.0.0.1:9090", defaults.address)
        assertEquals("", defaults.withSecret().secret)

        val active = defaults.copy(enabled = true).withSecret()
        assertTrue(active.secret.matches(Regex("[0-9a-f]{32}")))
        assertEquals(active, active.withSecret())
        assertNotEquals(active.secret, active.copy(secret = "").withSecret().secret)
        val json = Json { encodeDefaults = true }
        assertEquals(active, json.decodeFromString<ExternalControllerSettings>(json.encodeToString(active)))
    }

    @Test
    fun apiSwitchesAndSecretsAreIndependent() {
        val initial = ExternalControllerSettings()
        assertFalse(initial.enabled || initial.native.enabled)
        assertEquals(9091, initial.native.port)
        val clash = initial.copy(enabled = true).withSecret()
        val both = clash.copy(native = NativeApiSettings(enabled = true, secret = ExternalControllerSettings.newSecret()))
        assertTrue(both.usesPort(9090) && both.usesPort(9091))
        assertFalse(clash.usesPort(9091))
        assertNotEquals(both.secret, both.native.secret)
        val json = Json { encodeDefaults = true }
        assertEquals(both, json.decodeFromString<ExternalControllerSettings>(json.encodeToString(both)))
        assertTrue(ExternalControllerSettings.isValidSecret("abcd-!23"))
        listOf("", "1234567", "ab cd1234", "abcd1234\n", "x".repeat(129)).forEach {
            assertFalse(ExternalControllerSettings.isValidSecret(it))
        }
    }

    @Test
    fun panelOnlyAllowsAnExplicitWebOrigin() {
        listOf(
            "",
            "HTTPS://D.MetaCubeX.One",
            "https://d.metacubex.one",
            "https://panel.example/ui/",
            "https://127.0.0.1:9090",
            "https://[2001:0db8::1]:8443/a",
            "https://[0:0:0:0:0:0:0:1]",
            "http://[0:0:0:0:0:0:0:1]:8080",
            "http://127.0.0.1:8000",
            "http://[::1]:8080",
        ).forEach {
            assertTrue(it, ExternalControllerSettings.isValidPanelUrl(it))
        }
        assertEquals(
            "https://[2001:db8::1]:8443",
            ExternalControllerSettings.canonicalPanelOrigin("https://[2001:0db8::1]:8443/a"),
        )
        assertEquals(
            "https://[::1]",
            ExternalControllerSettings.canonicalPanelOrigin("https://[0:0:0:0:0:0:0:1]"),
        )
        assertEquals(
            "http://[::1]:8080",
            ExternalControllerSettings.canonicalPanelOrigin("http://[0:0:0:0:0:0:0:1]:8080"),
        )
        listOf(
            "file:///tmp/ui",
            "javascript:alert(1)",
            "https://*.example",
            "https://panel..example",
            "https://-bad.example",
            "https://bad-.example",
            "https://a_b.example",
            "https://panel.123",
            "https://panel.example/%zz",
            "https://[2001:db8::1%25eth0]",
            "http://[2001:db8::1]",
            "https://2001:db8::1",
            "http://example.org",
            "https://user:pass@panel.example",
            "https://panel.example/?secret=demo",
            "https://panel.example/#token",
            "https://panel.example:65536",
            "https://panel.example:0",
            "https://panel.example:",
            "https://host\\foo",
        ).forEach {
            assertFalse(it, ExternalControllerSettings.isValidPanelUrl(it))
        }
    }

    @Test
    fun conflictSanitizationPreservesSavedSecrets() {
        val secret1 = ExternalControllerSettings.newSecret()
        val secret2 = ExternalControllerSettings.newSecret()
        val both = ExternalControllerSettings(
            enabled = true,
            port = 9090,
            secret = secret1,
            panelUrl = "https://panel.example",
            native = NativeApiSettings(enabled = true, port = 9091, secret = secret2, dashboard = true),
        )
        val sanitized = both.withoutConflictingPort(9090)
        assertFalse(sanitized.enabled)
        assertTrue(sanitized.native.enabled)
        assertEquals(secret1, sanitized.secret)
        assertEquals("https://panel.example", sanitized.panelUrl)
        assertEquals(secret2, sanitized.native.secret)
    }

    @Test
    fun overridePortInspectionDistinguishesClashAndNative() {
        val overrideJson = """
            {
              "enabled": true,
              "jsonMergePatch": "{\"services\":[{\"type\":\"api\",\"listen\":\"127.0.0.1\",\"listen_port\":9091}],\"inbounds\":[{\"type\":\"mixed\",\"listen\":\"127.0.0.1\",\"listen_port\":7890}]}"
            }
        """.trimIndent()
        assertTrue(ExternalControllerSettings.overrideHasPortConflict(overrideJson, 9091, isNative = false))
        assertFalse(ExternalControllerSettings.overrideDeclaresSameKindPort(overrideJson, 9091, isNative = false))
        assertFalse(ExternalControllerSettings.overrideHasPortConflict(overrideJson, 9091, isNative = true))
        assertTrue(ExternalControllerSettings.overrideDeclaresSameKindPort(overrideJson, 9091, isNative = true))
        assertTrue(ExternalControllerSettings.overrideHasPortConflict(overrideJson, 7890, isNative = false))
        assertTrue(ExternalControllerSettings.overrideHasPortConflict(overrideJson, 7890, isNative = true))

        val disabledOverride = overrideJson.replace("\"enabled\": true", "\"enabled\": false")
        assertFalse(ExternalControllerSettings.overrideHasPortConflict(disabledOverride, 9091, isNative = false))
    }

    @Test
    fun fallbackPlanDisablesOnlyConflictingEndpointFirst() {
        val both = ExternalControllerSettings(
            enabled = true,
            port = 9090,
            secret = "aaaaaaaa",
            native = NativeApiSettings(enabled = true, port = 9091, secret = "bbbbbbbb", dashboard = true),
        )
        val nativeErrPlan = ExternalControllerSettings.buildFallbackPlan(
            both,
            "start service/api: listen tcp 127.0.0.1:9091: bind: address already in use",
        )
        assertEquals(2, nativeErrPlan.size)
        assertTrue(nativeErrPlan[0].enabled)
        assertFalse(nativeErrPlan[0].native.enabled)
        assertFalse(nativeErrPlan[1].hasAnyEnabled)

        val clashErrPlan = ExternalControllerSettings.buildFallbackPlan(
            both,
            "start external controller: listen tcp 127.0.0.1:9090: bind: address already in use",
        )
        assertEquals(2, clashErrPlan.size)
        assertFalse(clashErrPlan[0].enabled)
        assertTrue(clashErrPlan[0].native.enabled)

        assertTrue(ExternalControllerSettings.buildFallbackPlan(both, "tun interface permission denied").isEmpty())
    }

    @Test
    fun dashboardManifestVerificationDetectsSameSizeCorruptionAndEtag() {
        val root = Files.createTempDirectory("sbdash-test").toFile()
        try {
            val dir = File(root, "sb-dashboard")
            val assets = File(dir, "assets").apply { mkdirs() }
            val html = """<!doctype html><html><head><script src="./assets/index-1.js"></script></head><body><div id="root"></div></body></html>"""
            val js = "console.log('ready')"
            val indexFile = File(dir, "index.html").apply { writeText(html) }
            val jsFile = File(assets, "index-1.js").apply { writeText(js) }
            val htmlHash = SingBoxDashboardAssets.sha256Hex(indexFile)!!
            val jsHash = SingBoxDashboardAssets.sha256Hex(jsFile)!!
            val manifest = File(root, "sb-dashboard.manifest")
            manifest.writeText(
                "stamp=100:1\n" +
                    "index.html\t${html.toByteArray().size}\t$htmlHash\n" +
                    "assets/index-1.js\t${js.toByteArray().size}\t$jsHash\n",
            )
            assertTrue(SingBoxDashboardAssets.verifyInstalledDir(dir, manifest, "100:1"))
            assertFalse(SingBoxDashboardAssets.verifyInstalledDir(dir, manifest, "200:2"))

            // Same-size corruption (all-zero bytes of identical length) must fail SHA-256 verification.
            jsFile.writeBytes(ByteArray(js.toByteArray().size))
            assertFalse(SingBoxDashboardAssets.verifyInstalledDir(dir, manifest, "100:1"))

            // Deleting the main JS asset must fail verification even when index.html and stamp exist.
            jsFile.delete()
            assertFalse(SingBoxDashboardAssets.verifyInstalledDir(dir, manifest, "100:1"))

            // Restore asset, then verify .etag presence fails check.
            jsFile.writeText(js)
            assertTrue(SingBoxDashboardAssets.verifyInstalledDir(dir, manifest, "100:1"))
            File(dir, ".etag").writeText("etag")
            assertFalse(SingBoxDashboardAssets.verifyInstalledDir(dir, manifest, "100:1"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun panelOriginMatchesGoldenCrossPlatformMatrix() {
        val cases = listOf(
            "https://[2001:0db8::1]:8443/a" to "https://[2001:db8::1]:8443",
            "https://[0:0:0:0:0:0:0:1]" to "https://[::1]",
            "https://panel.example/%zz" to null,
            "https://panel.123" to null,
            "https://d.metacubex.one" to "https://d.metacubex.one",
            "https://[::ffff:192.0.2.1]:8443/a" to "https://[::ffff:c000:201]:8443",
            "https://[::ffff:c000:201]/" to "https://[::ffff:c000:201]",
            "https://[127.0.0.1]/" to null,
            "https://[panel.example]/" to null,
            "https://panel.example:000443/" to null,
            "https://panel.example:00443/" to null,
            "https://[2001:db8::192.0.2.9]/" to "https://[2001:db8::c000:209]",
            "https://0x7f000001/" to null,
            "https://panel.0x1/" to null,
            "https://0177.0.0.1/" to null,
            "https://127.1/" to null,
            "https://2130706433/" to null,
            "http://localhost:80/ui" to "http://localhost",
            "https://d.metacubex.one:443/path" to "https://d.metacubex.one",
        )
        for ((input, want) in cases) {
            assertEquals("origin mismatch for $input", want, ExternalControllerSettings.canonicalPanelOrigin(input))
            assertEquals("validity mismatch for $input", want != null, ExternalControllerSettings.isValidPanelUrl(input))
        }
    }

    @Test
    fun structuredOverrideHandlesMalformedTypesAndAllowsUdpSamePort() {
        val malformed = listOf(
            """{"enabled":true,"jsonMergePatch":{"inbounds":[]}}""",
            """{"enabled":{},"jsonMergePatch":"{}"}""",
        )
        malformed.forEach { json ->
            assertFalse(ExternalControllerSettings.overrideHasPortConflict(json, 9091, isNative = true))
            assertFalse(ExternalControllerSettings.overrideDeclaresSameKindPort(json, 9091, isNative = true))
            assertNotNull(ExternalControllerSettings.validateOverrideStructure(json))
        }

        // Pure UDP inbound on same port number must NOT conflict with TCP controller.
        val samePortUdp = """{"inbounds":[{"type":"direct","listen":"127.0.0.1","network":"udp","listen_port":9091}]}"""
        assertFalse(ExternalControllerSettings.overrideHasPortConflict(samePortUdp, 9091, isNative = true))
        assertFalse(ExternalControllerSettings.overrideHasPortConflict(samePortUdp, 9091, isNative = false))

        // Specific non-loopback IPv4 TCP inbound must NOT conflict with 127.0.0.1 controller.
        val otherIpTcp = """{"inbounds":[{"type":"mixed","listen":"192.168.1.5","listen_port":9091}]}"""
        assertFalse(ExternalControllerSettings.overrideHasPortConflict(otherIpTcp, 9091, isNative = true))

        // Wildcard 0.0.0.0 or :: TCP inbound MUST conflict with 127.0.0.1 controller.
        val wildcardTcp = """{"inbounds":[{"type":"mixed","listen":"0.0.0.0","listen_port":9091}]}"""
        assertTrue(ExternalControllerSettings.overrideHasPortConflict(wildcardTcp, 9091, isNative = true))

        // Compiled effective config conflict check (Clash managed + override native API on same port).
        val compiledWithNative = """{"services":[{"type":"api","listen":"127.0.0.1","listen_port":9090}]}"""
        val managedClash = ExternalControllerSettings(enabled = true, port = 9090, secret = "aaaaaaaa")
        assertNotNull(ExternalControllerSettings.configEffectiveConflictError(compiledWithNative, managedClash))
        assertNull(ExternalControllerSettings.configEffectiveConflictError(samePortUdp, managedClash.copy(port = 9091)))
    }

    @Test
    fun unifiedCandidateValidationMatchesPreviewAndSaveAcrossModes() {
        // 1. Custom service colliding with generated mixed-in (2080) must be rejected identically
        //    whether managed Clash API is on 9090 or disabled.
        val mixedServices = """"services":[{"type":"api","listen":"127.0.0.1","listen_port":2080,"secret":"review-only"}]"""
        val mixedBase = """"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":2080}]"""
        val overrideMixedConflict = buildJsonObject {
            put("enabled", true)
            put("jsonMergePatch", "{$mixedServices}")
        }.toString()
        val compiledMixedConflict = "{$mixedBase,$mixedServices}"
        val clashOn9090 = ExternalControllerSettings(enabled = true, port = 9090, secret = "aaaaaaaa")
        val settingsPolicyOn = AppSettings(
            mixedPort = 2080,
            policyGroupsEnabled = true,
            overrideJson = overrideMixedConflict,
            externalController = clashOn9090,
        )
        val mixedErr = ExternalControllerSettings.validateCandidateConfig(settingsPolicyOn, compiledMixedConflict)
        assertNotNull("Custom service vs generated mixed-in must fail unified validation", mixedErr)
        assertTrue("Expected port 2080 conflict error, got: $mixedErr", mixedErr!!.contains("2080"))

        // 2. Managed Clash (9090) replaces custom clash_api (9091), so managed Native (9091)
        //    has ZERO conflict and must be accepted identically by preview and save.
        val customClashPatch = """{"experimental":{"clash_api":{"external_controller":"127.0.0.1:9091"}}}"""
        val overrideCustomClash = """{"enabled":true,"jsonMergePatch":"{\"experimental\":{\"clash_api\":{\"external_controller\":\"127.0.0.1:9091\"}}}"}"""
        val bothManaged = ExternalControllerSettings(
            enabled = true,
            port = 9090,
            secret = "test-clash-key",
            native = NativeApiSettings(enabled = true, port = 9091, secret = "test-native-key"),
        )
        val settingsReplaced = AppSettings(
            mixedPort = 2080,
            policyGroupsEnabled = true,
            overrideJson = overrideCustomClash,
            externalController = bothManaged,
        )
        assertNull(
            "Managed Clash takeover of custom clash_api must be allowed alongside managed Native",
            ExternalControllerSettings.validateCandidateConfig(settingsReplaced, customClashPatch),
        )

        // 3. Policy groups OFF: saving dormant valid override against clean base config succeeds;
        //    re-enabling policy groups activates merged config and rejects conflict.
        val baseOnly = """{"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":2080}]}"""
        val settingsPolicyOff = settingsPolicyOn.copy(policyGroupsEnabled = false)
        assertNull(
            "Dormant override when policy groups are OFF must be accepted against clean base",
            ExternalControllerSettings.validateCandidateConfig(settingsPolicyOff, baseOnly),
        )
        assertNotNull(
            "Re-enabling policy groups with conflicting merged config must be rejected",
            ExternalControllerSettings.validateCandidateConfig(settingsPolicyOn, compiledMixedConflict),
        )
    }

    @Test
    fun strictOverrideBooleanValidationMatchesGoJsonDecoding() {
        // Go encoding/json into bool accepts JSON true, false, null, or omitted; rejects strings/numbers/objects/arrays.
        assertNull(ExternalControllerSettings.validateOverrideStructure("""{"enabled":true,"jsonMergePatch":"{}"}"""))
        assertNull(ExternalControllerSettings.validateOverrideStructure("""{"enabled":false,"jsonMergePatch":"{}"}"""))
        assertNull(ExternalControllerSettings.validateOverrideStructure("""{"enabled":null,"jsonMergePatch":"{}"}"""))
        assertNull(ExternalControllerSettings.validateOverrideStructure("""{"jsonMergePatch":"{}"}"""))

        listOf(
            """{"enabled":"true","jsonMergePatch":"{}"}""",
            """{"enabled":"false","jsonMergePatch":"{}"}""",
            """{"enabled":TRUE,"jsonMergePatch":"{}"}""",
            """{"enabled":False,"jsonMergePatch":"{}"}""",
            """{"enabled":tRuE,"jsonMergePatch":"{}"}""",
            """{"enabled":1,"jsonMergePatch":"{}"}""",
            """{"enabled":{},"jsonMergePatch":"{}"}""",
            """{"enabled":[],"jsonMergePatch":"{}"}""",
        ).forEach { bad ->
            assertNotNull("Must reject non-boolean enabled in $bad", ExternalControllerSettings.validateOverrideStructure(bad))
        }
    }

    @Test
    fun dashboardScrubScriptContainsExactOriginAndEntryGuards() {
        val script = com.hacrubin.hacbox.ui.screens.buildDashboardScrubScript(
            expectedOrigin = "http://127.0.0.1:9091",
            installLifecycleHooks = true,
        )
        assertTrue(script.contains("http://127.0.0.1:9091"))
        assertTrue(script.contains("sing-box-dashboard.servers"))
        assertTrue(script.contains("sing-box-dashboard.server"))
        assertTrue(script.contains("Storage.prototype.setItem"))
        assertTrue(script.contains("__hacboxStorageGuarded"))
        assertTrue(script.contains("pagehide"))
        assertTrue(script.contains("beforeunload"))
        assertTrue(script.contains("visibilitychange"))
    }

    @Test
    fun awaitControllerReloadRejectsDegradedEndpointAndConfirmsLiveOrigin() = runBlocking {
        // Case 1: VPN succeeded with native API only while Clash API degraded to inactive.
        val degradedStatus = MutableStateFlow(
            ActiveControllerStatus(
                clashActive = false,
                clashPort = 0,
                clashPanelOrigin = "",
                nativeActive = true,
                nativePort = 9091,
                settingsRevision = 5L,
                runEpoch = 4L,
                warning = "Clash API disabled for this session",
            ),
        )
        val runningState = MutableStateFlow(CoreState.RUNNING)
        val clashExpectation = ControllerExpectation(
            kind = ControllerEndpointKind.CLASH,
            port = 9090,
            panelOrigin = "https://panel.example",
        )
        assertEquals(
            ControllerApplyOutcome.DEGRADED_OR_FAILED,
            awaitControllerReloadOutcome(
                activeControllerStatusFlow = degradedStatus,
                coreStateFlow = runningState,
                startEpoch = 3L,
                targetRevision = 5L,
                expectation = clashExpectation,
                timeoutMs = 500L,
            ),
        )

        // Case 2: Clash active on right port, but stale panel origin -> must fail confirmation.
        val wrongOriginStatus = MutableStateFlow(
            ActiveControllerStatus(
                clashActive = true,
                clashPort = 9090,
                clashPanelOrigin = "https://old.example",
                settingsRevision = 5L,
                runEpoch = 4L,
            ),
        )
        assertEquals(
            ControllerApplyOutcome.DEGRADED_OR_FAILED,
            awaitControllerReloadOutcome(
                activeControllerStatusFlow = wrongOriginStatus,
                coreStateFlow = runningState,
                startEpoch = 3L,
                targetRevision = 5L,
                expectation = clashExpectation,
                timeoutMs = 500L,
            ),
        )

        // Case 3: Stale settingsRevision (< targetRevision) -> must time out as DEGRADED_OR_FAILED.
        val staleRevStatus = MutableStateFlow(
            ActiveControllerStatus(
                clashActive = true,
                clashPort = 9090,
                clashPanelOrigin = "https://panel.example",
                settingsRevision = 4L,
                runEpoch = 4L,
            ),
        )
        assertEquals(
            ControllerApplyOutcome.DEGRADED_OR_FAILED,
            awaitControllerReloadOutcome(
                activeControllerStatusFlow = staleRevStatus,
                coreStateFlow = runningState,
                startEpoch = 3L,
                targetRevision = 5L,
                expectation = clashExpectation,
                timeoutMs = 150L,
            ),
        )

        // Case 4: Live Clash + matching port + matching canonical origin + revision >= target -> APPLIED_LIVE.
        val liveStatus = MutableStateFlow(
            ActiveControllerStatus(
                clashActive = true,
                clashPort = 9090,
                clashPanelOrigin = "https://panel.example",
                settingsRevision = 5L,
                runEpoch = 4L,
            ),
        )
        assertEquals(
            ControllerApplyOutcome.APPLIED_LIVE,
            awaitControllerReloadOutcome(
                activeControllerStatusFlow = liveStatus,
                coreStateFlow = runningState,
                startEpoch = 3L,
                targetRevision = 5L,
                expectation = clashExpectation,
                timeoutMs = 500L,
            ),
        )
    }

    @Test
    fun rollbackStatusSettlesImmediatelyAsFailedWithoutConfirmingOldCredential() = runBlocking {
        // Simulates changing secret at rev 17 on port 9090 while core fails and rolls back
        // to lastGood (rev 16, still active on port 9090 with OLD secret).
        val rollbackStatus = MutableStateFlow(
            ActiveControllerStatus(
                clashActive = true,
                clashPort = 9090,
                clashPanelOrigin = "https://panel.example",
                settingsRevision = 16L,
                rejectedRevision = 17L,
                runEpoch = 5L,
                warning = "sing-box start failed: bind error",
            ),
        )
        val runningState = MutableStateFlow(CoreState.RUNNING)
        val clashExpectation = ControllerExpectation(
            kind = ControllerEndpointKind.CLASH,
            port = 9090,
            panelOrigin = "https://panel.example",
        )
        val startedNs = System.nanoTime()
        val credOutcome = awaitControllerReloadOutcome(
            activeControllerStatusFlow = rollbackStatus,
            coreStateFlow = runningState,
            startEpoch = 4L,
            targetRevision = 17L,
            expectation = clashExpectation,
            timeoutMs = 5_000L,
        )
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        assertEquals(ControllerApplyOutcome.DEGRADED_OR_FAILED, credOutcome)
        assertTrue("Rollback must settle immediately without waiting for timeout (took ${elapsedMs}ms)", elapsedMs < 1_000L)

        // Override-save waiter (expectation = null) must ALSO settle as DEGRADED_OR_FAILED on rollback.
        val overrideOutcome = awaitControllerReloadOutcome(
            activeControllerStatusFlow = rollbackStatus,
            coreStateFlow = runningState,
            startEpoch = 4L,
            targetRevision = 17L,
            expectation = null,
            timeoutMs = 5_000L,
        )
        assertEquals(ControllerApplyOutcome.DEGRADED_OR_FAILED, overrideOutcome)

        // Subsequent valid commit rev 18 succeeds cleanly.
        val nextLiveStatus = MutableStateFlow(
            ActiveControllerStatus(
                clashActive = true,
                clashPort = 9090,
                clashPanelOrigin = "https://panel.example",
                settingsRevision = 18L,
                rejectedRevision = 0L,
                runEpoch = 6L,
            ),
        )
        assertEquals(
            ControllerApplyOutcome.APPLIED_LIVE,
            awaitControllerReloadOutcome(
                activeControllerStatusFlow = nextLiveStatus,
                coreStateFlow = runningState,
                startEpoch = 5L,
                targetRevision = 18L,
                expectation = clashExpectation,
                timeoutMs = 500L,
            ),
        )
    }

    @Test
    fun effectiveSettingsConflictMatchesManagedReplacementDisableAndMixedPort() {
        val customClashOn9091 = buildJsonObject {
            put("enabled", true)
            put("jsonMergePatch", """{"experimental":{"clash_api":{"external_controller":"127.0.0.1:9091"}}}""")
        }.toString()

        // 1. Managed Clash (9090) ON replaces custom clash_api (9091), so enabling Managed Native (9091) is valid.
        val bothManaged = ExternalControllerSettings(
            enabled = true,
            port = 9090,
            secret = "clash-secret",
            native = NativeApiSettings(enabled = true, port = 9091, secret = "native-secret"),
        )
        assertNull(
            "Managed Clash replaces custom clash_api:9091, so Native:9091 must be allowed",
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = customClashOn9091,
                policyGroupsEnabled = true,
                mixedPort = 2080,
                allowLan = false,
                external = bothManaged,
            ),
        )

        // 2. Disabling Managed Clash while Managed Native (9091) stays ON re-exposes custom clash_api:9091 -> MUST reject.
        val clashDisabledNativeOn = bothManaged.copy(enabled = false)
        assertNotNull(
            "Disabling Managed Clash re-exposes custom clash_api:9091 colliding with Native:9091",
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = customClashOn9091,
                policyGroupsEnabled = true,
                mixedPort = 2080,
                allowLan = false,
                external = clashDisabledNativeOn,
            ),
        )

        // 3. Editing mixedPort to collide with custom override api service MUST reject when policyGroupsEnabled=true.
        val customApiOn2081 = buildJsonObject {
            put("enabled", true)
            put("jsonMergePatch", """{"services":[{"type":"api","listen":"127.0.0.1","listen_port":2081,"secret":"review-only"}]}""")
        }.toString()
        assertNotNull(
            "mixedPort colliding with custom override service must be rejected",
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = customApiOn2081,
                policyGroupsEnabled = true,
                mixedPort = 2081,
                allowLan = false,
                external = ExternalControllerSettings(),
            ),
        )
        assertNull(
            "Dormant override when policyGroupsEnabled=false must not block mixedPort",
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = customApiOn2081,
                policyGroupsEnabled = false,
                mixedPort = 2081,
                allowLan = false,
                external = ExternalControllerSettings(),
            ),
        )

        // 4. Enabling allowLan (0.0.0.0) colliding with non-loopback override inbound on mixedPort MUST reject.
        val lanInboundOn2080 = buildJsonObject {
            put("enabled", true)
            put("jsonMergePatch", """{"inbounds":[{"type":"socks","listen":"192.168.1.5","listen_port":2080}]}""")
        }.toString()
        assertNull(
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = lanInboundOn2080,
                policyGroupsEnabled = true,
                mixedPort = 2080,
                allowLan = false,
                external = ExternalControllerSettings(),
            ),
        )
        assertNotNull(
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = lanInboundOn2080,
                policyGroupsEnabled = true,
                mixedPort = 2080,
                allowLan = true,
                external = ExternalControllerSettings(),
            ),
        )
    }

    @Test
    fun clashCustomHostNormalizationConflictAndFallback() {
        assertEquals("127.0.0.1", ExternalControllerSettings.normalizeHost(""))
        assertEquals("127.0.0.1", ExternalControllerSettings.normalizeHost("localhost"))
        assertEquals("0.0.0.0", ExternalControllerSettings.normalizeHost("0.0.0.0"))
        assertEquals("::1", ExternalControllerSettings.normalizeHost("[0:0:0:0:0:0:0:1]"))
        assertEquals("::", ExternalControllerSettings.normalizeHost("::"))
        assertEquals("127.0.0.1", ExternalControllerSettings.normalizeHost("::ffff:127.0.0.1"))
        assertNull(ExternalControllerSettings.normalizeHost("example.com"))
        assertNull(ExternalControllerSettings.normalizeHost("127.0.0.1:9090"))
        assertNull(ExternalControllerSettings.normalizeHost("[127.0.0.1]"))
        assertNull(ExternalControllerSettings.normalizeHost("fe80::1%eth0"))

        val ipv6Clash = ExternalControllerSettings(
            enabled = true,
            host = "::1",
            port = 9090,
            secret = "aaaaaaaa",
            native = NativeApiSettings(enabled = true, port = 9090, secret = "bbbbbbbb"),
        )
        assertEquals("[::1]:9090", ipv6Clash.address)
        assertEquals("http://[::1]:9090", ipv6Clash.localOrigin)
        // [::1]:9090 (IPv6 loopback) does not overlap 127.0.0.1:9090 (IPv4 loopback)
        assertNull(
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = "",
                policyGroupsEnabled = false,
                mixedPort = 2080,
                allowLan = false,
                external = ipv6Clash,
            ),
        )
        assertTrue(ipv6Clash.withoutConflictingPort(2080).enabled)
        assertTrue(ipv6Clash.withoutConflictingPort(2080).native.enabled)

        // 0.0.0.0:9090 overlaps 127.0.0.1:9090 and maps LocalOrigin to http://127.0.0.1:9090
        val anyV4Clash = ipv6Clash.copy(host = "0.0.0.0")
        assertEquals("0.0.0.0:9090", anyV4Clash.address)
        assertEquals("http://127.0.0.1:9090", anyV4Clash.localOrigin)
        assertNotNull(
            ExternalControllerSettings.effectiveSettingsConflictError(
                overrideJson = "",
                policyGroupsEnabled = false,
                mixedPort = 2080,
                allowLan = false,
                external = anyV4Clash,
            ),
        )
        val plan = ExternalControllerSettings.buildFallbackPlan(
            anyV4Clash.copy(native = NativeApiSettings(enabled = true, port = 9091, secret = "bbbbbbbb")),
            "listen tcp4 0.0.0.0:9090: bind: address already in use",
        )
        assertEquals(2, plan.size)
        assertFalse(plan[0].enabled)
        assertTrue(plan[0].suppressCustom)
        assertTrue(plan[0].native.enabled)
        assertFalse(plan[0].native.suppressCustom)
        assertFalse(plan[1].hasAnyEnabled)
        assertTrue(plan[1].suppressCustom)
        assertTrue(plan[1].native.suppressCustom)
        assertEquals(9091, plan[1].native.port)

        val status = ActiveControllerStatus(
            clashActive = true,
            clashHost = "0.0.0.0",
            clashPort = 9090,
            settingsRevision = 5L,
            runEpoch = 2L,
        )
        assertEquals(
            ControllerApplyOutcome.APPLIED_LIVE,
            evaluateControllerReloadOutcome(
                status = status,
                state = CoreState.RUNNING,
                startEpoch = 1L,
                targetRevision = 5L,
                expectation = ControllerExpectation(ControllerEndpointKind.CLASH, port = 9090, host = "0.0.0.0"),
            ),
        )
        assertEquals(
            ControllerApplyOutcome.DEGRADED_OR_FAILED,
            evaluateControllerReloadOutcome(
                status = status,
                state = CoreState.RUNNING,
                startEpoch = 1L,
                targetRevision = 5L,
                expectation = ControllerExpectation(ControllerEndpointKind.CLASH, port = 9090, host = "127.0.0.1"),
            ),
        )
    }
}
