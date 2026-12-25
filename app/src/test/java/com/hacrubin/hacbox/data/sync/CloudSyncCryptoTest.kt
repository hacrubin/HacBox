package com.hacrubin.hacbox.data.sync

import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.GroupType
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CloudSyncCryptoTest {

    @Test
    fun encryptedEnvelopeRoundTripAndCrossPlatformPreservation() {
        val localSettings = AppSettings(
            outboundMode = OutboundMode.GLOBAL,
            mixedPort = 2080,
            remoteDns = "https://8.8.8.8/dns-query",
            perAppEnabled = true,
            perAppBypassMode = false,
            perAppPackages = setOf("com.example.chat", "com.example.browser"),
            webdavUrl = "https://dav.local/hacbox",
            webdavPassword = "local-secret-must-not-leak",
        )
        val groups = listOf(
            ProxyGroupEntity(
                id = 10L,
                name = "Airport",
                type = GroupType.SUBSCRIPTION.name,
                subscriptionUrl = "https://sub.example.com/clash",
                autoUpdate = true,
                autoUpdateIntervalHours = 12,
                expireTimestampMs = 1800000000000L,
                orderIndex = 0,
            ),
        )
        val cfg = ProxyConfig(
            protocol = ProxyProtocol.VLESS,
            server = "edge.example.com",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555",
            tlsEnabled = true,
            realityEnabled = true,
            realityPublicKey = "pub-key",
        )
        val profiles = listOf(
            ProxyProfileEntity(
                id = 100L,
                groupId = 10L,
                name = "JP-01",
                protocol = ProxyProtocol.VLESS.name,
                server = cfg.server,
                serverPort = cfg.serverPort,
                configJson = CloudSyncCompactJson.encodeToString(ProxyConfig.serializer(), cfg),
                orderIndex = 0,
            ),
        )
        val rules = listOf(
            RoutingRuleEntity(
                id = 5L,
                name = "Direct CN",
                enabled = true,
                orderIndex = 0,
                ruleSets = "geosite-cn, geoip-cn",
                packages = "com.tencent.mm",
                outbound = "direct",
            ),
        )
        val existingWindowsSnap = mapOf(
            "windows" to buildJsonObject {
                put("perAppEnabled", JsonPrimitive(true))
                put("perAppBypassMode", JsonPrimitive(false))
            },
        )
        val payload = CloudSyncMapper.buildPayload(
            settings = localSettings,
            groups = groups,
            profiles = profiles,
            rules = rules,
            deviceName = "Pixel 9",
            existingSnapshots = existingWindowsSnap,
            nowMs = 1770000000000L,
        )

        val encryptedBytes = CloudSyncCrypto.encodeEnvelope(payload, "correct-horse-battery")
        val rawStr = encryptedBytes.toString(Charsets.UTF_8)
        // Sensitive sync credentials & node UUID must never appear in plaintext in encrypted envelope
        assertFalse(rawStr.contains("local-secret-must-not-leak"))
        assertFalse(rawStr.contains("11111111-2222-3333-4444-555555555555"))

        val meta = CloudSyncCrypto.parseRemoteMeta(encryptedBytes)
        assertTrue(meta.exists)
        assertTrue(meta.encrypted)
        assertEquals("Pixel 9", meta.deviceName)
        assertEquals("android", meta.platform)
        assertEquals(1, meta.groupCount)
        assertEquals(1, meta.profileCount)
        assertEquals(1, meta.ruleCount)

        // Missing password rejected
        try {
            CloudSyncCrypto.decodeEnvelope(encryptedBytes, "")
            fail("Expected PASSWORD_REQUIRED")
        } catch (e: CloudSyncException) {
            assertEquals(CloudSyncErrorCode.PASSWORD_REQUIRED, e.code)
        }

        // Wrong password rejected
        try {
            CloudSyncCrypto.decodeEnvelope(encryptedBytes, "wrong-password")
            fail("Expected DECRYPT_FAILED")
        } catch (e: CloudSyncException) {
            assertEquals(CloudSyncErrorCode.DECRYPT_FAILED, e.code)
        }

        // Correct password restores full payload & Windows snapshot untouched
        val decoded = CloudSyncCrypto.decodeEnvelope(encryptedBytes, "correct-horse-battery")
        assertEquals(1, decoded.groups.size)
        assertEquals(12, decoded.groups[0].autoUpdateIntervalHr)
        assertEquals(-1L, decoded.groups[0].expireMs)
        assertEquals(-1, decoded.profiles[0].latencyMs)
        assertEquals("edge.example.com", decoded.profiles[0].config.server)
        assertEquals("com.tencent.mm", decoded.rules[0].packages)
        assertTrue(decoded.platformSnapshots.containsKey("windows"))
        assertTrue(decoded.platformSnapshots.containsKey("android"))

        // Merging into another Android device keeps local mixedPort and webdav credentials
        val otherLocal = AppSettings(
            mixedPort = 7890,
            webdavUrl = "https://other.dav/hacbox",
            webdavPassword = "other-password",
            perAppEnabled = false,
            perAppPackages = emptySet(),
        )
        val merged = CloudSyncMapper.mergePayloadIntoSettings(otherLocal, decoded)
        assertEquals(7890, merged.mixedPort)
        assertEquals("https://other.dav/hacbox", merged.webdavUrl)
        assertEquals("other-password", merged.webdavPassword)
        assertEquals(otherLocal.outboundMode, merged.outboundMode)
        assertEquals("https://8.8.8.8/dns-query", merged.remoteDns)
        assertTrue(merged.perAppEnabled)
        assertFalse(merged.perAppBypassMode)
        assertEquals(setOf("com.example.chat", "com.example.browser"), merged.perAppPackages)
    }

    @Test
    fun desktopWireFormatCompatibilityAndDesktopProcessRuleFiltering() {
        // Simulates a plaintext envelope produced by Go core-daemon (Windows)
        val desktopJson = """
            {
              "schemaVersion": 1,
              "encrypted": false,
              "updatedAtMs": 1775000000000,
              "deviceName": "WORKSTATION-WIN",
              "platform": "windows",
              "groupCount": 1,
              "profileCount": 1,
              "ruleCount": 2,
              "payload": {
                "schemaVersion": 1,
                "updatedAtMs": 1775000000000,
                "deviceName": "WORKSTATION-WIN",
                "platform": "windows",
                "groups": [
                  {
                    "id": 1,
                    "name": "Main",
                    "type": "SUBSCRIPTION",
                    "subscriptionUrl": "https://example.com/sub",
                    "autoUpdate": true,
                    "autoUpdateIntervalHr": 6,
                    "lastUpdatedMs": 1774000000000,
                    "uploadBytes": 100,
                    "downloadBytes": 200,
                    "totalBytes": 1000,
                    "expireMs": 1900000000000,
                    "orderIndex": 0
                  }
                ],
                "profiles": [
                  {
                    "id": 2,
                    "groupId": 1,
                    "name": "SG-01",
                    "protocol": "TROJAN",
                    "config": {
                      "protocol": "TROJAN",
                      "server": "sg.example.com",
                      "serverPort": 443,
                      "password": "secret",
                      "tlsEnabled": true
                    },
                    "latencyMs": 42,
                    "orderIndex": 0,
                    "createdAt": 1770000000000,
                    "txBytes": 11,
                    "rxBytes": 22
                  }
                ],
                "rules": [
                  {
                    "id": 1,
                    "name": "Desktop Only IDE",
                    "enabled": true,
                    "orderIndex": 0,
                    "processNames": "Code.exe",
                    "outbound": "proxy"
                  },
                  {
                    "id": 2,
                    "name": "Google",
                    "enabled": true,
                    "orderIndex": 1,
                    "domainSuffixes": "google.com",
                    "outbound": "proxy"
                  }
                ],
                "sharedSettings": {
                  "outboundMode": "RULE",
                  "remoteDns": "https://dns.google/dns-query"
                },
                "platformSnapshots": {
                  "windows": {"perAppEnabled": true, "perAppBypassMode": false}
                }
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val decoded = CloudSyncCrypto.decodeEnvelope(desktopJson, "")
        assertEquals("WORKSTATION-WIN", decoded.deviceName)
        assertEquals("windows", decoded.platform)

        val groupEntity = CloudSyncMapper.fromSyncGroup(decoded.groups.first())
        assertEquals(6, groupEntity.autoUpdateIntervalHours)
        assertEquals(1900000000000L, groupEntity.expireTimestampMs)

        val profileEntity = CloudSyncMapper.fromSyncProfile(decoded.profiles.first())
        assertEquals("sg.example.com", profileEntity.server)
        assertEquals(11L, profileEntity.uplinkBytes)
        assertEquals(22L, profileEntity.downlinkBytes)

        // Desktop-only process rule should be skipped on Android Room DB import
        assertNull(CloudSyncMapper.fromSyncRuleOrNull(decoded.rules[0]))
        val androidRule = CloudSyncMapper.fromSyncRuleOrNull(decoded.rules[1])
        assertEquals("google.com", androidRule?.domainSuffixes)
        assertTrue(decoded.platformSnapshots["windows"] is JsonObject)
    }

    @Test
    fun webDavOkHttpVerbsWorkEndToEnd() {
        val files = ConcurrentHashMap<String, ByteArray>()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val input = s.getInputStream()
                    val headerBuf = StringBuilder()
                    var prev = -1
                    var matched = 0
                    while (true) {
                        val b = input.read()
                        if (b == -1) break
                        headerBuf.append(b.toChar())
                        if ((matched == 0 && b == '\r'.code) ||
                            (matched == 1 && b == '\n'.code) ||
                            (matched == 2 && b == '\r'.code) ||
                            (matched == 3 && b == '\n'.code)
                        ) {
                            matched++
                            if (matched == 4) break
                        } else {
                            matched = if (b == '\r'.code) 1 else 0
                        }
                        prev = b
                    }
                    val lines = headerBuf.toString().split("\r\n")
                    val reqParts = lines.firstOrNull().orEmpty().split(" ")
                    val method = reqParts.getOrNull(0).orEmpty()
                    val path = reqParts.getOrNull(1).orEmpty()
                    val contentLength = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                        ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                    val body = if (contentLength > 0) {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(buf, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        buf
                    } else {
                        ByteArray(0)
                    }

                    val out = s.getOutputStream()
                    when (method) {
                        "PROPFIND" -> {
                            out.write("HTTP/1.1 207 Multi-Status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        "MKCOL" -> {
                            out.write("HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        "PUT" -> {
                            files[path] = body
                            out.write("HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                        "GET" -> {
                            val data = files[path]
                            if (data == null) {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(data)
                            }
                        }
                    }
                    out.flush()
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val cfg = WebDavConfig(
                baseUrl = "http://127.0.0.1:$port/dav",
                username = "u",
                password = "p",
                fileName = "hacbox-sync-v1.json",
            )
            CloudSyncTransport.webDavTest(client, cfg)
            val sample = """{"schemaVersion":1,"encrypted":false}""".toByteArray(Charsets.UTF_8)
            CloudSyncTransport.webDavUpload(client, cfg, sample)
            val downloaded = CloudSyncTransport.webDavDownload(client, cfg)
            assertEquals(sample.toString(Charsets.UTF_8), downloaded.toString(Charsets.UTF_8))
        } finally {
            running.set(false)
            runCatching { server.close() }
        }
    }

    @Test
    fun groupRoutingProfileIdRoundTripsThroughSyncMapper() {
        val group = ProxyGroupEntity(
            id = 42L,
            name = "Work Sub",
            type = GroupType.SUBSCRIPTION.name,
            subscriptionUrl = "https://sub.example.com/work",
            routingProfileId = "rp-work-01",
        )
        val dto = CloudSyncMapper.toSyncGroup(group)
        assertEquals("rp-work-01", dto.routingProfileId)
        val restored = CloudSyncMapper.fromSyncGroup(dto)
        assertEquals("rp-work-01", restored.routingProfileId)
    }

    @Test
    fun subscriptionRuleOwnershipRoundTripsAcrossPlatforms() {
        // Android imported FULL_CONFIG rule (profileId="default", originGroupId>0) exports with userManaged=false.
        val imported = RoutingRuleEntity(
            id = 100L,
            name = "Old provider direct",
            enabled = true,
            domains = "demo.example",
            outbound = "direct",
            originGroupId = 7L,
            profileId = "default",
        )
        val importedDto = CloudSyncMapper.toSyncRule(imported)
        assertFalse(importedDto.userManaged)
        assertEquals("", importedDto.profileId)

        // Desktop manual quick rule (userManaged=true, profileId="default", originGroupId>0) maps to Android "__user__".
        val desktopManualDto = SyncRoutingRuleDto(
            id = 101L,
            name = "User override",
            enabled = true,
            domains = "demo.example",
            outbound = "block",
            originGroupId = 7L,
            profileId = "default",
            userManaged = true,
        )
        val androidManual = CloudSyncMapper.fromSyncRuleOrNull(desktopManualDto)!!
        assertEquals(RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID, androidManual.profileId)
        val reExported = CloudSyncMapper.toSyncRule(androidManual)
        assertTrue(reExported.userManaged)
        assertEquals(RoutingRuleEntity.USER_SUB_OVERRIDE_PROFILE_ID, reExported.profileId)

        // Composite desktop rules (processNames / processPaths / processPathRegexes + domains/ports)
        // must return null on Android so Android never broadens them locally and preserves them verbatim on push.
        for (composite in listOf(
            SyncRoutingRuleDto(id = 201L, name = "Proc+Domain", enabled = true, processNames = "demo.exe", domains = "api.example.org", outbound = "direct"),
            SyncRoutingRuleDto(id = 202L, name = "Path+Port", enabled = true, processPaths = "C:\\Tools\\demo.exe", ports = "443", outbound = "direct"),
            SyncRoutingRuleDto(id = 203L, name = "Regex+Suffix", enabled = true, processPathRegexes = ".*demo\\.exe$", domainSuffixes = "example.org", outbound = "block"),
        )) {
            assertNull("composite desktop rule ${composite.name} must not be broadened on Android", CloudSyncMapper.fromSyncRuleOrNull(composite))
        }

        // buildPayload must resolve ID collisions between newly created local rules and preserved desktop-only rules.
        val collidingLocal = RoutingRuleEntity(id = 11L, name = "Mobile", enabled = true, domains = "m.example.org", outbound = "direct")
        val preservedDesktop = SyncRoutingRuleDto(id = 11L, name = "Desktop", enabled = true, processNames = "demo.exe", domains = "d.example.org", outbound = "direct")
        val payload = CloudSyncMapper.buildPayload(
            settings = AppSettings(),
            groups = emptyList(),
            profiles = emptyList(),
            rules = listOf(collidingLocal),
            deviceName = "TestPhone",
            existingDesktopOnlyRules = listOf(preservedDesktop),
        )
        assertEquals(2, payload.rules.size)
        assertEquals(2, payload.rules.map { it.id }.toSet().size)
        assertEquals(11L, payload.rules.first { it.name == "Desktop" }.id)
    }
}
