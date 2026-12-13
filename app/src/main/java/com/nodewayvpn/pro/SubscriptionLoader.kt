package com.nodetun.vpn

import android.util.Base64
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Загружает подписку и разбирает её ответ.
 *
 * Подписки отдают либо plain-текст, либо base64 — разбором занимается
 * [LinkListParser]. Имя предпочитается из заголовка `profile-title`, затем из
 * директивы `#name`; интервал — из `profile-update-interval` (часы), затем из
 * `#refresh`.
 */
object SubscriptionLoader {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000

    /** Панели отдают 403/404 на дефолтном агенте, поэтому притворяемся клиентом. */
    private const val USER_AGENT =
        "v2rayNG/1.9.0 (nodeway-android)"

    private const val PROFILE_TITLE_HEADER = "profile-title"
    private const val PROFILE_UPDATE_INTERVAL_HEADER = "profile-update-interval"
    private const val BASE64_PREFIX = "base64:"

    /** Совпадает с верхней границей `#refresh` в Windows-клиенте. */
    private const val MAX_REFRESH_MINUTES = 525_600

    data class Loaded(
        val parsed: LinkListParser.Result,
        val raw: String,
    )

    fun fetch(url: String, hwid: String? = null): Loaded {
        require(url.startsWith("https://") || url.startsWith("http://")) {
            "Подписка должна быть http(s)-ссылкой"
        }

        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "*/*")
            if (!hwid.isNullOrBlank()) setRequestProperty("X-HWID", hwid)
        }

        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("Сервер подписки вернул код $status")
            }

            // Заголовок важнее тела: панели кладут в него локализованное имя.
            val headerTitle = decodeProfileTitle(connection.getHeaderField(PROFILE_TITLE_HEADER))
            // profile-update-interval задан в целых часах, как #refresh: 1h.
            val headerRefreshMinutes = parseProfileUpdateInterval(
                connection.getHeaderField(PROFILE_UPDATE_INTERVAL_HEADER),
            )

            val encoding = connection.contentEncoding.orEmpty()
            val stream = if (encoding.contains("gzip", ignoreCase = true)) {
                GZIPInputStream(connection.inputStream)
            } else {
                connection.inputStream
            }

            val body = stream.bufferedReader(Charsets.UTF_8).use(BufferedReader::readText)
            val parsed = LinkListParser.parse(body)
            return Loaded(
                parsed = parsed.copy(
                    title = headerTitle.ifEmpty { parsed.title },
                    // Заголовок сервера важнее директивы тела; без него остаётся #refresh.
                    refreshMinutes = headerRefreshMinutes.takeIf { it > 0 }
                        ?: parsed.refreshMinutes,
                ),
                raw = body,
            )
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /**
     * Имя из заголовка `profile-title`: обычный текст или `base64:<UTF-8>`.
     * Битый base64 не должен попадать в интерфейс — тогда остаётся `#name` или домен.
     */
    private fun decodeProfileTitle(raw: String?): String {
        val value = raw.orEmpty().trim()
        if (value.isEmpty()) return ""
        if (!value.startsWith(BASE64_PREFIX, ignoreCase = true)) return value

        val encoded = value.substring(BASE64_PREFIX.length).trim()
        if (encoded.isEmpty()) return ""

        // Base64 в заголовке может быть url-safe и без выравнивания.
        val normalised = encoded
            .replace("\r", "")
            .replace("\n", "")
            .replace(' ', '+')
            .replace('-', '+')
            .replace('_', '/')
        val padded = normalised.padEnd((normalised.length + 3) / 4 * 4, '=')

        return runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
        }.getOrDefault("")
    }

    /**
     * Интервал из заголовка `profile-update-interval`: целое число часов без букв.
     * `1` — это `#refresh: 1h`; 0 — заголовка нет или он некорректен.
     */
    private fun parseProfileUpdateInterval(raw: String?): Int {
        val hours = raw.orEmpty().trim().trim('"', '\'').toIntOrNull() ?: return 0
        if (hours <= 0) return 0
        return (hours * 60).coerceAtMost(MAX_REFRESH_MINUTES)
    }
}
