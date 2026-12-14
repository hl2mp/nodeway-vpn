package com.nodetun.vpn

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.net.VpnService
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.app.AlertDialog
import android.content.DialogInterface
import android.widget.Toast
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject

import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Single screen host for the WebView UI (`assets/m3.html` or `assets/index_ios17.html`,
 * per the `uiStyle` preference).
 *
 * The activity is a thin shell: it renders the HTML, keeps the list of imported
 * profiles in [ProfileStore], forwards user actions to [NodewayVpnService] and
 * pushes state changes back into the page.
 */
class MainActivity : AppCompatActivity(), VpnWebBridge.Host {

    private lateinit var webView: WebView
    private lateinit var store: ProfileStore

    private val network = Executors.newSingleThreadExecutor()

    /**
     * Отдельный поток для списка приложений и иконок.
     *
     * Он не связан с сетью: тяжёлая отрисовка иконок не должна задерживать загрузку подписки.
     */
    private val appsExecutor = Executors.newSingleThreadExecutor()

    /** Пользовательские настройки: последняя ссылка и раздельное туннелирование. */
    private lateinit var prefs: Prefs

    private val hwid: String
        get() = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID).orEmpty()

    /** Список установленных приложений, пересчитывается только после смены настроек. */
    @Volatile
    private var installedAppsCache: List<InstalledApp>? = null

    /**
     * Версия ядра olcrtc, узнаётся один раз за жизнь процесса.
     *
     * Пусто, пока бинарник не ответил: спрашивать его из потока страницы нельзя.
     */
    @Volatile
    private var olcrtcVersionText: String = ""

    /** Высота статус-бара и нижней панели навигации в CSS-пикселях. */
    private var insetTop = 0
    private var insetBottom = 0

    /** Подписки, которые уже грузятся — чтобы не запускать загрузку дважды. */
    private val subscriptionsInFlight = Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Планировщик автообновления подписок: раз в минуту смотрим, какие из них
     * д��яли интервал из директивы `#refresh`, и обновляем их.
     */
    private val refreshHandler = Handler(Looper.getMainLooper())

    private val refreshTick = Runnable {
        refreshDueSubscriptions()
        scheduleNextRefreshCheck()
    }

    /** Активность на экране: пока false, планировщик не перезаводится. */
    @Volatile
    private var refreshActive = false

    /** Источник журнала: строки от обоих ядер и от сервиса. */
    private val journalListener = Journal.Listener { entries -> pushJournal(entries) }

    /**
     * Записи журнала, ждущие отправки в страницу.
     *
     * Ядра пишут построчно, а каждый вызов `evaluateJavascript` — это переход в JS,
     * поэтому записи копятся и уходят пачкой.
     */
    private val journalQueue = ArrayDeque<Journal.Entry>()

    private var journalFlushScheduled = false

    private val journalFlush = Runnable {
        journalFlushScheduled = false
        val batch = synchronized(journalQueue) {
            val out = journalQueue.toList()
            journalQueue.clear()
            out
        }
        if (batch.isNotEmpty()) pushJournalEntries("onJournalEntries", batch)
    }

    /** Состояние туннеля — нужно для горячей смены профиля. */
    private var vpnState: String = VpnState.DISCONNECTED.code

    /** Ход проверки профилей: очередь, текущий и уже полученные отклики. */
    private var pingProgress: PingProgress = PingProgress()

    /** Профиль, к которому относится текущее подключение. */
    private var activeProfileId: String = ""
    private var pendingProfileId: String = ""

    // --- Обновления ---

    /** Скачиватель APK. */
    private lateinit var apkDownloader: ApkDownloader

    /** Ссылка на скачивание. */
    private var updateDownloadUrl = ""
    /** Имя файла APK. */
    private var updateFileName = ""
    /** Путь к скачанному файлу. */
    private var updateLocalFile = ""
    /** Идёт ли загрузка сейчас. */
    private var updateDownloading = false

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val profileId = pendingProfileId
            pendingProfileId = ""
            val profile = store.profile(profileId)
            if (result.resultCode == RESULT_OK && profile != null) {
                store.selectedProfileId = profile.id
                activeProfileId = profile.id
                NodewayVpnService.start(this, profile.link, profile.id)
                pushProfiles()
            } else {
                pushState(VpnState.ERROR.code, "Не выдано разрешение на VPN")
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional */ }

    /** Запуск нативного сканера QR-кодов. */
    private val qrScanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val qrText = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_RESULT) ?: return@registerForActivityResult
                handleQrResult(qrText)
            }
        }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getStringExtra(NodewayVpnService.EXTRA_STATE) ?: return
            val message = intent.getStringExtra(NodewayVpnService.EXTRA_MESSAGE)
            applyVpnState(
                state = state,
                message = message,
                profileId = intent.getStringExtra(NodewayVpnService.EXTRA_PROFILE_ID).orEmpty(),
                connectedAt = intent.getLongExtra(NodewayVpnService.EXTRA_CONNECTED_AT, 0L),
                latencyMs = intent.getIntExtra(NodewayVpnService.EXTRA_LATENCY_MS, 0),
                ping = pingFrom(intent),
            )
        }
    }

    /**
     * Применяет состояние туннеля ко всем полям и отдаёт его странице и журналу.
     *
     * Путь общий для события от сервиса и для снимка при пересоздании Activity,
     * иначе после смахивания из недавних восстановилось бы не всё.
     */
    private fun applyVpnState(
        state: String,
        message: String?,
        profileId: String,
        connectedAt: Long,
        latencyMs: Int = 0,
        ping: PingProgress = PingProgress(),
    ) {
        // Активный профиль приходит из сервиса: при перезапуске он иначе терялся.
        activeProfileId = profileId
        vpnState = state
        store.connectedAt = connectedAt
        pingProgress = ping
        // Во время проверки профилей список не перерисовываем. Событие приходит
        // дважды на профиль, и каждая перерисовка создаёт строки заново вместе с
        // «галочкой» выбранного — тот мигал бы на глазах. Данные профилей при
        // проверке не меняются, меняются только плашки, а они обновляются точечно.
        if (state != VpnState.PINGING.code) {
            pushProfiles()
        }
        pushState(state, message, latencyMs)
        // Состояние пишем в журнал здесь, а не в странице: записи переживают
        // перезагрузку WebView и попадают в общий буфер с логами ядер.
        if (message != null) {
            Journal.append(
                Journal.SOURCE_APP,
                message,
                if (state == VpnState.ERROR.code) Journal.LEVEL_ERROR else null,
            )
        }
    }

    /**
     * Забирает состояние у сервиса, если он пережил эту Activity.
     *
     * Смахивание из недавних убивает Activity, но не процесс с foreground-сервисом,
     * так что туннель продолжает работать и молчит — без этого вызова новая
     * Activity до первого события показывала бы «Отключено».
     */
    private fun restoreVpnStateFromService() {
        val snapshot = NodewayVpnService.snapshot
        // Сервис не поднимался: менять нечего, иначе затёрли бы время подключения.
        if (snapshot.state == VpnState.DISCONNECTED && store.connectedAt <= 0L) return
        applyVpnState(
            state = snapshot.state.code,
            // Сообщение не восстанавливаем: оно уже было записано в журнал.
            message = null,
            profileId = snapshot.profileId,
            connectedAt = snapshot.connectedAt,
            latencyMs = snapshot.latencyMs,
            ping = PingProgress(snapshot.pingIndex, snapshot.pingTotal, snapshot.pingProfileId, snapshot.pingResults),
        )
    }

    /** Разбирает прогресс проверки из широковещания сервиса. */
    private fun pingFrom(intent: Intent) = PingProgress(
        index = intent.getIntExtra(NodewayVpnService.EXTRA_PING_INDEX, 0),
        total = intent.getIntExtra(NodewayVpnService.EXTRA_PING_TOTAL, 0),
        profileId = intent.getStringExtra(NodewayVpnService.EXTRA_PING_PROFILE_ID).orEmpty(),
        results = @Suppress("UNCHECKED_CAST")
        (intent.getSerializableExtra(NodewayVpnService.EXTRA_PING_RESULTS) as? HashMap<String, Int>)
            ?.toMap() ?: emptyMap(),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        store = ProfileStore(this)
        prefs = Prefs(this)
        apkDownloader = ApkDownloader(this)
        // Вид панелей — сразу по теме приложения: enableEdgeToEdge() смотрел на
        // системную, а при выбранной теме они расходятся.
        applySystemBars(pageTheme() == "dark")
        // Настройка журнала применяется раньше любой записи в него.
        Journal.enabled = prefs.journalEnabled
        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )

            // WebView растянут под системные панели, а отступы сообщаются странице
            // через `setInsets`: в WebView `env(safe-area-inset-*)` пустой.
            fitsSystemWindows = false

            setBackgroundColor(BACKGROUND_COLOR)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                disableForceDark(this)
            }
            if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    // Первая отрисовка может обогнать применение инсетов.
                    pushInsets()
                    // Режим оформления уже задан адресом страницы, а сделанный
                    // выбор подписан в строке настроек — его страница узнаёт отсюда.
                    pushTheme(pageTheme(), prefs.themeMode)
                    // Стиль задан адресом страницы, но подписан в настройках должен быть он сам.
                    pushUiStyle(prefs.uiStyle)
                    // Версия ядра olcrtc могла прийти до загрузки страницы — подписываем заново.
                    pushOlcrtcVersion()
                    // Страница перерисована — отдаём ей журнал целиком, без дублей.
                    startJournal()
                }

                /**
                 * Иконки приложений отдаём сами, из PackageManager.
                 *
                 * Перехват вместо моста с base64: браузер сам решает, что грузить и
                 * когда, поэтому перерисовка списка не ждёт ответа из JS, а иконка
                 * не едет туда-обратно строкой.
                 */
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? =
                    AppIcons.packageOf(request.url.toString())
                        ?.let { AppIcons.respond(this@MainActivity, it) }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.d(TAG, "web: ${message.message()}")
                    return true
                }

                // Перехватываем нативный alert() из JS, чтобы не показывать
                // убогое системное диалоговое окно («The page at file:// says»).
                // Вся обратная связь с пользователем идёт через кастомные модалки в index_ios17.html.
                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                    Log.d(TAG, "js alert: $message")
                    result.confirm()
                    return true
                }
            }
            addJavascriptInterface(VpnWebBridge(this@MainActivity), BRIDGE_NAME)
        }
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            insetTop = bars.top
            insetBottom = bars.bottom
            pushInsets()
            insets
        }

        ContextCompat.registerReceiver(
            this,
            stateReceiver,
            IntentFilter(NodewayVpnService.ACTION_STATE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // Сверяемся с сервисом до загрузки страницы: он переживает смахивание
        // из недавних, а событий больше не присылает.
        restoreVpnStateFromService()

        // Deeplink разбираем до загрузки страницы: при первом открытии она читает
        // снимок состояния, и подписка попадёт в него уже добавленной.
        // Саму ссылку стираем: иначе следующий запуск процеса добавил бы её снова.
        handleImportLink(intent)
        intent.data = null

        webView.loadUrl(pageUrl())
        // Список приложений считается сразу, чтобы лист выбора открывался мгновенно.
        warmInstalledAppsCache()
        // Версию ядра olcrtc тоже узнаём сразу: она нужна в настройках.
        loadOlcrtcVersion()
        // Проверка обновлений приложения (в фоне, не блокирует UI).
        Thread({
            // Если обновление уже найдено ранее и сохранено — показываем баннер
            // без сетевой проверки ( пользователь мог закрыть баннер, не обновляясь).
            // Показываем кеш только если версия из кеша действительно новее текущей:
            // иначе после установки обновления баннер будет показываться бесконечно.
            if (prefs.updateAvailable && prefs.updateVersion.isNotBlank() &&
                UpdateChecker.isNewer(prefs.updateVersion, BuildConfig.VERSION_NAME)) {
                runOnUiThread {
                    pushUpdateAvailable(
                        prefs.updateVersion,
                        prefs.updateFileName,
                        prefs.updateFileSize,
                    )
                }
            } else {
                // Сбрасываем устаревший флаг, если версия из кеша уже не актуальна.
                if (prefs.updateAvailable) {
                    prefs.updateAvailable = false
                }
                val hasUpdate = UpdateChecker.checkForUpdates(this@MainActivity)
                if (hasUpdate) {
                    runOnUiThread {
                        pushUpdateAvailable(
                            prefs.updateVersion,
                            prefs.updateFileName,
                            prefs.updateFileSize,
                        )
                    }
                }
            }
        }, "update-checker").apply {
            isDaemon = true
            start()
        }
        requestNotificationPermissionIfNeeded()
    }

    /**
     * Режим оформления страницы: светлый или тёмный.
     *
     * Приходит адресом, а не вызовом после загрузки: иначе на тёмной теме
     * система успела бы показать светлый фон. Позже, при смене темы системы,
     * режим догоняется через setUiMode — активность не пересоздаётся, потому
     * что uiMode помечен в манифесте как configChanges.
     */
    private fun pageTheme(): String {
        // Явный выбор пользователя перекрывает системный, иначе берём системный.
        when (prefs.themeMode) {
            "light" -> return "light"
            "dark" -> return "dark"
        }
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return if (night == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
    }

    /** Файл страницы по выбранному стилю интерфейса. Неизвестный стиль — Material 3. */
    private fun themeHtmlFile(): String =
        if (prefs.uiStyle == "ios17") "index_ios17.html" else "m3.html"

    /**
     * Адрес страницы со стилем и темой.
     *
     * Тема уходит параметром, а не вызовом после загрузки: иначе первая
     * отрисовка успевала бы показаться в чужом режиме. Страница `page`
     * нужна только переключению стиля — так после перезагрузки выбор
     * делается на том же экране настроек, где его только что нажали.
     * Сама страница посторонние значения `page` игнорирует.
     */
    private fun pageUrl(page: String? = null): String {
        val url = "file:///android_asset/${themeHtmlFile()}?theme=${pageTheme()}"
        return if (page.isNullOrBlank()) url else "$url&page=$page"
    }


    /**
     * Вид системных панелей — по теме приложения, а не по системной.
     *
     * `enableEdgeToEdge()` выбирает его один раз, по теме системы, и активность при
     * её смене не пересоздаётся. Поэтому при выборе темы в приложении вид панелей
     * надо обновлять самому: иначе на светлой странице в тёмной системе остаются
     * белые иконки статус-бара, а на тёмной — тёмные, и полосы не читаются.
     */
    private fun applySystemBars(dark: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    /**
     * Выключает принудительную тёмную тему WebView: оформление задаёт приложение.
     *
     * Иначе на Android 10 — и при включённой в настройках разработчика
     * «Принудительной тёмной теме» — WebView перекрашивает страницу сам,
     * разворачивая цвета. Страница не описывает `prefers-color-scheme`: режим
     * приходит атрибутом `data-theme`, — и для WebView она выглядит страницей
     * без поддержки тёмной темы, а значит кандидатом на перекрашивание.
     */
    // setForceDark помечен устаревшим, но на WebView от Android 10 это единственный
    // доступный способ; на новых WebView его заменяет algorithmic darkening.
    @Suppress("DEPRECATION")
    private fun disableForceDark(settings: WebSettings) {
        /*
         * Платформенный вызов идёт первым и без проверки версии WebView.
         *
         * На Android 10 со старым WebView проверки WebViewFeature не проходят:
         * algorithmic darkening появился только в WebView 105, а FORCE_DARK на
         * приложениях с targetSdk от 33 WebView игнорирует. Остаётся платформенное
         * свойство — единственное, что ещё действует там, где всё остальное нет.
         */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            settings.forceDark = WebSettings.FORCE_DARK_OFF
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(settings, WebSettingsCompat.FORCE_DARK_OFF)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
        }
        /*
         * Стратегия запрещает перекрашивание целиком: WebView берёт тему у самой
         * страницы и рисует ровно то, что она выдала, даже если попросили тёмную,
         * а страница ответила светлой. Именно этот случай и возникает при выборе
         * светлой темы в приложении при тёмной системной.
         */
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
            WebSettingsCompat.setForceDarkStrategy(
                settings,
                WebSettingsCompat.DARK_STRATEGY_WEB_THEME_DARKENING_ONLY,
            )
        }
    }

    /**
     * Применяет выбор темы из настроек.
     *
     * Странице уходят два значения: какой режим действует сейчас (setUiMode)
     * и какой выбран (onThemeMode — им подписан пункт настроек). При SYSTEM
     * действующий меняется сам вслед за системой, поэтому его и спрашиваем заново.
     */
    override fun onSetThemeModeRequested(mode: String) {
        val applied = when (mode) {
            "light", "dark" -> {
                prefs.themeMode = mode
                mode
            }
            else -> {
                prefs.themeMode = "system"
                pageTheme()
            }
        }
        pushTheme(applied, prefs.themeMode)
    }

    /**
     * Применяет выбор стиля интерфейса из настроек.
     *
     * Стиль — это другой HTML-файл, поэтому применяется перезагрузкой:
     * страница при загрузке читает снимок uiState, а onPageFinished заново
     * отдаёт ей тему, стиль, инсеты и журнал. Профили, состояние туннеля
     * и ход проверки живут в нативе и переживают перезагрузку; теряется
     * только эфемерное состояние страницы (открытые шторки, скролл).
     * Адрес сразу несёт page=pageSettings, чтобы выбор продолжился на
     * том же экране настроек уже в новом стиле.
     *
     * Вызов приходит из потока WebView, поэтому loadUrl — через UI-поток.
     */
    override fun onSetUiStyleRequested(style: String) {
        val next = if (style == "ios17") "ios17" else "m3"
        if (next == prefs.uiStyle) return
        prefs.uiStyle = next
        runOnUiThread {
            runCatching { webView.loadUrl(pageUrl("pageSettings")) }
        }
    }


    override fun onCheckUpdateRequested() {
        Thread({
            // Ручная проверка игнорирует кеш 24 часа.
            val hasUpdate = UpdateChecker.checkForUpdates(this@MainActivity, force = true)
            runOnUiThread {
                if (hasUpdate || prefs.updateAvailable) {
                    // Обновление найдено только что или уже было сохранено ранее.
                    pushUpdateAvailable(
                        prefs.updateVersion,
                        prefs.updateFileName,
                        prefs.updateFileSize,
                    )
                } else {
                    runCatching { webView.evaluateJavascript("window.onUpdateNotAvailable && window.onUpdateNotAvailable();", null) }
                }
            }
        }, "update-check-manual").apply {
            isDaemon = true
            start()
        }
    }

    override fun onStartUpdate() {
        startUpdate()
    }

    override fun onCancelUpdate() {
        cancelUpdate()
    }

    override fun onInstallUpdate() {
        installUpdate()
    }

    /** Сообщает странице и режим оформления, и сделанный выбор. */
    private fun pushTheme(applied: String, chosen: String) {
        val script = "window.setUiMode && window.setUiMode('$applied');" +
                "window.onThemeMode && window.onThemeMode('$chosen');"
        // Выбор приходит из JS-моста, а тот зовётся в отдельном потоке WebView:
        // evaluateJavascript оттуда не работает, и без переноса вызов просто теряется.
        runOnUiThread {
            applySystemBars(applied == "dark")
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    /** Сообщает странице выбранный стиль — им подписан пункт настроек. */
    private fun pushUiStyle(style: String) {
        val script = "window.onUiStyle && window.onUiStyle('$style');"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }


    /**
     * Узнаёт версию ядра olcrtc и отдаёт её странице.
     *
     * Отдельным потоком: бинарник запускается процессом, а спрашивать его из
     * потока WebView нельзя — там нельзя ждать. Своего потока, а не сетевого:
     * загрузка подписки умеет занять поток надолго, а версия нужна сразу.
     */
    private fun loadOlcrtcVersion() {
        Thread({
            val version = OlcrtcProcess.version(this@MainActivity)
            runOnUiThread {
                olcrtcVersionText = version
                pushOlcrtcVersion()
            }
        }, "olcrtc-version").apply {
            isDaemon = true
            start()
        }
    }

    /** Сообщает странице версию ядра olcrtc. */
    private fun pushOlcrtcVersion() {
        val displayVersion = olcrtcVersionText.let { v ->
            if (v.isNotEmpty()) v.split("-").first() else "—"
        }
        val script = "window.onOlcrtcVersion && window.onOlcrtcVersion('${escape(displayVersion)}');"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    /** Сообщает странице о доступном обновлении. */
    private fun pushUpdateAvailable(version: String, fileName: String, fileSize: Long) {
        val sizeText = if (fileSize > 0) " (${fileSize / 1024 / 1024} МБ)" else ""
        val script = "window.onUpdateAvailable && window.onUpdateAvailable('${escape(version)}', '${escape(fileName)}', '${escape(sizeText)}');"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    /** Начать скачивание обновления. */
    fun startUpdate() {
        if (updateDownloading || prefs.updateDownloadUrl.isBlank()) return
        updateDownloading = true
        runOnUiThread {
            pushUpdateDownloading(true)
        }
        apkDownloader.download(
            prefs.updateDownloadUrl,
            prefs.updateFileName,
            onProgress = { percent ->
                runOnUiThread { pushUpdateProgress(percent) }
            },
            onFinish = { file ->
                runOnUiThread {
                    updateDownloading = false
                    if (file != null) {
                        updateLocalFile = file.absolutePath
                        pushUpdateDownloaded()
                    } else {
                        pushUpdateDownloading(false)
                    }
                }
            }
        )
    }

    /** Отменить скачивание. Удаляет частично скачанный файл. */
    fun cancelUpdate() {
        apkDownloader.cancel()
        updateDownloading = false
        updateLocalFile = ""
        // Удаляем недокачанный файл, чтобы не занимал место в кэше.
        val partial = File(applicationContext.cacheDir, prefs.updateFileName)
        if (partial.exists()) partial.delete()
        runOnUiThread { pushUpdateDownloading(false) }
    }

    /** Установить скачанный APK через системный диалог установки (Intent.ACTION_VIEW). */
    fun installUpdate() {
        val file = File(updateLocalFile)
        if (!file.exists()) return

        // Проверка разрешения на установку из неизвестных источников (API 26+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            requestInstallUnknownAppsPermission()
            return
        }

        try {
            val uri = FileProvider.getUriForFile(this, "com.nodetun.vpn.fileprovider", file)

            // Попытка 1: ACTION_INSTALL_PACKAGE — прямой вызов системного установщика APK
            val installIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (packageManager.resolveActivity(installIntent, 0) != null) {
                startActivity(installIntent)
                return
            }

            // Попытка 2: ACTION_VIEW с MIME-типом — альтернативный способ
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package.archive")
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (packageManager.resolveActivity(viewIntent, 0) != null) {
                startActivity(viewIntent)
            } else {
                Log.w(TAG, "No activity found to handle APK install intent")
                Toast.makeText(this, "Не найдено приложение для установки APK", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install APK", e)
            Toast.makeText(this, "Ошибка установки APK", Toast.LENGTH_LONG).show()
        }
    }

    /** Запрашивает разрешение на установку из неизвестных источников (API 26+). */
    private fun requestInstallUnknownAppsPermission() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${packageName}")
        }
        if (intent.resolveActivity(packageManager) != null) {
            AlertDialog.Builder(this)
                .setTitle("Установка из неизвестных источников")
                .setMessage("Для обновления приложения необходимо разрешить установку APK из этого источника.")
                .setPositiveButton("В настройки") { _, _ -> startActivity(intent) }
                .setNegativeButton("Отмена") { _, _ -> }
                .setCancelable(false)
                .show()
        } else {
            Log.w(TAG, "No activity to handle ACTION_MANAGE_UNKNOWN_APP_SOURCES")
        }
    }

    /** Сообщает странице состояние скачивания. */
    private fun pushUpdateDownloading(downloading: Boolean) {
        val script = "window.onUpdateDownloading && window.onUpdateDownloading($downloading);"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    /** Сообщает странице прогресс скачивания. */
    private fun pushUpdateProgress(percent: Int) {
        val script = "window.onUpdateProgress && window.onUpdateProgress($percent);"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    /** Сообщает странице, что скачивание завершено. */
    private fun pushUpdateDownloaded() {
        val script = "window.onUpdateDownloaded && window.onUpdateDownloaded();"
        runOnUiThread {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Активность выживает при смене темы, значит сообщить о ней должна страница.
        // При явном выборе темы это пустая перерисовка: так система не может
        // переопределить то, что выбрал пользователь.
        pushTheme(pageTheme(), prefs.themeMode)
    }

    /**
     * Ссылка приходит в уже открытое приложение: Activity в singleTop, а без
     * этого переопределения вторая ссылка просто потерялась бы.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == "com.nodetun.vpn.action.INSTALL_RESULT") {
            val status = intent.getIntExtra("android.content.pm.extra.STATUS", -1)
            val msg = when (status) {
                2 -> "Установка успешно завершена"
                1 -> "Ожидание действия пользователя"
                else -> "Ошибка установки (статус $status)"
            }
            Log.d(TAG, "Install result: $msg")
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        } else {
            handleImportLink(intent)
            intent.data = null
        }
    }

    override fun onStart() {
        super.onStart()
        // Страница к этому моменту могла ещё не загрузиться, но на повторном
        // показе состояние сверяется снова — на случай смены между onStart и onResume.
        restoreVpnStateFromService()
        // Первая проверка сразу, а не через минуту: срок мог истечь, пока приложения не было.
        refreshActive = true
        refreshHandler.removeCallbacks(refreshTick)
        refreshHandler.post(refreshTick)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // После возврата на экран страница может пропустить новые записи:
        // onPageFinished не срабатывает повторно, а старые логи уже ушли.
        // Обновляем подписку и отдаём накопленное, чтобы журнал не замолкал.
        startJournal()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onStop() {
        refreshActive = false
        refreshHandler.removeCallbacks(refreshTick)
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(stateReceiver) }
        Journal.unsubscribe(journalListener)
        refreshHandler.removeCallbacks(journalFlush)
        webView.removeJavascriptInterface(BRIDGE_NAME)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        network.shutdownNow()
        appsExecutor.shutdownNow()
        super.onDestroy()
    }

    // region VpnWebBridge.Host — invoked from the WebView JavaScript thread

    override fun onConnectRequested(profileId: String) {
        runOnUiThread { handleConnectRequest(profileId) }
    }

    override fun onDisconnectRequested() {
        runOnUiThread {
            NodewayVpnService.stop(this)
            pushState(VpnState.DISCONNECTING.code, null)
        }
    }

    override fun onPingRequested(profileIds: List<String>) {
        runOnUiThread { handlePingRequest(profileIds) }
    }

    override fun onCancelPingRequested() {
        runOnUiThread { handleCancelPingRequest() }
    }

    /**
     * Останавливает текущую проверку профилей.
     *
     * Вызывается когда пользователь нажал "Остановить" в UI во время пинга.
     * Предыдущее VPN-подключение НЕ восстанавливается.
     */
    private fun handleCancelPingRequest() {
        if (vpnState != VpnState.PINGING.code) return
        NodewayVpnService.cancelPing(this)
        // Мгновенный визуальный отклик до прихода broadcast от сервиса
        pushState(VpnState.DISCONNECTED.code, "Проверка остановлена")
    }

    override fun onProbeLatencyRequested() {
        runOnUiThread {
            if (vpnState == VpnState.CONNECTED.code) {
                NodewayVpnService.probeLatency(this)
            }
        }
    }

    /**
     * Стартует проверку перечисленных профилей.
     *
     * Ссылки и id собираются здесь, в Activity: страница о них ничего не знает,
     * а сервис получает готовые параллельные списки. Состояние туннеля на момент
     * нажатия запоминает уже сам сервис и возвращает как было.
     */
    private fun handlePingRequest(profileIds: List<String>) {
        if (vpnState == VpnState.PINGING.code) return
        val pairs = profileIds.mapNotNull { id -> store.profile(id)?.let { id to it.link } }
        if (pairs.isEmpty()) {
            pushState(VpnState.ERROR.code, "Некого проверять")
            return
        }
        Log.i(TAG, "Ping requested for ${pairs.size} profiles")
        NodewayVpnService.startPing(
            this,
            ids = pairs.map { it.first }.toTypedArray(),
            links = pairs.map { it.second }.toTypedArray(),
        )
    }

    override fun onSelectProfileRequested(id: String) {
        runOnUiThread {
            store.selectedProfileId = id
            pushProfiles()
            // Горячая смена: если туннель уже поднят, сразу переключаемся на новый сервер.
            if (vpnState == VpnState.CONNECTED.code || vpnState == VpnState.CONNECTING.code) {
                store.profile(id)?.let { NodewayVpnService.switchTo(this, it.link, it.id) }
            }
        }
    }

    override fun onImportClipboardRequested(): String {
        val text = readClipboard()
            ?: return result(ok = false, message = "В буфере обмена нет текста")

        // Одна строка http(s) — это подписка, всё остальное — список конфигураций.
        val subscriptionUrl = text.trim().lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
        if (subscriptionUrl != null) {
            val source = store.addSubscription(SubscriptionSource.create(subscriptionUrl))
            pushProfiles()
            loadSubscription(source, isNew = true)
            return result(
                ok = true,
                message = "Загружаем подписку: ${source.url}",
                loading = true,
            )
        }

        val parsed = LinkListParser.parse(text)
        val supported = parsed.supported
        if (supported.isEmpty()) {
            val hint = if (parsed.unsupported.isNotEmpty()) {
                "В буфере только неподдерживаемые ссылки: " +
                    parsed.unsupported.map { it.scheme }.distinct().joinToString()
            } else {
                "В буфере не найдено ни одной vless:// или olcrtc:// ссылки"
            }
            return result(ok = false, message = hint)
        }

        val added = store.addProfiles(
            links = supported.map { it.raw },
            names = supported.associate { it.raw to remarkOf(it.raw, parsed) },
            source = ServerProfile.Source.CLIPBOARD,
            subscriptionId = null,
        )
        pushProfiles()

        val message = when {
            added == 0 -> "Такие ссылки уже были добавлены"
            added < supported.size -> "Добавлено $added из ${supported.size} (остальные уже есть)"
            else -> "Добавлено профилей: $added"
        }
        return result(
            ok = true,
            added = added,
            total = supported.size,
            unsupported = parsed.unsupported.size,
            message = message,
        )
    }

    override fun onScanQrRequested() {
        qrScanLauncher.launch(Intent(this, QrScannerActivity::class.java))
    }


    override fun onRefreshSubscriptionRequested(id: String) {
        val source = store.subscription(id) ?: return
        loadSubscription(source, isNew = false)
    }

    override fun onRemoveSubscriptionRequested(id: String) {
        runOnUiThread {
            store.removeSubscription(id)
            pushProfiles()
            scheduleNextRefreshCheck()
        }
    }

    override fun onRemoveProfileRequested(id: String) {
        runOnUiThread {
            store.removeProfile(id)
            pushProfiles()
        }
    }

    override fun onSaveProfileRequested(id: String?, link: String, name: String): String {
        val trimmedLink = link.trim()
        val trimmedName = name.trim()
        if (trimmedLink.isBlank()) {
            return result(ok = false, message = "Ссылка не может быть пустой")
        }

        val parseResult = runCatching {
            when {
                HttpProfile.isHttpLink(trimmedLink) -> HttpProfile.parse(trimmedLink)
                XrayProfiles.isXrayLink(trimmedLink) -> XrayProfiles.parse(trimmedLink)
                OlcrtcProfile.isOlcrtcLink(trimmedLink) -> OlcrtcProfile.parse(trimmedLink)
                else -> throw IllegalArgumentException("Поддерживаются ссылки vless://, vmess://, trojan://, ss://, socks://, http:// и olcrtc://")
            }
        }
        val error = parseResult.exceptionOrNull()
        if (error != null) {
            return result(ok = false, message = error.message ?: "Ссылка не распознана")
        }

        val savedProfile = store.saveProfile(id?.ifBlank { null }, trimmedLink, trimmedName)

        runOnUiThread {
            pushProfiles()
            if (savedProfile.id == store.selectedProfileId && (vpnState == VpnState.CONNECTED.code || vpnState == VpnState.CONNECTING.code)) {
                NodewayVpnService.switchTo(this, savedProfile.link, savedProfile.id)
            }
        }

        return result(ok = true, message = "Профиль сохранён")
    }

    override fun onReadClipboardText(): String = readClipboard().orEmpty()

    override fun coreVersion(): String = runCatching { XrayCore.version() }.getOrDefault("")

    override fun olcrtcVersion(): String = olcrtcVersionText

    override fun journalEnabled(): Boolean = Journal.enabled

    override fun onSetJournalEnabledRequested(enabled: Boolean): String {
        // Настройка нужна сервису при запуске ядра, а он может быть уже запущен:
        // переключатель применяется к новым подключениям, текущий журнал — сразу.
        prefs.journalEnabled = enabled
        Journal.applyEnabled(enabled)
        pushJournalEnabled()
        return JSONObject().apply { put("enabled", Journal.enabled) }.toString()
    }

    override fun hwidEnabled(): Boolean = prefs.hwidEnabled

    override fun onSetHwidEnabledRequested(enabled: Boolean): String {
        prefs.hwidEnabled = enabled
        pushHwidEnabled()
        return JSONObject().apply { put("enabled", prefs.hwidEnabled) }.toString()
    }

    override fun hwid(): String = if (prefs.hwidEnabled) hwid else ""

    private fun pushHwidEnabled() {
        val enabled = if (prefs.hwidEnabled) "true" else "false"
        runOnUiThread {
            runCatching {
                webView.evaluateJavascript("window.onHwidEnabled && window.onHwidEnabled($enabled);", null)
            }
        }
    }

    override fun appVersion(): String = BuildConfig.VERSION_NAME

    override fun uiState(): String = store.toUiModel(activeProfileId)
        // Состояние туннеля обязано быть в стартовом снимке: события от сервиса
        // приходят только при сменах, а страница переживает перезапуск WebView.
        // Отклик берём из того же снимка — замер может прийти уже после загрузки.
        .put("vpnState", vpnState)
        .put("latency", NodewayVpnService.snapshot.latencyMs)
        .put("ping", pingProgress.toJson())
        .toString()

    /** Готовит прогресс проверки для страницы. */
    private fun PingProgress.toJson(): JSONObject = JSONObject().apply {
        put("running", running)
        put("index", index)
        put("total", total)
        put("profileId", profileId)
        put("results", JSONObject(results as Map<*, *>))
    }

    override fun onGetSplitTunnelSettings(): String {
        // Режим без единого приложения ничего не делает, поэтому приводим к общему.
        if (TunnelMode.fromCode(prefs.tunnelMode) != TunnelMode.ALL && prefs.splitPackages.isEmpty()) {
            prefs.tunnelMode = TunnelMode.ALL.code
        }
        return JSONObject().apply {
            put("mode", prefs.tunnelMode)
            put("packages", JSONArray(prefs.splitPackages.toList()))
            put("selfPackage", packageName)
        }.toString()
    }

    override fun onSetSplitTunnelModeRequested(mode: String): String {
        val next = TunnelMode.fromCode(mode.trim())
        prefs.tunnelMode = next.code
        Log.i(TAG, "Split tunneling mode: ${next.code}")
        restartTunnelWithSplitSettings()
        return splitResult(ok = true)
    }

    override fun onSetPackageSelectedRequested(packageName: String, selected: Boolean): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return splitResult(ok = false, error = "Пустое имя пакета")

        val current = LinkedHashSet(prefs.splitPackages)
        val changed = if (selected) current.add(pkg) else current.remove(pkg)
        if (!changed) return splitResult(ok = true)

        prefs.splitPackages = current
        installedAppsCache = null
        Log.i(TAG, "Split tunneling package ${if (selected) "added" else "removed"}: $pkg")
        restartTunnelWithSplitSettings()
        return splitResult(ok = true)
    }

    override fun onSetSelectedPackagesRequested(packagesJson: String): String {
        val array = runCatching { JSONArray(packagesJson) }.getOrNull()
            ?: return splitResult(ok = false, error = "Не удалось разобрать список")

        val packages = LinkedHashSet<String>()
        for (index in 0 until array.length()) {
            val pkg = array.optString(index).trim()
            if (pkg.isNotEmpty()) packages.add(pkg)
        }
        if (packages == prefs.splitPackages) return splitResult(ok = true)

        prefs.splitPackages = packages
        installedAppsCache = null
        Log.i(TAG, "Split tunneling packages saved: ${packages.size}")
        restartTunnelWithSplitSettings()
        return splitResult(ok = true)
    }

    override fun onListInstalledAppsRequested(includeSystem: Boolean, query: String): String =
        installedAppsJson(includeSystem, query)

    /**
     * Список приложений, отобранный по фильтру и поиску.
     *
     * Отдельная функция нужна и синхронному, и асинхронному пути.
     */
    private fun installedAppsJson(includeSystem: Boolean, query: String): String {
        val selected = prefs.splitPackages
        val needle = query.trim().lowercase()
        val array = JSONArray()
        installedApps().asSequence()
            .filter { includeSystem || !it.system }
            .filter {
                needle.isEmpty() || it.label.lowercase().contains(needle) ||
                    it.pkg.lowercase().contains(needle)
            }
            // Выбранные приложения показываем первыми, остальные - по алфавиту.
            .sortedWith(
                compareByDescending<InstalledApp> { it.pkg in selected }
                    .thenBy { it.label.lowercase() },
            )
            .forEach { app ->
                array.put(
                    JSONObject().apply {
                        put("pkg", app.pkg)
                        put("label", app.label)
                        put("system", app.system)
                        put("selected", app.pkg in selected)
                    },
                )
            }
        return array.toString()
    }

    

    /**
     * Асинхронные варианты для страницы списка приложений.
     *
     * Синхронный мост выполняется на JS-потоке WebView и на слабых устройствах
     * считает сотни пакетов секунду-две. Всё это время браузер не может
     * отрисовать индикатор загрузки, поэтому тяжёлое уходит в отдельный поток,
     * а ответ приходит вызовом из Kotlin.
     */
    override fun onListInstalledAppsAsyncRequested(
        token: String,
        includeSystem: Boolean,
        query: String,
    ) {
        appsExecutor.execute {
            val payload = installedAppsJson(includeSystem, query)
            runOnUiThread { pushSplitApps(token, payload) }
        }
    }

    /** Отдаёт список приложений странице: `window.onSplitApps(token, json)`. */
    private fun pushSplitApps(token: String, payload: String) {
        val script = "window.onSplitApps && window.onSplitApps('${escape(token)}', '${escape(payload)}');"
        runOnUiThread { runCatching { webView.evaluateJavascript(script, null) } }
    }

    

    /**
     * Прогревает кэш списка приложений заранее.
     *
     * Первое обращение к packageManager занимает на медленных устройствах секунды,
     * а открыть лист выбора можно сразу после запуска приложения.
     */
    private fun warmInstalledAppsCache() {
        appsExecutor.execute { installedApps() }
    }

    // endregion

    // region раздельное туннелирование

    /** Приложение в том виде, в котором оно показано в настройках туннелирования. */
    private data class InstalledApp(val pkg: String, val label: String, val system: Boolean)

    /** Установленные приложения. Список кэшируется: он дорогой и меняется редко. */
    private fun installedApps(): List<InstalledApp> {
        installedAppsCache?.let { return it }
        val pm = packageManager
        val apps = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA).map { info ->
                InstalledApp(
                    pkg = info.packageName,
                    label = runCatching { info.loadLabel(pm).toString() }
                        .getOrDefault(info.packageName),
                    system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                )
            }
        }.getOrDefault(emptyList())
        installedAppsCache = apps
        return apps
    }

    

    /** Пересоздаёт туннель с теми же настройками, если VPN уже поднят. */
    private fun restartTunnelWithSplitSettings() = runOnUiThread {
        if (vpnState != VpnState.CONNECTED.code && vpnState != VpnState.CONNECTING.code) {
            return@runOnUiThread
        }
        val profile = store.profile(activeProfileId) ?: return@runOnUiThread
        Log.i(TAG, "Recreating tunnel with split tunneling settings")
        NodewayVpnService.switchTo(this, profile.link, profile.id)
    }

    /** Ответ на изменение настроек раздельного туннелирования. */
    private fun splitResult(ok: Boolean, error: String = ""): String = JSONObject().apply {
        put("ok", ok)
        put("error", error)
    }.toString()

    // endregion

    // region deeplink

    /**
     * Ссылка импорта `nodeway://import#<адрес подписки>`: base64url или как есть.
     *
     * Ссылка приходит извне — из страницы, QR-кода или мессенджера, — поэтому
     * добавление здесь молчаливое и максимально скупое: подписка не подключается,
     * не трогает маршрут и видна в списке своим адресом. Одиночные ссылки из веба
     * не берём: такая строка выглядит в списке неотличимо от настоящей.
     *
     * Вызывается и из [onCreate] (до загрузки страницы, чтобы подписка попала в
     * снимок состояния), и из [onNewIntent], когда приложение уже открыто.
     */
    private fun handleImportLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (!data.scheme.equals(DEEPLINK_SCHEME, ignoreCase = true)) return
        if (!data.host.equals(DEEPLINK_HOST, ignoreCase = true)) return

        // Всё после первого '#' — это фрагмент, поэтому «?» и «#» внутри самой
        // ссылки остаются целыми: подписочный URL с токеном в query переживает
        // ссылку без единого percent-энкодинга.
        val payload = data.fragment?.trim().orEmpty()
        if (payload.isEmpty()) {
            Journal.append("app", "deeplink: ссылка без адреса подписки", level = "warn")
            return
        }
        if (payload.length > MAX_DEEPLINK_PAYLOAD) {
            // Intent ходит через Binder: слишком длинный фрагмент уронил бы не нас,
            // а того, кто ссылку открыл. Обрезаем молча, журналом.
            Journal.append("app", "deeplink: адрес длиннее $MAX_DEEPLINK_PAYLOAD символов", level = "warn")
            return
        }

        val url = LinkListParser.unwrapBase64(payload)
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            // Одиночные ссылки из веба не берём. Подписка тоже добавляет строку в
            // список, но её URL виден и удаляется одним тапом, а профиль из чужой
            // страницы выглядит так же, как настоящий, пока не проверишь отклик.
            Journal.append("app", "deeplink: это не адрес подписки — «${url.take(60)}»", level = "warn")
            return
        }

        if (store.subscriptions.any { it.url == url }) {
            Journal.append("app", "deeplink: подписка уже в списке — $url")
            return
        }

        val source = store.addSubscription(SubscriptionSource.create(url))
        Journal.append("app", "deeplink: подписка добавлена — $url")
        pushProfiles()
        loadSubscription(source, isNew = true)
    }

    // endregion

    // region import

    private fun readClipboard(): String? {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(this)?.toString()?.takeIf { it.isNotBlank() }
    }

    /** Обрабатывает результат сканирования QR-кода. */
    private fun handleQrResult(qrText: String) {
        val trimmed = qrText.trim()
        if (trimmed.isBlank()) {
            pushScanResult(ok = false, message = "QR-код пуст")
            return
        }

        // http(s) неоднозначен: прокси-ссылка вида http://user:pass@host:port#name
        // не имеет пути, а URL подписки — имеет. Путь => подписка, иначе HTTP-прокси.
        val isHttpScheme = trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)
        val httpAuthority = if (isHttpScheme) {
            trimmed.substringAfter("://").substringBefore('#').substringBefore('?')
        } else ""
        val isHttpProxyQr = isHttpScheme && !httpAuthority.contains('/')
        val isProfileQr = OlcrtcProfile.isOlcrtcLink(trimmed) ||
            (XrayProfiles.isXrayLink(trimmed) && (!isHttpScheme || isHttpProxyQr))

        // Одиночная ссылка профиля — сохраняем как профиль.
        if (isProfileQr) {
            val parseResult = runCatching {
                when {
                    XrayProfiles.isXrayLink(trimmed) -> XrayProfiles.parse(trimmed)
                    OlcrtcProfile.isOlcrtcLink(trimmed) -> OlcrtcProfile.parse(trimmed)
                    else -> throw IllegalArgumentException("Неподдерживаемая ссылка")
                }
            }
            val error = parseResult.exceptionOrNull()
            if (error != null) {
                pushScanResult(ok = false, message = "Ссылка не распознана: ${error.message}")
                return
            }

            val name = runCatching {
                if (XrayProfiles.isXrayLink(trimmed)) {
                    when (val p = XrayProfiles.parse(trimmed)) {
                        is VlessProfile -> p.remark.ifBlank { trimmed }
                        is VmessProfile -> p.remark.ifBlank { trimmed }
                        is TrojanProfile -> p.remark.ifBlank { trimmed }
                        is ShadowsocksProfile -> p.remark.ifBlank { trimmed }
                        is SocksProfile -> p.remark.ifBlank { trimmed }
                        is HttpProfile -> p.remark.ifBlank { trimmed }
                        else -> trimmed
                    }
                } else OlcrtcProfile.parse(trimmed).remark.ifBlank { trimmed }
            }.getOrDefault(trimmed.take(50))

            store.saveProfile(null, trimmed, name)
            runOnUiThread { pushProfiles() }
            pushScanResult(ok = true, message = "Профиль добавлен")
            return
        }

        // http(s) — подписка.
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            val source = store.addSubscription(SubscriptionSource.create(trimmed))
            pushProfiles()
            loadSubscription(source, isNew = true)
            pushScanResult(ok = true, message = "Загружаем подписку: $trimmed", loading = true)
            return
        }

        pushScanResult(ok = false, message = "Неподдерживаемый формат QR-кода")
    }

    /** Отправляет результат сканирования на страницу. */
    private fun pushScanResult(ok: Boolean, message: String, loading: Boolean = false) {
        val json = JSONObject().apply {
            put("ok", ok)
            put("message", message)
            put("loading", loading)
        }.toString()
        val script = "window.onScanQrResult && window.onScanQrResult('${json.replace("\\", "\\\\").replace("'", "\\'")}');"
        runOnUiThread {
            runCatching {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    /** Загружает подписку в фоне и отдаёт результат в `window.onImportResult`. */
    private fun loadSubscription(source: SubscriptionSource, isNew: Boolean) {
        subscriptionsInFlight.add(source.id)
        // Пока грузим — кнопка «Обновить» у этой подписки показывает спиннер.
        store.loadingSubscriptions.add(source.id)
        pushProfiles()
        network.execute {
            val payload: String = runCatching { SubscriptionLoader.fetch(source.url, if (prefs.hwidEnabled) hwid else null) }
                .fold(
                    onSuccess = { loaded -> applySubscription(source, loaded, isNew) },
                    onFailure = { error ->
                        result(
                            ok = false,
                            message = "Не удалось загрузить подписку: ${error.message ?: "ошибка сети"}",
                        )
                    },
                )
            subscriptionsInFlight.remove(source.id)
            store.loadingSubscriptions.remove(source.id)
            runOnUiThread {
                pushProfiles()
                pushImportResult(payload)
                // Срок следующего обновления изменился (или подписка новая).
                scheduleNextRefreshCheck()
            }
        }
    }

    private fun applySubscription(
        source: SubscriptionSource,
        loaded: SubscriptionLoader.Loaded,
        isNew: Boolean,
    ): String {
        val parsed = loaded.parsed
        val supported = parsed.supported
        if (supported.isEmpty()) {
            return result(
                ok = false,
                message = "В подписке нет vless:// или olcrtc:// ссылок",
                title = parsed.title,
            )
        }

        val profiles = supported.map { link ->
            ServerProfile.create(
                link = link.raw,
                name = remarkOf(link.raw, parsed),
                source = ServerProfile.Source.SUBSCRIPTION,
                subscriptionId = source.id,
            )
        }
        // Профили подписки пересоздаются с новыми id, поэтому выделение восстанавливаем
        // по той же ссылке или названию — иначе автообновление сбрасывало бы выбор.
        val selectedBefore = store.profile(store.selectedProfileId)
        store.replaceSubscriptionProfiles(source.id, profiles)
        if (selectedBefore != null && store.profile(selectedBefore.id) == null) {
            profiles.firstOrNull { it.link == selectedBefore.link || it.name == selectedBefore.name }
                ?.let { store.selectedProfileId = it.id }
        }

        // Заголовок profile-title и #name уже учтены в parsed.title; без них — домен подписки.
        val title = parsed.title.ifBlank { source.host }
        store.updateSubscription(
            source.copy(
                name = title,
                // Ответ без директивы #refresh не должен выключать автообновление насовсем.
                refreshMinutes = parsed.refreshMinutes.takeIf { it > 0 } ?: source.refreshMinutes,
                supportUrl = parsed.supportUrl,
                updatedAt = System.currentTimeMillis(),
            )
        )
        pushProfiles()

        val skipped = parsed.unsupported.size
        val message = buildString {
            append(if (isNew) "Подписка «$title» загружена" else "Подписка обновлена")
            append(": профилей ${profiles.size}")
            if (skipped > 0) append(", пропущено неподдерживаемых: $skipped")
        }
        return result(
            ok = true,
            added = profiles.size,
            total = profiles.size,
            unsupported = skipped,
            title = title,
            message = message,
        )
    }

    /**
     * Имя сервера для карточки.
     *
     * Для olcrtc это MIMO-комментарий из ссылки, но если его нет, берётся
     * локальное поле `##name:` из подписки. Для VLESS — remark или адрес.
     */
    private fun remarkOf(link: String, parsed: LinkListParser.Result? = null): String {
        if (OlcrtcProfile.isOlcrtcLink(link)) {
            val fromLink = runCatching { OlcrtcProfile.parse(link).remark }.getOrDefault("")
            if (fromLink.isNotBlank()) return fromLink
            val fromSubscription = parsed?.serverField(link, "name").orEmpty()
            if (fromSubscription.isNotBlank()) return fromSubscription
            return runCatching { OlcrtcProfile.parse(link).roomLabel }.getOrDefault("olcrtc")
        }
        return runCatching {
            when (val p = XrayProfiles.parse(link)) {
                is VlessProfile -> p.remark.ifBlank { p.address }
                is VmessProfile -> p.remark.ifBlank { p.address }
                is TrojanProfile -> p.remark.ifBlank { p.address }
                is ShadowsocksProfile -> p.remark.ifBlank { p.address }
                is SocksProfile -> p.remark.ifBlank { p.address }
                is HttpProfile -> p.remark.ifBlank { p.address }
                else -> ""
            }
        }.getOrDefault("")
    }

    // region автообновление подписок

    /** Обновляет подписки, у которых истёк интервал из `#refresh`. */
    private fun refreshDueSubscriptions() {
        val now = System.currentTimeMillis()
        store.subscriptions.forEach { source ->
            if (source.refreshMinutes <= 0) return@forEach
            if (now >= store.nextRefreshAt(source) && subscriptionsInFlight.add(source.id)) {
                store.markAutoAttempt(source.id)
                loadSubscription(source, isNew = false)
            }
        }
    }

    /**
     * Ставит следующую проверку ровно на ближайший срок, но не дальше чем на минуту:
     * точность до секунды и страховка от сдвига часов (Handler считает аптайм).
     */
    private fun scheduleNextRefreshCheck() {
        if (!refreshActive) return
        refreshHandler.removeCallbacks(refreshTick)
        val now = System.currentTimeMillis()
        val nearest = store.subscriptions
            .filter { it.refreshMinutes > 0 }
            .minOfOrNull { store.nextRefreshAt(it) }
        val delay = if (nearest == null) {
            REFRESH_CHECK_INTERVAL_MS
        } else {
            (nearest - now).coerceIn(MIN_TICK_DELAY_MS, REFRESH_CHECK_INTERVAL_MS)
        }
        refreshHandler.postDelayed(refreshTick, delay)
    }

    // endregion

    /**
     * Ответ странице на запрос импорта.
     *
     * `loading = true` означает, что это ещё не результат, а только начало
     * загрузки подписки: страница показывает плашку со спиннером и ждёт
     * отдельного события [pushImportResult].
     */
    private fun result(
        ok: Boolean,
        message: String,
        added: Int = 0,
        total: Int = 0,
        unsupported: Int = 0,
        title: String = "",
        loading: Boolean = false,
    ): String = JSONObject().apply {
        put("ok", ok)
        put("added", added)
        put("total", total)
        put("unsupported", unsupported)
        put("title", title)
        put("message", message)
        put("loading", loading)
    }.toString()

    // endregion

    private fun handleConnectRequest(profileId: String) {
        val profile = store.profile(profileId)
        if (profile == null) {
            pushState(VpnState.ERROR.code, "Профиль не найден")
            return
        }
        if (!XrayProfiles.isXrayLink(profile.link) && !OlcrtcProfile.isOlcrtcLink(profile.link)) {
            pushState(VpnState.ERROR.code, "Ссылка должна начинаться с vless:// или olcrtc://")
            return
        }

        pushState(VpnState.CONNECTING.code, "Проверяем разрешения…")

        val consentIntent = runCatching { VpnService.prepare(this) }.getOrNull()
        if (consentIntent != null) {
            pendingProfileId = profileId
            vpnPermissionLauncher.launch(consentIntent)
        } else {
            store.selectedProfileId = profile.id
            activeProfileId = profile.id
            NodewayVpnService.start(this, profile.link, profile.id)
            pushProfiles()
        }
    }

    /** Передаёт странице высоту системных панелей, чтобы контент не уходил под них. */
    private fun pushInsets() {
        // WindowInsets приходят в физических пикселях, а CSS ждёт CSS-пиксели.
        val density = resources.displayMetrics.density
        val top = (insetTop / density).roundToInt()
        val bottom = (insetBottom / density).roundToInt()
        webView.evaluateJavascript("window.setInsets && window.setInsets($top, $bottom);", null)
    }

    /** Serialises a state update into a single JS call. */
    private fun pushState(state: String, message: String?, latencyMs: Int = 0) {
        val payload = JSONObject().apply {
            put("state", state)
            put("message", message ?: "")
            put("latency", latencyMs)
            put("ping", pingProgress.toJson())
        }.toString().replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ")

        runOnUiThread {
            webView.evaluateJavascript("window.onVpnState && window.onVpnState('$payload');", null)
        }
    }

    /** Актуализирует список профилей в UI. */
    private fun pushProfiles() {
        val payload = escape(store.toUiModel(activeProfileId).toString())
        runOnUiThread {
            webView.evaluateJavascript("window.onProfilesChanged && window.onProfilesChanged('$payload');", null)
        }
    }

    /** Сообщает странице, видна ли карточка журнала. */
    private fun pushJournalEnabled() {
        val enabled = if (Journal.enabled) "true" else "false"
        runOnUiThread {
            runCatching {
                webView.evaluateJavascript("window.onJournalEnabled && window.onJournalEnabled($enabled);", null)
            }
        }
    }

    /** Результат импорта или загрузки подписки. */
    private fun pushImportResult(payload: String) {
        val escaped = escape(payload)
        runOnUiThread {
            webView.evaluateJavascript("window.onImportResult && window.onImportResult('$escaped');", null)
        }
    }

    /**
     * Подписывает страницу на журнал и отдаёт накопленное.
     *
     * Вызывается на каждой загрузке страницы: [Journal.subscribe] отдаёт копию
     * буфера, а страница рисует его с нуля, поэтому перезагрузка не даёт дублей.
     */
    private fun startJournal() {
        Journal.unsubscribe(journalListener)
        // Сбрасываем планировщикflush: иначе pending callback из прошлого нахождения
        // на экране может отправить пустую (очищенную) очередь и перестать слать новые записи.
        journalFlushScheduled = false
        refreshHandler.removeCallbacks(journalFlush)
        // Всё накопленное уходит снимком — очередь до этого сбросится вместе со страницей.
        synchronized(journalQueue) { journalQueue.clear() }
        pushJournalEntries("onJournalReset", Journal.subscribe(journalListener))
    }

    /** Копит записи и просит отправить их пачкой. */
    private fun pushJournal(entries: List<Journal.Entry>) {
        synchronized(journalQueue) {
            journalQueue.addAll(entries)
            // Под виной пакетов буфер всё равно конечен: отдаём свежее.
            while (journalQueue.size > MAX_PENDING_JOURNAL) journalQueue.removeFirst()
        }
        if (journalFlushScheduled) return
        journalFlushScheduled = true
        refreshHandler.postDelayed(journalFlush, JOURNAL_FLUSH_MS)
    }

    /** Отправляет записи в страницу одним вызовом. */
    private fun pushJournalEntries(handler: String, entries: List<Journal.Entry>) {
        if (entries.isEmpty()) return
        val payload = escape(
            JSONArray().apply {
                entries.forEach { entry ->
                    put(JSONObject().apply {
                        put("t", entry.at)
                        put("s", entry.source)
                        put("l", entry.level)
                        put("m", entry.text)
                    })
                }
            }.toString(),
        )
        runOnUiThread {
            runCatching {
                webView.evaluateJavascript("window.$handler && window.$handler('$payload');", null)
            }
        }
    }

    private fun escape(json: String): String =
        json.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ").replace("\r", " ")

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        const val TAG = "MainActivity"
        const val BRIDGE_NAME = "NodewayVpn"
        const val BACKGROUND_COLOR = 0xFF0B0F14.toInt()

        

        /** Верхняя граница паузы между проверками, не пора ли обновить подписку. */
        const val REFRESH_CHECK_INTERVAL_MS = 60_000L

        /** Нижняя граница паузы между проверками. */
        const val MIN_TICK_DELAY_MS = 1_000L


        /** Пауза перед отправкой накопленных записей журнала в страницу. */
        const val JOURNAL_FLUSH_MS = 150L

        /** Сколько записей ждут отправки, прежде чем самые старые будут отброшены. */
        const val MAX_PENDING_JOURNAL = 200

        /** Ссылка импорта: `nodeway://import#<адрес подписки>`. */
        const val DEEPLINK_SCHEME = "nodeway"
        const val DEEPLINK_HOST = "import"

        /** Предел полезной нагрузки deeplink в символах, с запасом на URL. */
        const val MAX_DEEPLINK_PAYLOAD = 4096
    }
}