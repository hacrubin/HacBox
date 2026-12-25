package com.hacrubin.hacbox.data.repo

import android.content.Context
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.PolicyGroupDto
import com.hacrubin.hacbox.data.model.PolicyTemplate
import com.hacrubin.hacbox.data.model.ProxyConfig
import com.hacrubin.hacbox.data.model.ProxyProtocol
import com.hacrubin.hacbox.data.model.TopologyCompileRequestDto
import com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder
import com.hacrubin.hacbox.data.parser.addRuleSetDefinition
import com.hacrubin.hacbox.data.parser.ruleSetPathsForValidation
import com.hacrubin.hacbox.service.CoreBridge
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

// A saved override only participates in candidates that actually enable policy mode.
internal fun AppSettings.effectiveOverrideCandidate(): AppSettings =
    if (policyGroupsEnabled || overrideJson.isEmpty()) this else copy(overrideJson = "")

// Preview and subscription refresh must validate the same effective configuration.
// Keep the caller's dispatcher so Room reads staged rows during a refresh.
internal suspend fun HacBoxRepository.validateCandidateConfig(
    context: Context,
    settings: AppSettings,
    requireNodeForPreview: Boolean = false,
    template: PolicyTemplate? = null,
    overrideRouting: Pair<List<RoutingRuleEntity>, String>? = null,
    overridePolicySelection: Triple<String, String, Long>? = null,
    overridePolicyGroup: PolicyGroupDto? = null,
    verifyPolicy: Boolean = false,
    overrideWarnings: MutableList<String>? = null,
    allowMissingOverrideNodes: Boolean = true,
    deferredRuleSets: Set<String> = emptySet(),
): Result<String> = runCatching {
    val effective = settings.effectiveOverrideCandidate()
    ExternalControllerSettings.validateOverrideStructure(effective.overrideJson)
        ?.let { error(it) }
    if (settings.tailscale.enabled || settings.tailscale.controlUrl.isNotBlank()) {
        require(SingBoxConfigBuilder.isValidTailscaleControlUrl(settings.tailscale.controlUrl)) {
            "Invalid Tailscale control URL: must be a valid http:// or https:// URL"
        }
    }

    val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
    val profile = if (isDirectMode) {
        null
    } else {
        getProfile(settings.selectedProfileId)
            ?: getAllProfiles().firstOrNull()
    }
    if (!isDirectMode && profile == null && requireNodeForPreview) {
        error("No proxy node available to validate config")
    }

    val policyMode = settings.policyGroupsEnabled
    val baseJson: String
    val primaryTag: String
    val subHostsJson: String

    if (!isDirectMode && profile == null) {
        // No proxy node imported yet: still validate override merge + mixed-in + managed
        // external controller collisions + locally installed override rule-sets.
        val listenAddr = if (settings.allowLan) "0.0.0.0" else "127.0.0.1"
        val overrideRuleSets = CoreBridge.overrideRuleSets(settings)
        val ruleSetPaths = if (overrideRuleSets.isNotEmpty()) {
            RuleSetManager.resolveRuleSetPathsReadOnly(context, overrideRuleSets, getAllCustomRuleSets())
        } else {
            emptyMap()
        }
        checkOverrideRuleSets(overrideRuleSets, ruleSetPaths.keys + deferredRuleSets)
        baseJson = buildZeroNodeCandidateBaseJson(listenAddr, settings.mixedPort, overrideRuleSets, ruleSetPaths, deferredRuleSets)
        primaryTag = "direct"
        subHostsJson = ""
    } else {
        val activeProfileId = if (isDirectMode) -1L else profile!!.id
        val resolvedActiveGroupId = profile?.groupId?.takeIf { it > 0L }
            ?: settings.selectedGroupId.takeIf { it > 0L }
            ?: getAllGroups().firstOrNull()?.id
            ?: 0L
        val (baseRules, defaultFinalOutbound) = overrideRouting ?: effectiveRoutingForGroup(
            subGroupId = resolvedActiveGroupId,
            policyMode = policyMode,
            globalProfileId = settings.activeRoutingProfileId,
        )
        val rules = template?.let { baseRules.map(it::bindRule) } ?: baseRules
        val overrideRuleSets = CoreBridge.overrideRuleSets(settings)
        val requestedTags = rules.flatMap { SingBoxConfigBuilder.splitTokens(it.ruleSets) } + overrideRuleSets
        val ruleSetPaths = RuleSetManager.resolveRuleSetPathsReadOnly(context, requestedTags, getAllCustomRuleSets())
        checkOverrideRuleSets(overrideRuleSets, ruleSetPaths.keys + deferredRuleSets)
        val config = if (isDirectMode) ProxyConfig() else decodeConfig(profile!!)
        fun applyCandidatePolicyEdits(groups: List<PolicyGroupDto>, scopeOriginId: Long?): List<PolicyGroupDto> {
            var next = groups
            if (overridePolicyGroup != null) {
                val editOrigin = overridePolicyGroup.originGroupId.coerceAtLeast(0L)
                if (scopeOriginId == null || scopeOriginId == editOrigin) {
                    val idx = if (overridePolicyGroup.id > 0L) {
                        next.indexOfFirst { it.id == overridePolicyGroup.id }
                    } else {
                        -1
                    }
                    next = if (idx >= 0) {
                        next.toMutableList().apply { this[idx] = overridePolicyGroup }
                    } else {
                        next + overridePolicyGroup
                    }
                }
            }
            if (overridePolicySelection != null) {
                val (selTag, selRef, selOrigin) = overridePolicySelection
                next = next.map { g ->
                    if (g.tag == selTag && (selOrigin < 0L || g.originGroupId == selOrigin)) {
                        g.copy(selected = selRef)
                    } else {
                        g
                    }
                }
            }
            return next
        }

        val policyGroups = if (policyMode) {
            val (existingPolicyGroups, isSubOwned) = effectivePolicyGroupsForSub(resolvedActiveGroupId)
            val baseGroups = if (isSubOwned) {
                existingPolicyGroups
            } else {
                template?.groups ?: existingPolicyGroups
            }
            val scopeOrigin = if (isSubOwned) resolvedActiveGroupId else 0L
            val editedGroups = applyCandidatePolicyEdits(baseGroups, scopeOrigin)
            CoreBridge.applyPolicyGroupOverrides(editedGroups, settings.overrideJson)
        } else if (!isDirectMode && (config.protocol == ProxyProtocol.CHAIN || config.detourRef.isNotBlank())) {
            // Keep PolicyGroupsEnabled=false while supplying scoped groups for explicit pg:<tag> detours.
            val (scoped, isSubOwned) = effectivePolicyGroupsForSub(resolvedActiveGroupId)
            applyCandidatePolicyEdits(scoped, if (isSubOwned) resolvedActiveGroupId else 0L)
        } else {
            emptyList()
        }
        val usePolicyGroups = !isDirectMode && policyMode && policyGroups.isNotEmpty()
        val targets = routingTargets(rules, defaultFinalOutbound, settings.outboundMode, if (policyMode) settings.overrideJson else "")
        val hasCustomRuleTargets = targets.any { it.isTopologyTarget() }
        val needsTopologyCompiler = !isDirectMode && (
            usePolicyGroups ||
                config.protocol == ProxyProtocol.CHAIN ||
                config.detourRef.isNotBlank() ||
                hasCustomRuleTargets
            )
        var resolvedPrimaryTag = "proxy"
        baseJson = if (needsTopologyCompiler) {
        val allProfiles = topologyProfiles()
            val existingAllPolicyGroups = allEffectivePolicyGroups()
            val allPolicyGroups = applyCandidatePolicyEdits(
                template?.allGroups(existingAllPolicyGroups) ?: existingAllPolicyGroups,
                null,
            )
            val compiled = CoreBridge.compileTopology(
                TopologyCompileRequestDto(
                    activeProfileId = activeProfileId,
                    activeGroupId = resolvedActiveGroupId,
                    profiles = allProfiles,
                    policyGroups = policyGroups,
                    allPolicyGroups = allPolicyGroups,
                    policyGroupsEnabled = usePolicyGroups,
                    ruleOutbounds = targets,
                    serverDomainStrategy = settings.serverDomainStrategy.singBoxValue,
                    defaultUrlTestUrl = settings.urlTestUrl,
                    outboundMode = settings.outboundMode.name,
                ),
            ).getOrThrow()
            resolvedPrimaryTag = compiled.primaryTag.ifBlank { "proxy" }
            SingBoxConfigBuilder.buildRuntimeConfigFromTopology(
                compiled,
                settings,
                rules,
                ruleSetPaths,
                defaultFinalOutbound = defaultFinalOutbound,
                overrideRuleSets = overrideRuleSets,
                deferredRuleSets = deferredRuleSets,
            )
        } else {
            SingBoxConfigBuilder.buildRuntimeConfig(
                config,
                settings,
                rules,
                ruleSetPaths,
                defaultFinalOutbound = defaultFinalOutbound,
                overrideRuleSets = overrideRuleSets,
                deferredRuleSets = deferredRuleSets,
            )
        }
        primaryTag = resolvedPrimaryTag
        val activeGrp = if (policyMode && resolvedActiveGroupId > 0L) getGroup(resolvedActiveGroupId) else null
        subHostsJson = if (activeGrp?.importMode.equals("FULL_CONFIG", ignoreCase = true)) {
            activeGrp?.hostsJson.orEmpty()
        } else {
            ""
        }
    }

    val finalJson = if (policyMode) {
        CoreBridge.applyConfigOverride(
            baseJson, settings.overrideJson, subHostsJson, primaryTag, settings.outboundMode.name,
            overrideWarnings, allowMissingNodeTargets = allowMissingOverrideNodes,
        ).getOrThrow()
    } else {
        baseJson
    }
    CoreBridge.checkConfig(finalJson).getOrThrow()
    ExternalControllerSettings.validateCandidateConfig(effective, finalJson)
        ?.let { conflictMsg -> error(conflictMsg) }
    // Only explicit override edits require all injected node IDs to exist.
    if (verifyPolicy) checkRuleCandidate(settings, finalJson, { json, patch ->
        if (!allowMissingOverrideNodes) CoreBridge.checkGroupInjections(json, patch)
    }) { ruleSettings ->
        // Build against the same staged Room rows, template and file journal.
        validateCandidateConfig(
            context, ruleSettings, requireNodeForPreview = requireNodeForPreview,
            template = template, overrideRouting = overrideRouting,
            overridePolicySelection = overridePolicySelection, overridePolicyGroup = overridePolicyGroup,
            allowMissingOverrideNodes = allowMissingOverrideNodes,
            deferredRuleSets = deferredRuleSets,
        ).getOrThrow()
    }
    finalJson
}

