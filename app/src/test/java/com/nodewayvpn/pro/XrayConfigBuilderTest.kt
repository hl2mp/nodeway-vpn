package com.nodetun.vpn

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Проверка [XrayConfigBuilder] — сборщика конфига ядра.
 *
 * Здесь важно место каждого ключа, а не только его наличие. Ошибка с полем
 * `fingerprint` на верхнем уровне streamSettings стоила рабочих профилей с TLS:
 * ядро молча игнорирует неизвестный ключ, uTLS не включается, и Cloudflare режет
 * рукопожатие. Ядро при этом рапортовало об успешном старте.
 */
class XrayConfigBuilderTest {

    private val id = "073e17e9-dd90-43dc-a518-1ce156b197b7"

    /** Конфиг того профиля, с которым не работал TCP+TLS. */
    private val tcpTls = VlessProfile(
        id = id,
        address = "jeri.hl2mp.ru",
        port = 443,
        remark = "CF Основной (TLS)",
        security = "tls",
        sni = "jeri.hl2mp.ru",
        alpn = listOf("h2", "http/1.1"),
        fingerprint = "edge",
        network = "tcp",
        flow = "xtls-rprx-vision",
    )

    private fun stream(profile: VlessProfile): JSONObject {
        val config = JSONObject(XrayConfigBuilder.build(profile, 7, "warning", null))
        return config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
    }

    @Test
    fun `uTLS-отпечаток лежит внутри tlsSettings`() {
        val tls = stream(tcpTls).getJSONObject("tlsSettings")

        assertEquals("edge", tls.getString("fingerprint"))
    }

    @Test
    fun `на верхнем уровне streamSettings отпечатка нет`() {
        // Регрессия: ключ кладётся в streamSettings, где такого поля не существует.
        // Go выбрасывает его молча, и профиль не работает без объяснений.
        assertFalse(stream(tcpTls).has("fingerprint"))
    }

    @Test
    fun `REALITY-профиль тоже не оставляет отпечаток наверху`() {
        val reality = VlessProfile(
            id = id,
            address = "example.com",
            port = 443,
            remark = "Reality",
            security = "reality",
            sni = "www.microsoft.com",
            fingerprint = "chrome",
            publicKey = "PUBLICKEY",
            shortId = "abcd",
            network = "xhttp",
            path = "/",
            mode = "auto",
        )

        val settings = stream(reality)

        assertFalse(settings.has("fingerprint"))
        assertEquals("chrome", settings.getJSONObject("realitySettings").getString("fingerprint"))
    }

    @Test
    fun `SNI и ALPN доезжают до tlsSettings`() {
        val tls = stream(tcpTls).getJSONObject("tlsSettings")
        val alpn = tls.getJSONArray("alpn")

        assertEquals("jeri.hl2mp.ru", tls.getString("serverName"))
        assertEquals(listOf("h2", "http/1.1"), (0 until alpn.length()).map { alpn.getString(it) })
    }

    @Test
    fun `Vision доезжает до пользователя`() {
        val config = JSONObject(XrayConfigBuilder.build(tcpTls, 7, "warning", null))
        val user = config.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)

