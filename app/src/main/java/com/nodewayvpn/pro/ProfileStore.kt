package com.nodetun.vpn

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Хранилище профилей и подписок.
 *
 * Данные небольшие, поэтому держат их одним JSON-массивом в SharedPreferences.
 * Все методы синхронизированы: к хранилищу обращаются и JS-мост (фоновый поток
 * WebView), и поток загрузки подписки.
 */
class ProfileStore(
    context: Context? = null,
    sharedPreferences: SharedPreferences? = null,
) {

    private val sp: SharedPreferences = sharedPreferences
        ?: requireNotNull(context) { "ProfileStore requires either Context or SharedPreferences" }
            .applicationContext
            .getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    var profiles: List<ServerProfile>
        get() = synchronized(lock) { read(KEY_PROFILES) { ServerProfile.fromJson(it) } }
        private set(value) = synchronized(lock) { write(KEY_PROFILES, value.map { it.toJson() }) }

    var subscriptions: List<SubscriptionSource>
        get() = synchronized(lock) { read(KEY_SUBSCRIPTIONS) { SubscriptionSource.fromJson(it) } }
        private set(value) = synchronized(lock) { write(KEY_SUBSCRIPTIONS, value.map { it.toJson() }) }

    /** Профиль, выбранный пользователем (подсвечивается в списке). */
    var selectedProfileId: String
        get() = synchronized(lock) { sp.getString(KEY_SELECTED, "").orEmpty() }
        set(value) = synchronized(lock) { sp.edit().putString(KEY_SELECTED, value).apply() }

    /**
     * Момент установки текущего подключения (мс), 0 — подключения нет.
     *
     * Хранится, чтобы счётчик времени не сбрасывался при перезапуске UI.
     */
    var connectedAt: Long
        get() = synchronized(lock) { sp.getLong(KEY_CONNECTED_AT, 0L) }
        set(value) = synchronized(lock) { sp.edit().putLong(KEY_CONNECTED_AT, value).apply() }

    /**
     * Подписки, которые сейчас грузятся — только для UI, не сохраняется.
     * Пока подписка в этом множестве, кнопка «Обновить» показывает спиннер.
     */
    val loadingSubscriptions: MutableSet<String> =
        Collections.synchronizedSet(mutableSetOf<String>())

    // region profiles

    fun profile(id: String): ServerProfile? = profiles.firstOrNull { it.id == id }

    /**
     * Добавляет ссылки, игнорируя дубликаты (та же ссылка уже есть).
     *
     * @return количество действительно добавленных профилей.
     */
    fun addProfiles(
        links: List<String>,
        names: Map<String, String>,
        source: ServerProfile.Source,
        subscriptionId: String?,
    ): Int = synchronized(lock) {
        val current = profiles
        val known = current.map { it.link }.toHashSet()
        val fresh = links.distinct().filter { known.add(it) }.map { link ->
            ServerProfile.create(
                link = link,
                name = names[link].orEmpty(),
                source = source,
                subscriptionId = subscriptionId,
            )
        }
        if (fresh.isNotEmpty()) {
            profiles = current + fresh
        }
        fresh.size
    }

    fun removeProfile(id: String) {
        synchronized(lock) {
            profiles = profiles.filterNot { it.id == id }
            if (selectedProfileId == id) selectedProfileId = ""
        }
    }

    /**
     * Создаёт новый ручной профиль (`id == null`) или обновляет существующий.
     * При обновлении `subscriptionId` и `source` сохраняются.
     */
    fun saveProfile(id: String?, link: String, name: String): ServerProfile = synchronized(lock) {
        val current = profiles
        val targetId = id?.takeIf { it.isNotBlank() }
        val existing = if (targetId != null) current.firstOrNull { it.id == targetId } else null

        val updated = if (existing != null) {
            existing.copy(
                link = link,
                name = name,
            )
        } else {
            ServerProfile.create(
                link = link,
                name = name,
                source = ServerProfile.Source.MANUAL,
                subscriptionId = null,
            )
        }

        profiles = if (existing != null) {
            current.map { if (it.id == existing.id) updated else it }
        } else {
            current + updated
        }

        updated
    }

    

    /** Заменяет профили подписки на свежие, сохраняя выбор пользователя. */
    fun replaceSubscriptionProfiles(subscriptionId: String, fresh: List<ServerProfile>) {
        synchronized(lock) {
            val kept = profiles.filter { it.subscriptionId != subscriptionId }
            profiles = kept + fresh
            if (selectedProfileId.isNotEmpty() && profile(selectedProfileId) == null) {
                selectedProfileId = ""
            }
        }
    }

    // endregion

    // region subscriptions

    fun addSubscription(source: SubscriptionSource): SubscriptionSource = synchronized(lock) {
        subscriptions.firstOrNull { it.url == source.url }?.let { return it }
        subscriptions = subscriptions + source
        source
    }

    fun subscription(id: String): SubscriptionSource? = subscriptions.firstOrNull { it.id == id }

    fun removeSubscription(id: String) {
        synchronized(lock) {
            subscriptions = subscriptions.filterNot { it.id == id }
            profiles = profiles.filterNot { it.subscriptionId == id }
            lastAutoAttemptAt.remove(id)
        }
    }

    /** Когда подписку последний раз пытались обновить автоматически (id -> мс). Только в памяти. */
    private val lastAutoAttemptAt = ConcurrentHashMap<String, Long>()

    /** Запоминает автоматическую попытку: от неё считается пауза перед повтором при сбое. */
    fun markAutoAttempt(id: String) {
        lastAutoAttemptAt[id] = System.currentTimeMillis()
    }

    /**
     * Момент, когда подписку пора обновлять автоматически (мс, wall clock).
     *
     * Единственное место, где считается срок: по нему и планировщик в Activity,
     * и отсчёт на странице, поэтому они не расходятся. Подписка, которая ещё не
     * обновлялась, просрочена сразу. После неудачной попытки `updatedAt` не
     * меняется, и пауза перед повтором не даёт дёргать сервер на каждом тике.
     */
    fun nextRefreshAt(source: SubscriptionSource): Long {
        val byInterval = if (source.updatedAt > 0L) {
            source.updatedAt + maxOf(source.refreshMillis, MIN_REFRESH_INTERVAL_MS)
        } else {
            0L
        }
        val retryAt = lastAutoAttemptAt[source.id]?.plus(RETRY_AFTER_ATTEMPT_MS) ?: 0L
        return maxOf(byInterval, retryAt)
    }

    fun updateSubscription(source: SubscriptionSource) {
        synchronized(lock) {
            subscriptions = subscriptions.map { if (it.id == source.id) source else it }
        }
    }

    // endregion

    fun toUiModel(activeProfileId: String): JSONObject = JSONObject().apply {
        val subscriptionNames = subscriptions.associate { it.id to it.name }
        put("connectedAt", connectedAt)

        put("profiles", JSONArray().apply {
            profiles.forEach { profile ->
                val xray = runCatching { XrayProfiles.parse(profile.link) }.getOrNull()
                val olcrtc = runCatching { OlcrtcProfile.parse(profile.link) }.getOrNull()
                put(JSONObject().apply {
                    put("id", profile.id)
                    put("name", profile.resolveName())
                    put("detail", profile.describe())
                    put("source", profile.source.code)
                    put("fromSubscription", profile.subscriptionId != null)
                    put("subscriptionId", profile.subscriptionId ?: JSONObject.NULL)
                    put("subscriptionName", profile.subscriptionId
                        ?.let { subscriptionNames[it].orEmpty() }
                        .orEmpty())
                    // Тип ядра: UI по нему рисует подпись и поля карточки.
                    put("type", profile.scheme)
                    // Детали для карточки «i» в профиле.
                    put("address", when (xray) {
                        is VlessProfile -> xray.address
                        is VmessProfile -> xray.address
                        is TrojanProfile -> xray.address
                        is ShadowsocksProfile -> xray.address
                        is SocksProfile -> xray.address
                        is HttpProfile -> xray.address
                        else -> olcrtc?.roomLabel.orEmpty()
                    })
                    put("port", when (xray) {
                        is VlessProfile -> xray.port
                        is VmessProfile -> xray.port
                        is TrojanProfile -> xray.port
                        is ShadowsocksProfile -> xray.port
                        is SocksProfile -> xray.port
                        is HttpProfile -> xray.port
                        else -> 0
                    })
                    put("network", when (xray) {
                        is VlessProfile -> xray.network
                        is VmessProfile -> xray.network
                        is TrojanProfile -> xray.network
                        is ShadowsocksProfile -> xray.network
                        is SocksProfile -> ""
                        is HttpProfile -> ""
                        else -> ""
                    })
                    put("security", when (xray) {
                        is VlessProfile -> xray.security
                        is VmessProfile -> xray.security
                        is TrojanProfile -> xray.security
                        is HttpProfile -> if (xray.tls) "tls" else "none"
                        else -> ""
                    })
                    put("sni", when (xray) {
                        is VlessProfile -> xray.sni
                        is VmessProfile -> xray.sni
                        is TrojanProfile -> xray.sni
                        else -> ""
                    })
                    put("method", when (xray) {
                        is ShadowsocksProfile -> xray.method
                        else -> ""
                    })
                    put("username", when (xray) {
                        is SocksProfile -> xray.username
                        else -> ""
                    })
                    put("provider", olcrtc?.provider.orEmpty())
                    put("transport", olcrtc?.transport.orEmpty())
                    put("room", olcrtc?.room.orEmpty())
                    put("link", profile.link)
                })
            }
        })
        put("subscriptions", JSONArray().apply {
            subscriptions.forEach { subscription ->
                put(JSONObject().apply {
                    put("id", subscription.id)
                    put("name", subscription.name)
                    put("url", subscription.url)
                    // Полный URL в настройках не показываем — только домен, он помещается в строку.
                    put("host", hostOf(subscription.url))
                    // Настройки сами считают обратный отсчёт, поэтому шлём сырые числа.
                    // Готовые подписи замерзали на момент отправки состояния:
                    // «обновлено 2 мин назад» не старело, пока страница жива.
                    put("refreshMinutes", subscription.refreshMinutes)
                    put("updatedAt", subscription.updatedAt)
                    // addedAt — опора для отсчёта, пока подписка не обновлялась ни разу.
                    put("addedAt", subscription.addedAt)
                    // Готовый срок следующего обновления: страница показывает по нему отсчёт,
                    // чтобы он совпадал с тем, когда обновление реально начнётся.
                    put("nextRefreshAt", if (subscription.refreshMinutes > 0) nextRefreshAt(subscription) else 0L)
                    // true, пока подписка грузится: кнопка «Обновить» показывает спиннер.
                    put("loading", loadingSubscriptions.contains(subscription.id))
                    put("count", profiles.count { it.subscriptionId == subscription.id })
                })
            }
        })
        put("selectedProfileId", selectedProfileId)
        put("activeProfileId", activeProfileId)
    }

    // region persistence

    private fun <T> read(key: String, factory: (JSONObject) -> T): List<T> {
        val raw = sp.getString(key, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    runCatching { factory(array.getJSONObject(index)) }.getOrNull()?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun write(key: String, items: List<JSONObject>) {
        sp.edit().putString(key, JSONArray(items).toString()).apply()
    }

    // endregion

    /** Домен из URL подписки: полная ссылка в списке не помещается, домен — да. */
    private fun hostOf(url: String): String = runCatching {
        URI(url).host.orEmpty()
    }.getOrDefault("").ifBlank { url }

    private companion object {
        const val NAME = "nodeway_profiles"
        const val KEY_PROFILES = "profiles"
        const val KEY_SUBSCRIPTIONS = "subscriptions"
        const val KEY_SELECTED = "selected_profile_id"
        const val KEY_CONNECTED_AT = "connected_at"

        /** Ниже этого интервала не обновляем, даже если сервер просит `#refresh: 1m`. */
        const val MIN_REFRESH_INTERVAL_MS = 15 * 60_000L

        /** Пауза перед повтором автообновления, если прошлая попытка не удалась. */
        const val RETRY_AFTER_ATTEMPT_MS = 5 * 60_000L
    }
}