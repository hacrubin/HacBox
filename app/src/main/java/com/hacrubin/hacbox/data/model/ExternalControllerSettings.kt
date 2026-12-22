package com.hacrubin.hacbox.data.model

import androidx.compose.runtime.Immutable
import java.security.SecureRandom
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Runtime truth reported by [com.hacrubin.hacbox.service.HacBoxVpnService] for the currently
 * running sing-box instance. UI gates secret injection, dashboard loading, and "Save & Open"
 * confirmations on this status, never solely on persisted [ExternalControllerSettings].
 */
@Immutable
data class ActiveControllerStatus(
    val clashActive: Boolean = false,
    val clashHost: String = "",
    val clashPort: Int = 0,
    val clashPanelOrigin: String = "",
    val nativeActive: Boolean = false,
    val nativePort: Int = 0,
    val nativeDashboardReady: Boolean = false,
    val settingsRevision: Long = 0L,
    val rejectedRevision: Long = 0L,
    val runEpoch: Long = 0L,
    val warning: String? = null,
)

enum class ControllerEndpointKind {
    CLASH,
    NATIVE,
}

data class ControllerExpectation(
    val kind: ControllerEndpointKind,
    val port: Int,
    val host: String? = null,
    val panelOrigin: String? = null,
    val requireDashboard: Boolean = false,
)

enum class ControllerApplyOutcome {
    APPLIED_LIVE,
    SAVED_STOPPED,
    DEGRADED_OR_FAILED,
}

fun evaluateControllerReloadOutcome(
    status: ActiveControllerStatus,
    state: CoreState,
    startEpoch: Long,
    targetRevision: Long,
    expectation: ControllerExpectation?,
): ControllerApplyOutcome {
    if (state != CoreState.RUNNING) return ControllerApplyOutcome.DEGRADED_OR_FAILED
    if (status.runEpoch <= startEpoch || status.settingsRevision < targetRevision) {
        return ControllerApplyOutcome.DEGRADED_OR_FAILED
    }
    if (expectation == null) return ControllerApplyOutcome.APPLIED_LIVE
    val matches = when (expectation.kind) {
        ControllerEndpointKind.CLASH ->
            status.clashActive &&
                status.clashPort == expectation.port &&
                (expectation.host == null || status.clashHost == expectation.host) &&
                (expectation.panelOrigin == null || status.clashPanelOrigin == expectation.panelOrigin)
        ControllerEndpointKind.NATIVE ->
            status.nativeActive &&
                status.nativePort == expectation.port &&
                (!expectation.requireDashboard || status.nativeDashboardReady)
    }
    return if (matches) ControllerApplyOutcome.APPLIED_LIVE else ControllerApplyOutcome.DEGRADED_OR_FAILED
}

suspend fun awaitControllerReloadOutcome(
    activeControllerStatusFlow: Flow<ActiveControllerStatus>,
    coreStateFlow: Flow<CoreState>,
    startEpoch: Long,
    targetRevision: Long,
    expectation: ControllerExpectation?,
    timeoutMs: Long = 6_000L,
): ControllerApplyOutcome {
    val settled = withTimeoutOrNull(timeoutMs) {
        combine(activeControllerStatusFlow, coreStateFlow) { ctrl, state -> ctrl to state }
            .first { (ctrl, state) ->
                state == CoreState.STOPPED ||
                    (
                        state == CoreState.RUNNING &&
                            ctrl.runEpoch > startEpoch &&
                            (ctrl.settingsRevision >= targetRevision || ctrl.rejectedRevision >= targetRevision)
                        )
            }
    } ?: return ControllerApplyOutcome.DEGRADED_OR_FAILED
    return evaluateControllerReloadOutcome(
        status = settled.first,
        state = settled.second,
        startEpoch = startEpoch,
        targetRevision = targetRevision,
        expectation = expectation,
    )
}