        assertEquals("xtls-rprx-vision", user.getString("flow"))
    }

    @Test
    fun `транспорт tcp собирает настройки`() {
        assertTrue(stream(tcpTls).has("tcpSettings"))
    }

    @Test
    fun `транспорт raw это тот же tcp`() {
        // Начиная с Xray 24.9.30 новые клиенты пишут type=raw. Без этой ветки
        // блок транспорта не попал бы в конфиг вообще.
        assertTrue(stream(tcpTls.copy(network = "raw")).has("tcpSettings"))
    }

    @Test
    fun `обфускация headerType доезжает до транспорта`() {
        val header = stream(tcpTls.copy(headerType = "http"))
            .getJSONObject("tcpSettings").getJSONObject("header")

        assertEquals("http", header.getString("type"))
    }

    @Test
    fun `без шифрования tlsSettings не появляется`() {
        val plain = tcpTls.copy(security = "none", sni = "", alpn = emptyList(), fingerprint = "")
        val settings = stream(plain)

        assertFalse(settings.has("tlsSettings"))
        assertFalse(settings.has("realitySettings"))
    }

    @Test
    fun `приватные сети и UDP уходят напрямую`() {
        val config = JSONObject(XrayConfigBuilder.build(tcpTls, 7, "warning", null))
        val rules: JSONArray = config.getJSONObject("routing").getJSONArray("rules")
        val direct = (0 until rules.length()).map { rules.getJSONObject(it) }

        assertTrue(direct.any { it.has("ip") && it.getString("outboundTag") == "direct" })
    }

    @Test
    fun `encryption из VLESS-профиля доходит до пользователя`() {
        val profile = tcpTls.copy(encryption = "mlkem768x25519plus.native")
        val config = JSONObject(XrayConfigBuilder.build(profile, 7, "warning", null))
        val user = config.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)

        assertEquals("mlkem768x25519plus.native", user.getString("encryption"))
    }

    @Test
    fun `authority попадает в grpcSettings, а fingerprint туда не попадает`() {
        val profile = VlessProfile(
            id = id,
            address = "example.com",
            port = 443,
            remark = "gRPC",
            security = "tls",
            sni = "example.com",
            fingerprint = "chrome",
            network = "grpc",
            serviceName = "svc",
            authority = "grpc.example.com",
        )
        val settings = stream(profile)
        val grpc = settings.getJSONObject("grpcSettings")

        assertEquals("grpc.example.com", grpc.getString("authority"))
        assertEquals("svc", grpc.getString("serviceName"))
        assertFalse(grpc.has("fingerprint"))
        assertEquals("chrome", settings.getJSONObject("tlsSettings").getString("fingerprint"))
    }

    @Test
    fun `trojan и vmess с reality получают realitySettings`() {
        val trojan = TrojanProfile(
            password = "secret",
            address = "example.com",
            port = 443,
            remark = "TrojanReality",
            security = "reality",
            sni = "example.com",
            fingerprint = "chrome",
            publicKey = "PBK",
            shortId = "ab12",
            spiderX = "/spx",
        )
        val trojanConfig = JSONObject(XrayConfigBuilder.build(trojan, 7, "warning", null))
        val trojanStream = trojanConfig.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        val trojanReality = trojanStream.getJSONObject("realitySettings")
        assertEquals("PBK", trojanReality.getString("publicKey"))
        assertEquals("ab12", trojanReality.getString("shortId"))
        assertEquals("/spx", trojanReality.getString("spiderX"))

        val vmess = VmessProfile(
            id = id,
            address = "example.com",
            port = 443,
            remark = "VmessReality",
            security = "reality",
            sni = "example.com",
            fingerprint = "firefox",
            publicKey = "PBK2",
            shortId = "cd34",
        )
        val vmessConfig = JSONObject(XrayConfigBuilder.build(vmess, 7, "warning", null))
        val vmessStream = vmessConfig.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        val vmessReality = vmessStream.getJSONObject("realitySettings")
        assertEquals("PBK2", vmessReality.getString("publicKey"))
        assertEquals("cd34", vmessReality.getString("shortId"))
    }

    @Test
    fun `HTTP-профиль собирает http outbound с пользователем и TLS`() {
        val profile = HttpProfile(
            username = "user",
            password = "pass",
            address = "proxy.example.com",
            port = 8443,
            remark = "HTTPNode",
            tls = true,
        )
        val config = JSONObject(XrayConfigBuilder.build(profile, 7, "warning", null))
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)

        assertEquals("http", outbound.getString("protocol"))
        val server = outbound.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("proxy.example.com", server.getString("address"))
        assertEquals(8443, server.getInt("port"))
        val user = server.getJSONArray("users").getJSONObject(0)
        assertEquals("user", user.getString("user"))
        assertEquals("pass", user.getString("pass"))
        val streamSettings = outbound.getJSONObject("streamSettings")
        assertEquals("tls", streamSettings.getString("security"))
        assertEquals("proxy.example.com", streamSettings.getJSONObject("tlsSettings").getString("serverName"))
    }
}