internal suspend fun checkRuleCandidate(
    settings: AppSettings,
    activeJson: String,
    checkInjections: (String, String) -> Unit,
    buildRule: suspend (AppSettings) -> String,
) {
    if (!settings.policyGroupsEnabled || settings.overrideJson.isBlank()) return
    val root = overrideObject(settings.overrideJson) ?: error("Invalid configuration override")
    if (root["enabled"] != kotlinx.serialization.json.JsonPrimitive(true)) return
    val ruleJson = if (settings.outboundMode == OutboundMode.RULE) activeJson
        else buildRule(settings.copy(outboundMode = OutboundMode.RULE))
    checkInjections(ruleJson, settings.overrideJson)
}

internal fun buildZeroNodeCandidateBaseJson(
    listenAddr: String,
    mixedPort: Int,
    overrideRuleSets: List<String>,
    ruleSetPaths: Map<String, String>,
    deferredRuleSets: Set<String> = emptySet(),
): String {
    val normalizedPaths = ruleSetPathsForValidation(ruleSetPaths, deferredRuleSets)
    val activeTags = linkedSetOf<String>()
    overrideRuleSets.forEach { raw ->
        val key = raw.trim().lowercase()
        if (key in normalizedPaths) activeTags.add(key)
    }
    return buildJsonObject {
        putJsonArray("inbounds") {
            addJsonObject {
                put("type", "mixed")
                put("tag", "mixed-in")
                put("listen", listenAddr)
                put("listen_port", mixedPort)
            }
        }
        putJsonArray("outbounds") {
            addJsonObject {
                put("type", "direct")
                put("tag", "direct")
            }
        }
        if (activeTags.isNotEmpty()) {
            putJsonObject("route") {
                putJsonArray("rule_set") {
                    activeTags.forEach { tag ->
                        addRuleSetDefinition(tag, normalizedPaths.getValue(tag))
                    }
                }
            }
        }
    }.toString()
}
