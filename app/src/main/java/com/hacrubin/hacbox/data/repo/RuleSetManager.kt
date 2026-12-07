package com.hacrubin.hacbox.data.repo

import android.content.Context
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.RuleSetSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Manages bundled & updatable sing-box binary rule-sets (.srs) in filesDir/rulesets.
 * Bundled assets guarantee 100% offline-first out-of-the-box China/Global/Ad/AI/Telegram routing,
 * while updateAllRuleSets() lets users pull the latest SagerNet .srs releases on demand.
 */
object RuleSetManager {
    private const val ASSETS_DIR = "rulesets"
    private const val LOCAL_DIR = "rulesets"

    val BUNDLED_GEOSITE_TAGS: List<String> = listOf(
        "geosite-private",
        "geosite-cn",
        "geosite-geolocation-!cn",
        "geosite-telegram",
        "geosite-category-ai-!cn",
        "geosite-category-ads-all",
    )

    val BUNDLED_GEOIP_TAGS: List<String> = listOf(
        "geoip-cn",
    )

    val ALL_BUNDLED_TAGS: List<String> = BUNDLED_GEOSITE_TAGS + BUNDLED_GEOIP_TAGS

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun rulesetDir(context: Context): File =
        File(context.filesDir, LOCAL_DIR).apply { mkdirs() }

    /**
     * Copies any missing or corrupted bundled .srs files from APK assets into filesDir/rulesets.
     * Existing valid files (including user-updated newer copies) are preserved untouched.
     */
    fun ensureBundledRuleSets(context: Context): File {
        val dir = rulesetDir(context)
        val assetManager = context.assets
        for (tag in ALL_BUNDLED_TAGS) {
            val dest = File(dir, "$tag.srs")
            if (isValidSrsFile(dest)) continue
            runCatching {
                val tmp = File(dir, "$tag.srs.tmp")
                assetManager.open("$ASSETS_DIR/$tag.srs").use { input ->
                    tmp.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                if (isValidSrsFile(tmp)) {
                    if (dest.exists()) dest.delete()
                    tmp.renameTo(dest)
                } else {
                    tmp.delete()
                }
            }
        }
        return dir
    }

    /**
     * Returns tag -> absolute path for every requested tag that exists as a valid .srs binary on disk.
     */
    fun resolveRuleSetPaths(context: Context, tags: Collection<String>): Map<String, String> {
        val dir = ensureBundledRuleSets(context)
        val result = linkedMapOf<String, String>()
        for (rawTag in tags) {
            val tag = rawTag.trim()
            if (tag.isEmpty() || result.containsKey(tag)) continue
            val file = File(dir, "$tag.srs")
            if (isValidSrsFile(file)) {
                result[tag] = file.absolutePath
            }
        }
        return result
    }

    /**
     * Downloads fresh official SagerNet binary .srs rule-sets (trying jsDelivr CDN first, then GitHub raw).
     */
    suspend fun updateAllRuleSets(
        context: Context,
        source: RuleSetSource = RuleSetSource.JSDELIVR_FIRST,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = rulesetDir(context)
            var updated = 0
            for (tag in ALL_BUNDLED_TAGS) {
                val repo = if (tag.startsWith("geoip-")) "sing-geoip" else "sing-geosite"
                val jsDelivrUrl = "https://cdn.jsdelivr.net/gh/SagerNet/$repo@rule-set/$tag.srs"
                val githubUrl = "https://raw.githubusercontent.com/SagerNet/$repo/rule-set/$tag.srs"
                val urls = when (source) {
                    RuleSetSource.JSDELIVR_FIRST -> listOf(jsDelivrUrl, githubUrl)
                    RuleSetSource.GITHUB_FIRST -> listOf(githubUrl, jsDelivrUrl)
                }
                val bytes = downloadFirstValidSrs(urls)
                if (bytes != null) {
                    val dest = File(dir, "$tag.srs")
                    val tmp = File(dir, "$tag.srs.tmp")
                    tmp.writeBytes(bytes)
                    if (dest.exists()) dest.delete()
                    if (tmp.renameTo(dest)) {
                        updated++
                    } else {
                        tmp.delete()
                    }
                }
            }
            if (updated == 0) {
                error("Failed to download rule-sets from mirror or GitHub")
            }
            updated
        }
    }

