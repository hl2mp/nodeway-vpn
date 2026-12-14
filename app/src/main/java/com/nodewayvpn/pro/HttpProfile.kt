package com.nodetun.vpn

import java.net.URLDecoder
import java.util.Locale

data class HttpProfile(
    val username: String = "",
    val password: String = "",
    val address: String,
    val port: Int,
    val remark: String,
    val tls: Boolean = false,
) {
    fun describe(): String = buildString {
        append(remark.ifBlank { "$address:$port" })
        append("  ·  HTTP")
        if (tls) append("S")
    }

    fun toLink(): String {
        val scheme = if (tls) "https" else "http"
        val userInfo = if (username.isNotBlank() || password.isNotBlank()) {
            java.net.URLEncoder.encode(username, "UTF-8") + ":" + java.net.URLEncoder.encode(password, "UTF-8") + "@"
        } else ""
        return buildString {
            append(scheme)
            append("://")
            append(userInfo)
            append(address)
            append(':')
            append(port)
            if (remark.isNotBlank()) {
                append('#')
                append(java.net.URLEncoder.encode(remark, "UTF-8").replace("+", "%20"))
            }
        }
    }

    companion object {
        fun isHttpLink(link: String): Boolean {
            val s = link.trim().lowercase(Locale.ROOT)
            return s.startsWith("http://") || s.startsWith("https://")
        }

        fun parse(link: String): HttpProfile {
            val raw = link.trim()
            require(isHttpLink(raw)) { "Ссылка должна начинаться с http:// или https://" }
            val tls = raw.lowercase(Locale.ROOT).startsWith("https://")
            val body = raw.substringAfter("://")

            val remarkPart = body.substringAfter('#', "")
            val remark = runCatching { URLDecoder.decode(remarkPart, "UTF-8") }.getOrDefault(remarkPart)
            val withoutFragment = body.substringBefore('#')

            val (userInfo, hostPort) = if (withoutFragment.contains('@')) {
                val idx = withoutFragment.lastIndexOf('@')
                withoutFragment.substring(0, idx) to withoutFragment.substring(idx + 1)
            } else {
                "" to withoutFragment
            }

            val (username, password) = if (userInfo.isNotBlank()) {
                val parts = userInfo.split(':', limit = 2)
                (runCatching { URLDecoder.decode(parts.getOrElse(0) { "" }, "UTF-8") }.getOrDefault(parts.getOrElse(0) { "" })) to
                    (runCatching { URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8") }.getOrDefault(parts.getOrElse(1) { "" }))
            } else "" to ""

            val defaultPort = if (tls) 443 else 80
            val cleanHostPort = hostPort.substringBefore('/').substringBefore('?')
            require(cleanHostPort.isNotBlank()) { "Не указан адрес сервера" }
            val (address, port) = when {
                cleanHostPort.startsWith("[") && cleanHostPort.contains("]:") -> splitHostPort(cleanHostPort)
                cleanHostPort.startsWith("[") && cleanHostPort.endsWith("]") ->
                    cleanHostPort.substring(1, cleanHostPort.length - 1) to defaultPort
                cleanHostPort.contains(':') -> splitHostPort(cleanHostPort)
                else -> cleanHostPort to defaultPort
            }
            require(address.isNotBlank() && !address.contains('/') && !address.contains('?')) { "Некорректный адрес сервера" }

            return HttpProfile(
                username = username,
                password = password,
                address = address,
                port = port,
                remark = remark,
                tls = tls,
            )
        }

        private fun splitHostPort(value: String): Pair<String, Int> {
            val host: String
            val portText: String
            val v = value.substringBefore('?')
            if (v.startsWith("[")) {
                val end = v.indexOf(']')
                require(end > 1 && v.getOrNull(end + 1) == ':') { "Не указан порт сервера" }
                host = v.substring(1, end)
                portText = v.substring(end + 2)
            } else {
                val lastColon = v.lastIndexOf(':')
                require(lastColon > 0) { "Не указан порт сервера" }
                host = v.substring(0, lastColon)
                portText = v.substring(lastColon + 1)
            }
            val port = portText.toIntOrNull() ?: throw IllegalArgumentException("Неверный порт сервера")
            require(port in 1..65535) { "Порт вне диапазона 1..65535" }
            return host to port
        }
    }
}