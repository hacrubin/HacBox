package com.hacrubin.hacbox.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class EgressIpInspectorTest {

    @Test
    fun `ipApiCom aligns concise org name with FlClash and classifies clean residential`() {
        val payload = """
            {
              "status": "success",
              "country": "China",
              "countryCode": "CN",
              "city": "Shanghai",
              "isp": "Example Education and Research Network Center",
              "org": "Example Campus Net",
              "as": "AS64512 Example Education and Research Network Center",
              "asname": "EXAMPLE-EDU-BKB",
              "mobile": false,
              "proxy": false,
              "hosting": false,
              "query": "203.0.113.42"
            }
        """.trimIndent()

        val info = EgressIpInspector.parseIpApiCom(payload, isDirect = true, nowMs = 1000L)
        assertNotNull(info)
        info!!
        assertEquals("203.0.113.42", info.ip)
        assertEquals("CN", info.countryCode)
        assertEquals("Example Campus Net", info.org)
        assertEquals("AS64512", info.asn)
        assertEquals(EgressIpType.RESIDENTIAL, info.ipType)
        assertEquals(EgressQualityGrade.EXCELLENT, info.quality)
    }

    @Test
    fun `ipQuery parses nested org and risk score accurately`() {
        val payload = """
            {
              "ip": "104.28.12.34",
              "isp": {
                "asn": "AS13335",
                "org": "Cloudflare, Inc.",
                "isp": "Cloudflare"
              },
              "location": {
                "country": "Singapore",
                "country_code": "SG",
                "city": "Singapore"
              },
              "risk": {
                "is_mobile": false,
                "is_vpn": true,
                "is_tor": false,
                "is_proxy": false,
                "is_datacenter": true,
                "risk_score": 25
              }
            }
        """.trimIndent()

        val info = EgressIpInspector.parseIpQuery(payload, isDirect = false, nowMs = 1500L)!!
        assertEquals("SG", info.countryCode)
        assertEquals("Cloudflare, Inc.", info.org)
        assertEquals(EgressIpType.DATACENTER, info.ipType)
        assertEquals(EgressQualityGrade.FAIR, info.quality)
    }

    @Test
    fun `ipapi prioritizes company type over coarse datacenter flag to avoid FlClash 2990 bug`() {
        val payload = """
            {
              "ip": "203.0.113.42",
              "is_datacenter": true,
              "is_vpn": false,
              "is_proxy": false,
              "is_tor": false,
              "is_abuser": false,
              "company": {
                "name": "Example Campus Net",
                "abuser_score": "0.0012 (Very Low)",
                "type": "education"
              },
              "asn": {
                "asn": 64512,
                "org": "Example Education and Research Network Center",
                "type": "hosting"
              },
              "location": {
                "country_code": "CN",
                "country": "China",
                "city": "Shanghai"
              }
            }
        """.trimIndent()

        val info = EgressIpInspector.parseIpApiIs(payload, isDirect = true, nowMs = 1000L)!!
        assertEquals("Example Campus Net", info.org)
        assertEquals(EgressIpType.EDUCATION, info.ipType)
        assertEquals(EgressQualityGrade.GOOD, info.quality)
    }

    @Test
    fun `clean residential ip masks ipv4 and ipv6 properly`() {
        assertEquals("114.88.*.*", EgressIpInspector.maskIp("114.88.19.77"))
        assertEquals("240e:390:••••", EgressIpInspector.maskIp("240e:390:abcd:1234::1"))
    }

    @Test
    fun `fallback parsers handle iplocate ippure ipwhois ipsb and ipinfo cleanly`() {
        val ipLocate = EgressIpInspector.parseIpLocate(
            """{"ip":"1.2.3.4","country_code":"US","org":"Acme Net","company":{"name":"Acme","type":"business"},"asn":{"asn":"13335"},"privacy":{"is_hosting":false,"is_vpn":false,"is_proxy":false,"is_tor":false,"is_abuser":false}}""",
            isDirect = false,
            nowMs = 1L,
        )!!
        assertEquals("Acme Net", ipLocate.org)
        assertEquals(EgressIpType.BUSINESS, ipLocate.ipType)
        assertEquals(EgressQualityGrade.EXCELLENT, ipLocate.quality)

        val ipPure = EgressIpInspector.parseIpPure(
            """{"ip":"8.8.8.8","countryCode":"US","asn":15169,"asOrganization":"Google LLC","isResidential":false,"isDataCenter":true,"fraudScore":72}""",
            isDirect = false,
            nowMs = 1L,
        )!!
        assertEquals("Google LLC", ipPure.org)
        assertEquals(EgressIpType.DATACENTER, ipPure.ipType)
        assertEquals(EgressQualityGrade.RISK, ipPure.quality)

        val ipSb = EgressIpInspector.parseIpSb(
            """{"ip":"5.6.7.8","country_code":"SG","city":"Singapore","organization":"Singtel","asn":7473}""",
            isDirect = false,
            nowMs = 1L,
        )!!
        assertEquals("Singtel", ipSb.org)
        assertEquals(EgressQualityGrade.UNKNOWN, ipSb.quality)

        val ipInfo = EgressIpInspector.parseIpInfo(
            """{"ip":"9.9.9.9","country":"HK","city":"Hong Kong","org":"AS9304 HGC Global"}""",
            isDirect = false,
            nowMs = 1L,
        )!!
        assertEquals("AS9304", ipInfo.asn)
        assertEquals("HGC Global", ipInfo.org)

        assertNull(EgressIpInspector.parseIpWhoIs("""{"success":false,"message":"invalid"}""", true, 1L))
    }
}