    private fun downloadFirstValidSrs(urls: List<String>): ByteArray? {
        for (url in urls) {
            val bytes = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "HacBox/${BuildConfig.VERSION_NAME} sing-box/1.14")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val data = resp.body?.bytes() ?: return@use null
                    if (hasSrsMagic(data)) data else null
                }
            }.getOrNull()
            if (bytes != null) return bytes
        }
        return null
    }

    private fun isValidSrsFile(file: File): Boolean {
        if (!file.exists() || file.length() < 8L) return false
        return runCatching {
            val header = ByteArray(3)
            file.inputStream().use { it.read(header) == 3 } && hasSrsMagic(header)
        }.getOrDefault(false)
    }

    private fun hasSrsMagic(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 'S'.code.toByte() &&
            bytes[1] == 'R'.code.toByte() &&
            bytes[2] == 'S'.code.toByte()

    /**
     * Comprehensive NekoBox-grade out-of-the-box default routing rules.
     * Ordering: Private -> Ads (optional) -> China Domains -> China IPs -> Block QUIC (overseas only) -> Telegram -> AI -> Global Non-CN Domains.
     * Placing China Domains & China IPs BEFORE Block QUIC guarantees 100% native domestic HTTP/3 (WeChat / Douyin / Meituan / Taobao),
     * while placing Block QUIC BEFORE Telegram / AI / Global Non-CN ensures the toggle cleanly blocks overseas UDP:443 (YouTube / Google)
     * when enabled and allows overseas HTTP/3 when disabled.
     */
    fun defaultRoutingRules(): List<RoutingRuleEntity> = listOf(
        RoutingRuleEntity(
            name = PRESET_PRIVATE,
            enabled = true,
            orderIndex = 0,
            ruleSets = "geosite-private",
            outbound = "direct",
        ),
        RoutingRuleEntity(
            name = PRESET_BLOCK_ADS,
            enabled = false,
            orderIndex = 1,
            ruleSets = "geosite-category-ads-all",
            outbound = "block",
        ),
        RoutingRuleEntity(
            name = PRESET_CN_DOMAINS,
            enabled = true,
            orderIndex = 2,
            ruleSets = "geosite-cn",
            domainSuffixes = DEFAULT_CN_DOMAIN_SUFFIXES.joinToString(", "),
            outbound = "direct",
        ),
        RoutingRuleEntity(
            name = PRESET_CN_IPS,
            enabled = true,
            orderIndex = 3,
            ruleSets = "geoip-cn",
            outbound = "direct",
        ),
        RoutingRuleEntity(
            name = PRESET_BLOCK_QUIC,
            enabled = true,
            orderIndex = 4,
            ports = "443",
            network = "udp",
            outbound = "block",
        ),
        RoutingRuleEntity(
            name = PRESET_TELEGRAM,
            enabled = true,
            orderIndex = 5,
            ruleSets = "geosite-telegram",
            ipCidrs = "91.108.4.0/22, 91.108.8.0/22, 91.108.12.0/22, 91.108.16.0/22, 91.108.20.0/22, 91.108.56.0/22, 149.154.160.0/20, 91.105.192.0/23, 95.161.64.0/20, 185.76.151.0/24, 2001:b28:f23d::/48, 2001:b28:f23f::/48, 2001:67c:4e8::/48, 2001:b28:f23c::/48, 2a0a:f280::/32",
            outbound = "proxy",
        ),
        RoutingRuleEntity(
            name = PRESET_AI,
            enabled = true,
            orderIndex = 6,
            ruleSets = "geosite-category-ai-!cn",
            outbound = "proxy",
        ),
        RoutingRuleEntity(
            name = PRESET_NON_CN_DOMAINS,
            enabled = true,
            orderIndex = 7,
            ruleSets = "geosite-geolocation-!cn",
            domainSuffixes = DEFAULT_NON_CN_DOMAIN_SUFFIXES.joinToString(", "),
            outbound = "proxy",
        ),
    )

    val DEFAULT_CN_DOMAIN_SUFFIXES: List<String> = listOf(
        "cn",
        "douyin.com",
        "douyinvod.com",
        "douyinpic.com",
        "douyinliving.com",
        "douyincdn.com",
        "iesdouyin.com",
        "snssdk.com",
        "amemv.com",
        "byteimg.com",
        "bytedance.com",
        "bytetos.com",
        "byteeffecttos.com",
        "ibyteimg.com",
        "bytegoofy.com",
        "zijieapi.com",
        "toutiaoapi.com",
        "pstatp.com",
        "volcengine.com",
        "volces.com",
        "volccdn.com",
        "meituan.com",
        "meituan.net",
        "sankuai.com",
        "dpfile.com",
        "dianping.com",
        "servicewechat.com",
        "weixin.qq.com",
        "tenpay.com",
        "xiaohongshu.com",
        "xhscdn.com",
        "xhscdn.net",
        // JD (incl. in-app WebView static/HK/CDN domains omitted from older geosite-cn)
        "jd.com",
        "jd.hk",
        "360buy.com",
        "360buyimg.com",
        "3.cn",
        "jstatic.com",
        "jdcloud.com",
        "jcloudstatic.com",
        "jdcloudstatic.com",
        "jdpay.com",
        "jdl.com",
        "jdwl.com",
        "jdcdn.com",
        "jdgslb.com",
        // NetEase / 163 Mail safety net
        "163.com",
        "126.com",
        "126.net",
        "127.net",
        "yeah.net",
        "netease.com",
        "netease.im",
        "ydstatic.com",
        // Captive portal & NTP FakeIP-bypass safety net (aligned with FlClash fake-ip-filter)
        "msftconnecttest.com",
        "msftncsi.com",
        "captive.apple.com",
        "time.apple.com",
        "time.windows.com",
        "pool.ntp.org",
        "connect.rom.miui.com",
        "conn1.oppomobile.com",
        "conn2.oppomobile.com",
        "connectivitycheck.platform.hicloud.com",
        "wifi.vivo.com.cn",
    )

    val DEFAULT_NON_CN_DOMAIN_SUFFIXES: List<String> = listOf(
        // OKX & mirror/CDN domains absent from geosite-geolocation-!cn (skip dns-direct evaluate round-trip)
        "okx.com",
        "okex.com",
        "okx-dns.com",
        "okx-dns1.com",
        "okx-dns2.com",
        "okcoin.com",
        "okg.com",
        "coinall.ltd",
        "myouyi.com",
        "ouyicn.blue",
        "ouyi.art",
    )

    const val PRESET_PRIVATE = "Private & LAN Direct"
    const val PRESET_BLOCK_ADS = "Block Ads & Trackers"
    const val PRESET_BLOCK_QUIC = "Block QUIC on 443"
    const val PRESET_TELEGRAM = "Telegram"
    const val PRESET_AI = "AI Services (OpenAI / Claude / Gemini)"
    const val PRESET_CN_DOMAINS = "China Direct Domains"
    const val PRESET_NON_CN_DOMAINS = "Global Non-CN Domains"
    const val PRESET_CN_IPS = "China Direct IPs"
}
