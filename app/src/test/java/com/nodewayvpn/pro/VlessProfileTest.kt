package com.nodetun.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VlessProfileTest {

    @Test
    fun `round-trip parse(toLink(parse(link))) == parse(link) для vless`() {
        val links = listOf(
            "vless://073e17e9-dd90-43dc-a518-1ce156b197b7@jeri.hl2mp.ru:443?encryption=none&security=tls&type=tcp#CF%20%D0%9E%D1%81%D0%BD%D0%BE%D0%B2%D0%BD%D0%BE%D0%B9",
            "vless://a0000000-0000-0000-0000-000000000000@1.2.3.4:8443?security=reality&sni=google.com&fp=chrome&pbk=11223344556677889900aabbccddeeff&sid=12345678&spx=/&type=grpc&serviceName=mygrpc#RealityNode",
            "vless://b0000000-0000-0000-0000-000000000000@example.com:80?type=ws&path=/ws-path&host=example.com#WsNode",
        )
        for (link in links) {
            val p1 = VlessProfile.parse(link)
            val generatedLink = p1.toLink()
            val p2 = VlessProfile.parse(generatedLink)
            assertEquals("Round-trip failed for link: $link", p1, p2)
        }
    }

    @Test
    fun `round-trip для trojan, vmess и http`() {
        val trojanLink = "trojan://secret@example.com:443?security=tls&type=grpc&serviceName=svc&authority=grpc.example.com&sni=example.com&flow=xtls-rprx-vision#TrojanNode"
        val trojan = TrojanProfile.parse(trojanLink)
        assertEquals("grpc.example.com", trojan.authority)
        assertEquals("xtls-rprx-vision", trojan.flow)
        assertEquals(trojan, TrojanProfile.parse(trojan.toLink()))

        val trojanReality = TrojanProfile.parse(
            "trojan://secret@example.com:443?security=reality&type=tcp&sni=example.com&pbk=PBK&sid=ab12&spx=/spx#TrojanReality"
        )
        assertEquals("reality", trojanReality.security)
        assertEquals("PBK", trojanReality.publicKey)
        assertEquals(trojanReality, TrojanProfile.parse(trojanReality.toLink()))

        val vmessLink = "vmess://073e17e9-dd90-43dc-a518-1ce156b197b7@example.com:443?encryption=aes-128-gcm&security=tls&type=ws&path=/ws&host=example.com&authority=grpc.example.com#VmessNode"
        val vmess = VmessProfile.parse(vmessLink)
        assertEquals("aes-128-gcm", vmess.vmessSecurity)
        assertEquals("grpc.example.com", vmess.authority)
        assertEquals(vmess, VmessProfile.parse(vmess.toLink()))

        val http = HttpProfile.parse("https://user:pass@proxy.example.com:8443#HttpNode")
        assertEquals("user", http.username)
        assertEquals("pass", http.password)
        assertTrue(http.tls)
        assertEquals(8443, http.port)
        assertEquals(http, HttpProfile.parse(http.toLink()))

        val httpDefault = HttpProfile.parse("http://proxy.example.com#PlainHttp")
        assertEquals(80, httpDefault.port)
        assertEquals(httpDefault, HttpProfile.parse(httpDefault.toLink()))
    }

    @Test
    fun `битая vless ссылка отвергается с понятным исключением`() {
        assertThrows(IllegalArgumentException::class.java) {
            VlessProfile.parse("http://example.com")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VlessProfile.parse("vless://invalid-uuid@example.com:443")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VlessProfile.parse("vless://073e17e9-dd90-43dc-a518-1ce156b197b7@example.com")
        }
    }
}