/** Local to this device. Passed to the running core separately from profile and preview JSON. */
@Immutable
@Serializable
data class ExternalControllerSettings(
    val enabled: Boolean = false,
    val host: String = DEFAULT_HOST,
    val port: Int = 9090,
    val secret: String = "",
    val panelUrl: String = DEFAULT_PANEL,
    val native: NativeApiSettings = NativeApiSettings(),
    val suppressCustom: Boolean = false,
) {
    val effectiveHost: String get() = normalizeHost(host) ?: DEFAULT_HOST
    val address: String get() = formatHostPort(effectiveHost, port)
    val localOrigin: String get() = localOriginFor(effectiveHost, port)
    val hasAnyEnabled: Boolean get() = enabled || native.enabled

    fun usesPort(value: Int): Boolean =
        (enabled && port == value) || (native.enabled && native.port == value)

    fun withSecret(): ExternalControllerSettings =
        if (enabled && secret.isBlank()) copy(secret = newSecret()) else this

    /**
     * Disables only endpoints that collide with [mixedPort] or with each other,
     * preserving saved secrets, hosts, ports, and panel URLs.
     */
    fun withoutConflictingPort(mixedPort: Int): ExternalControllerSettings {
        val clashOk = !enabled || (
            normalizeHost(host) != null &&
                port in 1024..65535 &&
                port != mixedPort &&
                isValidSecret(secret) &&
                isValidPanelUrl(panelUrl)
            )
        val nextClashEnabled = enabled && clashOk
        val nativeOk = !native.enabled || (
            native.port in 1024..65535 &&
                native.port != mixedPort &&
                !(nextClashEnabled && native.port == port && listenAddrOverlapsLoopbackV4(effectiveHost, true)) &&
                isValidSecret(native.secret)
            )
        return copy(
            enabled = nextClashEnabled,
            native = native.copy(enabled = native.enabled && nativeOk),
        )
    }

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PANEL = "https://d.metacubex.one"
        const val DASHBOARD_PATH = "sb-dashboard"

        private val random = SecureRandom()
        private val secretPattern = Regex("[!-~]{8,128}")
        private val labelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val allDigitsPattern = Regex("^\\d+$")
        private val hexNumberPattern = Regex("^0[xX][0-9a-fA-F]*$")
        private val strictIpv4PartPattern = Regex("^(0|[1-9]\\d{0,2})$")
        private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private val strictJson = Json { ignoreUnknownKeys = true; isLenient = false }

        private fun JsonElement?.strictBooleanOrNull(): Boolean? {
            val prim = this as? JsonPrimitive ?: return null
            if (prim.isString) return null
            return when (prim.content) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }

        fun newSecret(): String = ByteArray(16).also(random::nextBytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        fun isValidSecret(value: String): Boolean = secretPattern.matches(value)

        /**
         * Validates and canonicalizes a Clash API listen host with exact parity against
         * Go `controller.NormalizeHost` and Desktop `normalizeControllerHost`.
         * Blank or `localhost` defaults to `127.0.0.1`; IPv4 and IPv6 literals (with or without
         * brackets, no zone ID) are accepted; IPv4-mapped IPv6 addresses unmap to IPv4.
         */
        fun normalizeHost(raw: String): String? {
            var trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.equals("localhost", ignoreCase = true)) {
                return DEFAULT_HOST
            }
            var bracketed = false
            if (trimmed.startsWith('[') || trimmed.endsWith(']')) {
                if (trimmed.length < 3 || !trimmed.startsWith('[') || !trimmed.endsWith(']')) {
                    return null
                }
                trimmed = trimmed.substring(1, trimmed.length - 1)
                bracketed = true
            }
            if (':' in trimmed) {
                val v6 = canonicalizeIpv6(trimmed) ?: return null
                if (v6.startsWith("::ffff:")) {
                    val tail = v6.removePrefix("::ffff:").split(':')
                    if (tail.size == 2) {
                        val hi = tail[0].toIntOrNull(16)
                        val lo = tail[1].toIntOrNull(16)
                        if (hi != null && lo != null) {
                            return "${(hi shr 8) and 0xff}.${hi and 0xff}.${(lo shr 8) and 0xff}.${lo and 0xff}"
                        }
                    }
                }
                return v6
            }
            if (bracketed) return null
            return if (isStrictIpv4(trimmed)) trimmed else null
        }

        fun formatHostPort(host: String, port: Int): String =
            if (':' in host) "[$host]:$port" else "$host:$port"

        fun localOriginFor(host: String, port: Int): String {
            val effective = normalizeHost(host) ?: DEFAULT_HOST
            val connectHost = when (effective) {
                "0.0.0.0" -> DEFAULT_HOST
                "::" -> "::1"
                else -> effective
            }
            return "http://${formatHostPort(connectHost, port)}"
        }

        fun addressesOverlap(a: String, b: String): Boolean =
            listenAddrOverlaps(a, true, b, true)

        fun isValidPanelUrl(value: String): Boolean =
            if (value.isEmpty()) true else canonicalPanelOrigin(value) != null

        /**
         * Canonicalizes a panel URL into `scheme://host[:port]` with exact parity against
         * Go `controller.panelOrigin` and Desktop `isValidPanelUrl`:
         * - Rejects queries, fragments, backslashes, whitespace, and malformed `%XX` escapes
         * - Rejects userinfo, zones, trailing `:`, port 0 / >65535, and all-numeric TLDs
         * - Accepts & RFC-5952-canonicalizes bracketed IPv6 literals (e.g. `[2001:0db8::1]` -> `[2001:db8::1]`)
         * - Allows `https://` or loopback `http://` (`localhost`, `127.0.0.1`, canonical `[::1]`)
         */
        fun canonicalPanelOrigin(value: String): String? {
            if (value.isEmpty()) return null
            if (value.any { it == '?' || it == '#' || it == '\\' || it.isWhitespace() }) return null
            if (hasInvalidPercentEscape(value)) return null

            val schemeSep = value.indexOf("://")
            if (schemeSep <= 0) return null
            val scheme = value.substring(0, schemeSep).lowercase()
            if (scheme != "http" && scheme != "https") return null

            val rest = value.substring(schemeSep + 3)
            val slashIdx = rest.indexOf('/')
            val authority = if (slashIdx == -1) rest else rest.substring(0, slashIdx)
            if (authority.isEmpty() || '@' in authority || '%' in authority || authority.endsWith(':')) {
                return null
            }

            val rawHost: String
            val rawPort: String
            val isBracketedIpv6: Boolean
            if (authority.startsWith('[')) {
                val closeIdx = authority.indexOf(']')
                if (closeIdx <= 1) return null
                rawHost = authority.substring(1, closeIdx)
                val after = authority.substring(closeIdx + 1)
                if (after.isNotEmpty()) {
                    if (!after.startsWith(':')) return null
                    rawPort = after.substring(1)
                } else {
                    rawPort = ""
                }
                isBracketedIpv6 = true
            } else {
                if ('[' in authority || ']' in authority) return null
                val colonIdx = authority.indexOf(':')
                if (colonIdx != -1) {
                    if (authority.indexOf(':', colonIdx + 1) != -1) return null
                    rawHost = authority.substring(0, colonIdx)
                    rawPort = authority.substring(colonIdx + 1)
                } else {
                    rawHost = authority
                    rawPort = ""
                }
                if (rawHost.isEmpty()) return null
                isBracketedIpv6 = false
            }

            var portStr = ""
            if (rawPort.isNotEmpty()) {
                if (rawPort.length > 5 || rawPort.startsWith('0') || !allDigitsPattern.matches(rawPort)) return null
                val portNum = rawPort.toIntOrNull() ?: return null
                if (portNum !in 1..65535) return null
                if (!((scheme == "https" && portNum == 443) || (scheme == "http" && portNum == 80))) {
                    portStr = portNum.toString()
                }
            }

            val canonicalHost: String
            val isLoopback: Boolean
            if (isBracketedIpv6) {
                val parsedV6 = canonicalizeIpv6(rawHost) ?: return null
                canonicalHost = parsedV6
                isLoopback = parsedV6 == "::1"
            } else {
                val lowerHost = rawHost.lowercase()
                if (isStrictIpv4(lowerHost)) {
                    canonicalHost = lowerHost
                    isLoopback = lowerHost == "127.0.0.1"
                } else {
                    if (lowerHost.startsWith('.') || lowerHost.endsWith('.')) return null
                    val labels = lowerHost.split('.')
                    val lastLabel = labels.lastOrNull().orEmpty()
                    if (labels.isEmpty() || allDigitsPattern.matches(lastLabel) || hexNumberPattern.matches(lastLabel)) {
                        return null
                    }
                    if (labels.any { !labelPattern.matches(it) }) return null
                    canonicalHost = lowerHost
                    isLoopback = lowerHost == "localhost"
                }
            }

            if (scheme != "https" && !(scheme == "http" && isLoopback)) return null

            val hostPart = if (isBracketedIpv6) {
                if (portStr.isNotEmpty()) "[$canonicalHost]:$portStr" else "[$canonicalHost]"
            } else {
                if (portStr.isNotEmpty()) "$canonicalHost:$portStr" else canonicalHost
            }
            return "$scheme://$hostPart"
        }

        fun panelDisplayHost(value: String): String? {
            val origin = canonicalPanelOrigin(value) ?: return null
            val sep = origin.indexOf("://")
            return if (sep >= 0) origin.substring(sep + 3) else null
        }

        /**
         * Inspects an enabled [overrideJson]'s `jsonMergePatch` structurally so Clash API can only
         * take over a Clash API port (and sing-box API only a `services[type=api]` port), while
         * cross-API / other-service / TCP inbound collisions on overlapping loopback addresses are
         * explicitly detected. Pure UDP inbounds on the same port number are allowed.
         * Never throws on malformed or unexpected JSON field types.
         */
        fun overrideDeclaresSameKindPort(
            overrideJson: String,
            port: Int,
            isNative: Boolean,
            host: String = DEFAULT_HOST,
        ): Boolean {
            if (port !in 1..65535) return false
            val doc = extractConfigObject(overrideJson) ?: return false
            val listeners = collectDocTcpListeners(doc)
            return if (isNative) {
                listeners.any { it.kind == "api_service" && it.port == port && listenAddrOverlapsLoopbackV4(it.addr, it.emptyMeansLoopback) }
            } else {
                val targetHost = normalizeHost(host) ?: DEFAULT_HOST
                listeners.any { it.kind == "clash" && it.port == port && listenAddrOverlaps(it.addr, it.emptyMeansLoopback, targetHost, true) }
            }
        }

        fun overrideHasPortConflict(overrideJson: String, port: Int, isNative: Boolean): Boolean {
            if (port !in 1..65535) return false
            val doc = extractConfigObject(overrideJson) ?: return false
            val listeners = collectDocTcpListeners(doc)
            var nativeMatches = 0
            for (item in listeners) {
                if (item.port != port || !listenAddrOverlapsLoopbackV4(item.addr, item.emptyMeansLoopback)) {
                    continue
                }
                if (isNative) {
                    if (item.kind == "api_service") {
                        nativeMatches++
                        if (nativeMatches > 1) return true
                    } else {
                        return true
                    }
                } else {
                    if (item.kind != "clash") {
                        return true
                    }
                }
            }
            return false
        }

        /**
         * Validates override wrapper field types strictly (matching Go `override.Config`
         * `encoding/json` decoding: `enabled` must be a true JSON boolean or null/omitted,
         * never a string `"true"` or object; `jsonMergePatch` must be a JSON string containing
         * a JSON object, or null/omitted). Never throws.
         */
        fun validateOverrideStructure(overrideJson: String): String? {
            if (overrideJson.isBlank()) return null
            val wrapper = runCatching { strictJson.parseToJsonElement(overrideJson) as? JsonObject }.getOrNull()
                ?: return "Invalid override JSON object"
            if ("enabled" in wrapper) {
                val enabledElem = wrapper["enabled"]
                if (enabledElem !is JsonNull && enabledElem.strictBooleanOrNull() == null) {
                    return "Invalid override field: enabled must be a boolean"
                }
            }
            if ("jsonMergePatch" in wrapper) {
                val patchElem = wrapper["jsonMergePatch"]
                if (patchElem !is JsonNull) {
                    val prim = patchElem as? JsonPrimitive
                    if (prim == null || !prim.isString) {
                        return "Invalid override field: jsonMergePatch must be a JSON string"
                    }
                    val trimmed = prim.content.trim()
                    if (trimmed.isNotEmpty()) {
                        val parsed = runCatching { strictJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                        if (parsed == null) return "Invalid jsonMergePatch: must be a JSON object"
                    }
                }
            }
            return null
        }

        /**
         * Single source of truth shared by Preview, Override Save, and Policy-Groups Enable
         * to validate a candidate [AppSettings] together with its compiled runtime config
         * [compiledConfigJson] (with overrides applied when `policyGroupsEnabled` is true).
         *
         * Returns `null` when valid, or a descriptive error message when rejected.
         */
        fun validateCandidateConfig(
            candidateSettings: AppSettings,
            compiledConfigJson: String?,
        ): String? {
            validateOverrideStructure(candidateSettings.overrideJson)?.let { return it }
            if (compiledConfigJson.isNullOrBlank()) return null
            return configEffectiveConflictError(
                compiledConfigJson, candidateSettings.externalController, candidateSettings.remoteMcp.loopbackPort,
            )
        }

        /**
         * Evaluates effective TCP listener conflicts across `mixed-in` ([mixedPort], [allowLan]),
         * any enabled [overrideJson] `jsonMergePatch` (when [policyGroupsEnabled] is true), and
         * the candidate managed [external] controllers. Shares the exact same replacement and
         * address-overlap rules as [configEffectiveConflictError] so UI toggles (both ON and OFF),
         * port editors, and mixedPort/allowLan edits agree 100% with Preview, Save, and Go core.
         */
        fun effectiveSettingsConflictError(
            overrideJson: String,
            policyGroupsEnabled: Boolean,
            mixedPort: Int,
            allowLan: Boolean,
            external: ExternalControllerSettings,
            mcpPort: Int? = null,
        ): String? {
            if (external.enabled && external.native.enabled && external.port == external.native.port &&
                listenAddrOverlapsLoopbackV4(external.effectiveHost, true)
            ) {
                return "controller_port_busy:clash:${external.port}: external controllers cannot share a port"
            }
            val rawListeners = ArrayList<DocTcpListener>()
            if (mixedPort in 1..65535) {
                rawListeners.add(
                    DocTcpListener(
                        kind = "inbound",
                        addr = if (allowLan) "0.0.0.0" else "127.0.0.1",
                        emptyMeansLoopback = true,
                        port = mixedPort,
                    ),
                )
            }
            if (policyGroupsEnabled) {
                extractConfigObject(overrideJson)?.let { doc ->
                    rawListeners.addAll(collectDocTcpListeners(doc))
                }
            }
            return checkEffectiveListenerList(rawListeners, external, mcpPort)
        }

        /**
         * Checks all effective TCP listeners after applying managed [external] controllers on top
         * of a compiled sing-box [configJson] (mirroring Go `controller.CheckEffectiveConflicts`).
         */
        fun configEffectiveConflictError(
            configJson: String,
            external: ExternalControllerSettings,
            mcpPort: Int? = null,
        ): String? {
            if (external.enabled && external.native.enabled && external.port == external.native.port &&
                listenAddrOverlapsLoopbackV4(external.effectiveHost, true)
            ) {
                return "controller_port_busy:clash:${external.port}: external controllers cannot share a port"
            }
            val doc = runCatching { lenientJson.parseToJsonElement(configJson) as? JsonObject }.getOrNull()
                ?: return null
            return checkEffectiveListenerList(collectDocTcpListeners(doc), external, mcpPort)
        }

        private fun checkEffectiveListenerList(
            rawListeners: List<DocTcpListener>,
            external: ExternalControllerSettings,
            mcpPort: Int?,
        ): String? {
            val effective = ArrayList<DocTcpListener>(rawListeners.size + 3)
            if (mcpPort != null) {
                if (external.usesPort(mcpPort)) return "controller_port_busy:mcp:$mcpPort"
                effective.add(DocTcpListener(kind = "mcp", managed = true, addr = "127.0.0.1", emptyMeansLoopback = true, port = mcpPort))
            }
            if (external.enabled) {
                effective.add(DocTcpListener(kind = "clash", managed = true, addr = external.effectiveHost, emptyMeansLoopback = true, port = external.port))
            }
            if (external.native.enabled) {
                effective.add(DocTcpListener(kind = "native", managed = true, addr = "127.0.0.1", emptyMeansLoopback = true, port = external.native.port))
            }
            var replacedNative = false
            for (item in rawListeners) {
                if (item.kind == "clash" && external.enabled) continue
                if (
                    item.kind == "api_service" &&
                    external.native.enabled &&
                    !replacedNative &&
                    item.port == external.native.port &&
                    listenAddrOverlapsLoopbackV4(item.addr, item.emptyMeansLoopback)
                ) {
                    replacedNative = true
                    continue
                }
                effective.add(item)
            }
            for (i in 0 until effective.size) {
                for (j in i + 1 until effective.size) {
                    val a = effective[i]
                    val b = effective[j]
                    if (a.port != b.port) continue
                    if (!listenAddrOverlaps(a.addr, a.emptyMeansLoopback, b.addr, b.emptyMeansLoopback)) continue
                    if (a.managed) {
                        return "controller_port_busy:${a.kind}:${a.port}: port conflicts with ${b.kind} configuration"
                    }
                    if (b.managed) {
                        return "controller_port_busy:${b.kind}:${b.port}: port conflicts with ${a.kind} configuration"
                    }
                    return "tcp port ${a.port} conflicts between ${a.kind} and ${b.kind} configuration"
                }
            }
            return null
        }

        /**
         * Builds an ordered single-endpoint-first fallback sequence when libcore fails to start
         * due to an external controller error. Preserves whichever controller endpoint did not fail.
         */
        fun buildFallbackPlan(
            initial: ExternalControllerSettings,
            errorMessage: String,
        ): List<ExternalControllerSettings> {
            if (!initial.hasAnyEnabled) return emptyList()
            val msg = errorMessage.lowercase()
            val isControllerFailure = "external controller" in msg ||
                "clash" in msg ||
                "service/api" in msg ||
                "bind:" in msg ||
                "address already in use" in msg ||
                "invalid external" in msg
            if (!isControllerFailure) return emptyList()

            val disableBoth = initial.copy(
                enabled = false,
                suppressCustom = initial.enabled,
                native = initial.native.copy(
                    enabled = false,
                    suppressCustom = initial.native.enabled,
                ),
            )
            if (initial.enabled && initial.native.enabled) {
                val disableClashOnly = initial.copy(enabled = false, suppressCustom = true)
                val disableNativeOnly = initial.copy(
                    native = initial.native.copy(enabled = false, suppressCustom = true),
                )
                val blamesClash = "external controller" in msg ||
                    "clash" in msg ||
                    initial.address.lowercase() in msg ||
                    "127.0.0.1:${initial.port}" in msg
                val blamesNative = "service/api" in msg ||
                    "127.0.0.1:${initial.native.port}" in msg
                return when {
                    blamesClash && !blamesNative -> listOf(disableClashOnly, disableBoth)
                    blamesNative && !blamesClash -> listOf(disableNativeOnly, disableBoth)
                    else -> listOf(disableNativeOnly, disableClashOnly, disableBoth)
                }
            }
            return listOf(disableBoth)
        }

        private data class DocTcpListener(
            val kind: String,
            val managed: Boolean = false,
            val addr: String,
            val emptyMeansLoopback: Boolean,
            val port: Int,
        )

        private fun extractConfigObject(overrideJson: String): JsonObject? {
            if (overrideJson.isBlank()) return null
            val wrapper = runCatching { strictJson.parseToJsonElement(overrideJson) as? JsonObject }.getOrNull()
                ?: return null
            if ("jsonMergePatch" in wrapper || "enabled" in wrapper) {
                // Mirror Go override.Config: enabled must explicitly be boolean true to apply.
                if (wrapper["enabled"].strictBooleanOrNull() != true) return null
                val patchPrim = wrapper["jsonMergePatch"] as? JsonPrimitive ?: return null
                if (!patchPrim.isString) return null
                val rawPatch = patchPrim.content.trim()
                if (rawPatch.isEmpty()) return null
                return runCatching { strictJson.parseToJsonElement(rawPatch) as? JsonObject }.getOrNull()
            }
            return wrapper
        }

        private fun collectDocTcpListeners(doc: JsonObject): List<DocTcpListener> {
            val out = ArrayList<DocTcpListener>()
            val clashAddr = ((doc["experimental"] as? JsonObject)
                ?.get("clash_api") as? JsonObject)
                ?.get("external_controller")
                ?.let { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            parseHostAndPort(clashAddr)?.let { (host, port) ->
                out.add(DocTcpListener(kind = "clash", addr = host, emptyMeansLoopback = false, port = port))
            }
            (doc["services"] as? JsonArray)?.forEach { elem ->
                val svc = elem as? JsonObject ?: return@forEach
                val listenPort = (svc["listen_port"] as? JsonPrimitive)?.intOrNull ?: return@forEach
                if (listenPort !in 1..65535) return@forEach
                val listen = (svc["listen"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val type = (svc["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val kind = if (type.equals("api", ignoreCase = true)) "api_service" else "service"
                out.add(DocTcpListener(kind = kind, addr = listen, emptyMeansLoopback = true, port = listenPort))
            }
            (doc["inbounds"] as? JsonArray)?.forEach { elem ->
                val inb = elem as? JsonObject ?: return@forEach
                val listenPort = (inb["listen_port"] as? JsonPrimitive)?.intOrNull ?: return@forEach
                if (listenPort !in 1..65535 || !inboundListensTcp(inb)) return@forEach
                val listen = (inb["listen"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                out.add(DocTcpListener(kind = "inbound", addr = listen, emptyMeansLoopback = true, port = listenPort))
            }
            return out
        }

        private fun inboundListensTcp(inb: JsonObject): Boolean {
            val type = (inb["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            if (type == "tun" || type == "hysteria" || type == "hysteria2" || type == "tuic") {
                return false
            }
            val transportType = (inb["transport"] as? JsonObject)
                ?.get("type")
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            if (transportType == "quic") {
                return false
            }
            val netElem = inb["network"]
            if (netElem != null && netElem !is JsonNull) {
                when (netElem) {
                    is JsonPrimitive -> {
                        val single = netElem.contentOrNull?.trim()?.lowercase().orEmpty()
                        if (single.isNotEmpty() && single != "tcp") return false
                    }
                    is JsonArray -> {
                        val items = netElem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
                        if (items.isNotEmpty() && items.none { it == "tcp" }) return false
                    }
                    else -> Unit
                }
            }
            return true
        }

        private fun parseHostAndPort(addr: String): Pair<String, Int>? {
            val trimmed = addr.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith('[')) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx <= 1 || closeIdx + 1 >= trimmed.length || trimmed[closeIdx + 1] != ':') return null
                val host = trimmed.substring(1, closeIdx)
                val p = trimmed.substring(closeIdx + 2).toIntOrNull() ?: return null
                return if (p in 1..65535) host to p else null
            }
            val idx = trimmed.lastIndexOf(':')
            if (idx < 0 || idx == trimmed.lastIndex || trimmed.indexOf(':') != idx) return null
            val host = trimmed.substring(0, idx)
            val p = trimmed.substring(idx + 1).toIntOrNull() ?: return null
            return if (p in 1..65535) host to p else null
        }

        private enum class BindFamily { V4, V6 }
        private data class ParsedBindAddr(val family: BindFamily, val canonical: String, val unspecified: Boolean)

        private fun parseBindAddr(raw: String, emptyMeansLoopback: Boolean): ParsedBindAddr? {
            var trimmed = raw.trim()
            if (trimmed.length >= 2 && trimmed.startsWith('[') && trimmed.endsWith(']')) {
                trimmed = trimmed.substring(1, trimmed.length - 1)
            }
            if (trimmed.isEmpty()) {
                return if (emptyMeansLoopback) {
                    ParsedBindAddr(BindFamily.V4, "127.0.0.1", unspecified = false)
                } else {
                    ParsedBindAddr(BindFamily.V4, "0.0.0.0", unspecified = true)
                }
            }
            val lower = trimmed.lowercase()
            if (lower == "localhost") {
                return ParsedBindAddr(BindFamily.V4, "127.0.0.1", unspecified = false)
            }
            if (isStrictIpv4(lower)) {
                return ParsedBindAddr(BindFamily.V4, lower, unspecified = (lower == "0.0.0.0"))
            }
            val v6 = canonicalizeIpv6(lower) ?: return null
            // Unmap ::ffff:0:0/96 to IPv4 so ::ffff:127.0.0.1 / ::ffff:0.0.0.0 match IPv4 loopback/wildcard.
            if (v6.startsWith("::ffff:")) {
                val tail = v6.removePrefix("::ffff:").split(':')
                if (tail.size == 2) {
                    val hi = tail[0].toIntOrNull(16)
                    val lo = tail[1].toIntOrNull(16)
                    if (hi != null && lo != null) {
                        val v4 = "${(hi shr 8) and 0xff}.${hi and 0xff}.${(lo shr 8) and 0xff}.${lo and 0xff}"
                        return ParsedBindAddr(BindFamily.V4, v4, unspecified = (v4 == "0.0.0.0"))
                    }
                }
            }
            return ParsedBindAddr(BindFamily.V6, v6, unspecified = (v6 == "::"))
        }

        private fun listenAddrOverlaps(
            a: String,
            aEmptyLoopback: Boolean,
            b: String,
            bEmptyLoopback: Boolean,
        ): Boolean {
            val addrA = parseBindAddr(a, aEmptyLoopback) ?: return true
            val addrB = parseBindAddr(b, bEmptyLoopback) ?: return true
            if (addrA == addrB) return true
            if ((addrA.family == BindFamily.V6 && addrA.unspecified) || (addrB.family == BindFamily.V6 && addrB.unspecified)) {
                return true
            }
            if (addrA.family == BindFamily.V4 && addrB.family == BindFamily.V4 && (addrA.unspecified || addrB.unspecified)) {
                return true
            }
            return false
        }

        private fun listenAddrOverlapsLoopbackV4(raw: String, emptyMeansLoopback: Boolean): Boolean =
            listenAddrOverlaps(raw, emptyMeansLoopback, "127.0.0.1", true)

        private fun hasInvalidPercentEscape(raw: String): Boolean {
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '%') {
                    if (i + 2 >= raw.length || !isHexChar(raw[i + 1]) || !isHexChar(raw[i + 2])) {
                        return true
                    }
                    i += 3
                } else {
                    i++
                }
            }
            return false
        }

        private fun isHexChar(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun isStrictIpv4(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                strictIpv4PartPattern.matches(part) && (part.toIntOrNull() ?: -1) in 0..255
            }
        }

        private fun canonicalizeIpv6(input: String): String? {
            if (input.isEmpty() || ':' !in input || '%' in input) return null
            val dblIdx = input.indexOf("::")
            if (dblIdx != -1 && input.indexOf("::", dblIdx + 2) != -1) return null

            val leftPart = if (dblIdx == -1) input else input.substring(0, dblIdx)
            val rightPart = if (dblIdx == -1) "" else input.substring(dblIdx + 2)

            val leftGroups = parseIpv6Segment(leftPart, allowIpv4Suffix = (dblIdx == -1)) ?: return null
            val rightGroups = parseIpv6Segment(rightPart, allowIpv4Suffix = true) ?: return null

            val groups = IntArray(8)
            if (dblIdx == -1) {
                if (leftGroups.size != 8) return null
                for (i in 0 until 8) groups[i] = leftGroups[i]
            } else {
                val total = leftGroups.size + rightGroups.size
                if (total >= 8) return null
                for (i in leftGroups.indices) groups[i] = leftGroups[i]
                val offset = 8 - rightGroups.size
                for (i in rightGroups.indices) groups[offset + i] = rightGroups[i]
            }

            // RFC 5952: compress the longest run of >= 2 consecutive zero groups (leftmost wins ties).
            var bestStart = -1
            var bestLen = 1
            var curStart = -1
            for (i in 0 until 8) {
                if (groups[i] == 0) {
                    if (curStart == -1) curStart = i
                    val len = i - curStart + 1
                    if (len > bestLen) {
                        bestLen = len
                        bestStart = curStart
                    }
                } else {
                    curStart = -1
                }
            }

            val sb = StringBuilder(39)
            var i = 0
            while (i < 8) {
                if (i == bestStart) {
                    sb.append("::")
                    i += bestLen
                    continue
                }
                if (i > 0 && i != bestStart + bestLen) {
                    sb.append(':')
                }
                sb.append(groups[i].toString(16))
                i++
            }
            return sb.toString()
        }

        private fun parseIpv6Segment(segment: String, allowIpv4Suffix: Boolean): List<Int>? {
            if (segment.isEmpty()) return emptyList()
            val tokens = segment.split(':')
            val out = ArrayList<Int>(tokens.size + 1)
            for ((idx, tok) in tokens.withIndex()) {
                if (tok.isEmpty()) return null
                if ('.' in tok) {
                    if (!allowIpv4Suffix || idx != tokens.lastIndex || !isStrictIpv4(tok)) return null
                    val octets = tok.split('.').map { it.toInt() }
                    out.add((octets[0] shl 8) or octets[1])
                    out.add((octets[2] shl 8) or octets[3])
                } else {
                    if (tok.length > 4 || !tok.all(::isHexChar)) return null
                    out.add(tok.toInt(16))
                }
            }
            return out
        }
    }
}

@Immutable
@Serializable
data class NativeApiSettings(
    val enabled: Boolean = false,
    val port: Int = 9091,
    val secret: String = "",
    val dashboard: Boolean = true,
    val suppressCustom: Boolean = false,
)
