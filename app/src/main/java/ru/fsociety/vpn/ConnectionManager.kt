package ru.fsociety.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Контекст с языком приложения (для attachBaseContext экранов и служб). */
fun localized(context: Context): Context {
    val lang = context.getSharedPreferences("fsociety", Context.MODE_PRIVATE).getString("language", "ru") ?: "ru"
    val config = android.content.res.Configuration(context.resources.configuration)
    config.setLocale(java.util.Locale(lang))
    return context.createConfigurationContext(config)
}

private var stringsLang: String? = null
private var stringsCtx: Context? = null

/** Контекст для текстов на текущем языке приложения — кэшируется до смены языка (уведомления каждую секунду). */
@Synchronized
fun appStrings(context: Context): Context {
    val app = context.applicationContext ?: context
    val lang = app.getSharedPreferences("fsociety", Context.MODE_PRIVATE).getString("language", "ru") ?: "ru"
    stringsCtx?.let { if (lang == stringsLang) return it }
    return localized(app).also { stringsCtx = it; stringsLang = lang }
}

/**
 * Подключение и его состояние — на весь процесс, а не внутри главного экрана.
 *
 * Раньше логика жила в HomeScreen и умирала вместе с ним: подключение отменялось при переходе в
 * настройки, авто-переподключение видело устаревшее состояние экрана и не срабатывало, события из
 * шторки на других вкладках терялись, после смены языка приложение «забывало» туннели sing-box и
 * OpenVPN. Здесь всё это обрабатывается независимо от того, какой экран открыт.
 *
 * Действия (подключение, переподключение после обрыва, отключение) идут строго по одному: новое
 * отменяет текущее и ждёт, пока оно погасит то, что успело запустить. Поэтому «Отмена» во время
 * подключения и «Отключить» во время переподключения срабатывают, а два подключения не идут разом.
 */
object ConnectionManager {

    /** Сервер, к которому подключены (null — не подключены). */
    val connectedServer = mutableStateOf<ServerResponse?>(null)
    /** Сервер, к которому сейчас подключаемся. */
    val connectingTo = mutableStateOf<ServerResponse?>(null)
    /** Идёт подключение / переподключение — кнопка работает как «Отмена». */
    val isConnecting = mutableStateOf(false)
    val isDisconnecting = mutableStateOf(false)
    val statusMsg = mutableStateOf("")

    /** Конфиг ждёт системного разрешения VPN — главный экран показывает системное окно. */
    /**
     * [rules] — правила туннелирования на момент подключения (пустые для протоколов без поддержки);
     * [fromCache] — конфиг WireGuard из кэша (ключ на сервере могли снять).
     */
    data class Pending(
        val server: ServerResponse, val type: String, val config: String,
        val rules: SplitTunnelingSettings = SplitTunnelingSettings(), val fromCache: Boolean = false
    )

    /** Отпечаток правил, с которыми подключены (null — не подключены / протокол без правил). */
    val appliedRules = mutableStateOf<String?>(null)
    val pending = mutableStateOf<Pending?>(null)
    /** Системное окно уже показано (после пересоздания экрана результат придёт в новый лаунчер). */
    @Volatile var permissionRequested = false

    enum class Outcome { CONNECTED, NEEDS_PERMISSION, FAILED }

    /** Пользователь хоть раз разрешил VPN (уведомление выбирает, как подключать). */
    const val PREF_VPN_CONSENT = "vpn_consent"
    /** Последний подключённый сервер и «пользователь хочет быть подключён» — для «Постоянной VPN». */
    private const val PREF_LAST_SERVER = "last_server"
    private const val PREF_WANT_CONNECTED = "want_connected"
    private const val PREF_DEVICE_ID = "device_id"

    // Непойманная ошибка не должна ронять приложение — а вместе с ним и туннель
    private val errors = CoroutineExceptionHandler { _, e ->
        AppErrors.log("connection", e)
        idle(str(R.string.home_error_connect))
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + errors)
    private lateinit var app: Context
    /** Текущее действие; следующее отменяет его и дожидается завершения ([launchOp]). */
    private var op: Job? = null
    /** Сторож подключённого туннеля (ключ WireGuard, «сервер перестал отвечать»). */
    private var monitor: Job? = null
    /**
     * Подключение реально работало (трафик через сервер шёл). Kill Switch включается только при обрыве
     * такой сессии: если сервер не ответил с самого начала, защищать нечего, а блокировка интернета
     * после неудачной попытки только запутала бы.
     */
    @Volatile private var sessionVerified = false

    private fun str(id: Int, vararg args: Any): String = appStrings(app).getString(id, *args)
    private fun prefs() = app.getSharedPreferences("fsociety", Context.MODE_PRIVATE)
    private fun lang() = prefs().getString("language", "ru") ?: "ru"
    private fun bearer() = "Bearer ${TokenStore.access.value}"

    private fun deviceId(): String {
        prefs().getString(PREF_DEVICE_ID, null)?.let { saved ->
            try {
                java.util.UUID.fromString(saved)
                return saved
            } catch (_: IllegalArgumentException) {}
        }
        return java.util.UUID.randomUUID().toString().also { id ->
            prefs().edit().putString(PREF_DEVICE_ID, id).apply()
        }
    }

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        DevRoutes.init(app)
        cancelStaleNotifications()
        scope.launch { VpnEvents.vpnDropped.collect { onDrop() } }
        scope.launch { VpnEvents.vpnStopped.collect { onExternalStop() } }
    }

    /**
     * Android запустил VPN сам: «Постоянная VPN» после перезагрузки или перезапуск службы после
     * выгрузки процесса. Службы в отдельных процессах передают сигнал через AlwaysOnReceiver.
     */
    fun onAlwaysOnTriggered() {
        scope.launch { onAlwaysOn() }
    }

    /**
     * «Запуск при включении телефона» (BootReceiver): подключение к последнему серверу, когда появится
     * сеть. Без согласия на VPN не подключаемся — системное окно после загрузки не показать.
     */
    fun onBootCompleted() {
        if (TokenStore.access.value.isEmpty()) return
        val server = try {
            com.google.gson.Gson().fromJson(prefs().getString(PREF_LAST_SERVER, null), ServerResponse::class.java)
        } catch (_: Exception) { null } ?: return
        if (VpnService.prepare(app) != null) return
        AppLog.i("запуск при включении телефона: ${server.server_type} ${server.id}")
        // Уведомление держит процесс, пока ждём сеть
        try { VpnForegroundService.start(app) } catch (e: Exception) { AppErrors.log("boot notification", e) }
        scope.launch {
            withTimeoutOrNull(90_000) { while (!hasInternet()) delay(2_000) }
            if (connectedServer.value == null && op?.isActive != true) requestConnect(server) else syncNotification()
        }
    }

    /** Подключиться к последнему серверу, если пользователь не отключался сам. */
    private fun onAlwaysOn() {
        val p = prefs()
        if (!p.getBoolean(PREF_WANT_CONNECTED, false) || TokenStore.access.value.isEmpty()) return
        if (op?.isActive == true || connectedServer.value != null) return
        val server = try {
            com.google.gson.Gson().fromJson(p.getString(PREF_LAST_SERVER, null), ServerResponse::class.java)
        } catch (e: Exception) { null } ?: return
        launchOp {
            sessionVerified = false
            withTimeoutOrNull(90_000L) { while (!hasInternet()) delay(2_000L) }
            for (attempt in 1..3) {
                if (!p.getBoolean(PREF_WANT_CONNECTED, false) || otherVpnActive()) break
                AppLog.i("Постоянная VPN: восстановление ${server.id}, попытка $attempt/3")
                when (connect(server, auto = true)) {
                    Outcome.CONNECTED -> return@launchOp
                    Outcome.NEEDS_PERMISSION -> {
                        pending.value = null
                        break
                    }
                    Outcome.FAILED -> if (attempt < 3) delay(attempt * 2_000L)
                }
            }
            idle(str(R.string.reconnect_failed))
        }
    }

    /** Пользователь сам отключился / вышел / VPN выключили снаружи — «Постоянная VPN» не переподключает. */
    private fun setWantConnected(want: Boolean) {
        prefs().edit().putBoolean(PREF_WANT_CONNECTED, want).apply()
    }

    /** Есть ли сейчас любой туннель (WireGuard / sing-box / OpenVPN). */
    fun anyTunnelUp(): Boolean =
        VpnManager.isConnected() || SingboxManager.isConnected() || OpenVpnService.isRunning

    // ── Действия ─────────────────────────────────────────────────────────────

    private fun launchOp(block: suspend () -> Unit): Job {
        // Состояние меняется — сторож прежнего туннеля больше не нужен и не должен вмешаться
        stopMonitor()
        val prev = op
        val job = scope.launch(start = CoroutineStart.LAZY) {
            prev?.cancelAndJoin()
            block()
        }
        op = job
        job.start()
        return job
    }

    /** Подключиться к серверу (кнопка, список, автоподключение). Идущее действие отменяется. */
    fun requestConnect(server: ServerResponse): Job = launchOp {
        connect(server)
    }

    /** «Отключить» и «Отмена» — в приложении и в уведомлении. */
    fun requestDisconnect(): Job = launchOp { disconnect() }

    fun clearMailruSession() {
        val server = connectedServer.value ?: connectingTo.value
        val disconnect = if (server?.vless_transport == "openflux") requestDisconnect() else null
        scope.launch {
            disconnect?.join()
            withContext(Dispatchers.IO) { OpenfluxProcess.clearCredentials(app) }
        }
    }

    /** «Подключить» в уведомлении: лучший по пингу WireGuard-сервер, без открытия приложения. */
    fun requestNotificationConnect(): Job = launchOp {
        connectFromNotification()
    }

    /** Выход из аккаунта / заблокированная версия: туннель и кэш принадлежат старому аккаунту. */
    fun requestLogoutReset(): Job = launchOp {
        setWantConnected(false)
        prefs().edit().remove(PREF_LAST_SERVER).apply()
        ConfigCache.clearAll(app)
        RouteHistory.clear()
        pending.value = null
        permissionRequested = false
        stopTunnels()
        KillSwitch.release(app)
        sessionVerified = false
        setDisconnected()
        idle("")
    }

    /**
     * Только DEV-сборка: настоящий обрыв для проверки Kill Switch и переподключения — sing-box
     * останавливается сам (не по STOP), процесс AmneziaWG завершается.
     */
    fun debugSimulateDrop() {
        if (!BuildConfig.DEBUG) return
        AppLog.w("DEV: симуляция обрыва")
        when {
            SingboxManager.isConnected() -> Thread { SingboxManager.disconnect() }.start()
            VpnManager.isConnected() -> debugKillAwgProcess(app)
        }
    }

    /** «Разблокировать» (уведомление Kill Switch / кнопка на главном экране). */
    fun unblockKillSwitch() {
        KillSwitch.release(app)
        if (statusMsg.value == str(R.string.reconnect_failed_killswitch)) {
            val autoReconnect = prefs().getBoolean("auto_reconnect", true)
            statusMsg.value = str(if (autoReconnect) R.string.reconnect_failed else R.string.vpn_connection_lost)
        }
    }

    /** Ответ на системное окно «Разрешить VPN». */
    fun onPermissionResult(granted: Boolean) {
        val p = pending.value ?: return
        pending.value = null
        launchOp {
            if (granted) {
                start(p, freshKey = false, auto = false)
            } else {
                stopBypass()   // «Режим РФ»: byedpi уже запущен
                idle(if (!granted) str(R.string.home_vpn_denied) else "")
            }
        }
    }

    // ── Подключение ──────────────────────────────────────────────────────────

    /**
     * Получить конфиг и подключиться. Не бросает исключений (кроме отмены): ошибки — в [statusMsg].
     * [freshKey] — повтор сторожа WireGuard с новым ключом (второго не будет).
     * [auto] — без участия пользователя (переподключение): системное окно VPN не показываем.
     */
    private suspend fun connect(server: ServerResponse, freshKey: Boolean = false, auto: Boolean = false): Outcome {
        AppLog.i("подключение: ${server.server_type} ${server.id}${if (auto) " (авто)" else ""}${if (freshKey) " (новый ключ)" else ""}")
        connectingTo.value = server
        isConnecting.value = true
        statusMsg.value = str(if (freshKey) R.string.route_new_key else R.string.home_getting_config)
        try {
            // Уже подключены (к этому или другому серверу) — сначала гасим туннель; кэш нового
            // сервера не трогаем. Раньше при неудачном переключении на экране оставался старый сервер.
            if (sessionVerified && KillSwitch.enabled(app) && !KillSwitch.engaged) {
                KillSwitch.engage(app)
                if (!KillSwitch.engaged) {
                    connectedServer.value?.let { startMonitor(it.server_type) }
                    return fail(str(R.string.home_error_connect))
                }
            }
            stopTunnels()
            connectedServer.value = null
            appliedRules.value = null

            // «Настройки → Доступ» (техработы / протокол / тип аккаунта / лимит): до подключения —
            // так блокируется и WireGuard из кэша. API недоступен — не мешаем, решит сервер.
            val access = try {
                ApiClient.service.checkAccess(bearer(), server.server_type)
            } catch (e: java.io.IOException) {
                AppErrors.log("access pre-check (fail-open)", e); null
            }
            if (access != null && !access.allowed) {
                return fail(access.text(lang()) ?: str(R.string.home_error_connect))
            }

            // Правила туннелирования (Правила → Сайты / Приложения) — на момент подключения
            val rules = if (SplitTunnelingManager.supports(server.server_type)) SplitTunnelingManager.load(app)
                        else SplitTunnelingSettings()

            val p = when (server.server_type) {
                "bypass" -> {
                    // «Режим РФ»: конфиг локальный — запускаем byedpi и собираем конфиг sing-box
                    val remote = try {
                        ApiClient.service.getAppConfig().access?.bypass_strategy
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) { AppErrors.log("bypass strategy", e); null }
                    val dns = BypassManager.pickDns(app)
                    val port = withContext(Dispatchers.IO) { BypassManager.start(app, remote) }
                        ?: return fail(str(R.string.bypass_error_start))
                    Pending(server, "bypass", BypassManager.buildConfig(port, dns))
                }
                "vless" -> {
                    // «Белый список №3»: сначала отдать серверу ссылку на свой документ Mail.ru
                    if (server.vless_transport == "openflux") {
                        val doc = WhitelistLinks.mailru(app) ?: return fail(str(R.string.wl_need_mailru_link))
                        if (WhitelistLinks.mailruCookies(app) == null) return fail(str(R.string.wl_need_mailru_login))
                        ApiClient.service.setWhitelistDoc(bearer(), WhitelistDocRequest(doc))
                    }
                    // «Белый список №4»: ссылка на свою комнату Телемоста / WB Stream
                    if (server.vless_transport == "olcrtc") {
                        val room = WhitelistLinks.room(app) ?: return fail(str(R.string.wl_need_room_link))
                        ApiClient.service.setWhitelistRoom(bearer(), WhitelistDocRequest(room))
                    }
                    Pending(server, "vless", DevRoutes.route(server, ApiClient.service.getVlessConfig(bearer(), server.id).config), rules)
                }
                "hysteria" -> Pending(server, "hysteria", ApiClient.service.getHysteriaConfig(bearer(), server.id).config, rules)
                "trojan" -> Pending(server, "trojan", ApiClient.service.getTrojanConfig(bearer(), server.id).config, rules)
                "openvpn_cloak" -> Pending(server, "openvpn_cloak", fetchCloakBundle(server))
                else -> {
                    // «Белый список №2» (TURN звонков VK): нужна ссылка на звонок пользователя
                    if (server.turn_peer != null && WhitelistLinks.vk(app) == null)
                        return fail(str(R.string.wl_need_vk_link))
                    // Кэш зашифрован ключом Keystore — расшифровка не на главном потоке
                    val cached = if (freshKey) null else withContext(Dispatchers.IO) {
                        ConfigCache.get(app, server.id)?.takeIf {
                            matchesEndpoint(it, server.endpoint)
                        }
                    }
                    val config = cached ?: run {
                        // Ключ создаётся на телефоне: серверу уходит только публичный, приватный не покидает
                        // устройство (в кэше — зашифрованный ключом Keystore). Старый сервер ключ не примет —
                        // тогда в конфиге его собственный, без заглушки, и он используется как раньше.
                        val keys = org.amnezia.awg.crypto.KeyPair()
                        val response = ApiClient.service.getVpnConfig(
                            bearer(), server.id, keys.publicKey.toBase64(), deviceId()
                        )
                        val raw = response.config ?: return fail(response.message ?: str(R.string.home_error_connect))
                        val cfg = raw.replace(AWG_CLIENT_KEY_PLACEHOLDER, keys.privateKey.toBase64())
                        withContext(Dispatchers.IO) { ConfigCache.save(app, server.id, cfg) }
                        cfg
                    }
                    // С правилами сайтов AmneziaWG работает как локальный прокси под sing-box
                    Pending(server, if (rules.sitesActive) "wireguard_proxy" else "wireguard", DevRoutes.route(server, config), rules,
                        fromCache = cached != null)
                }
            }

            // Без участия пользователя системное окно не показываем
            if (VpnService.prepare(app) != null) {
                if (auto) return fail(str(R.string.reconnect_failed))
                pending.value = p
                return Outcome.NEEDS_PERMISSION
            }
            return start(p, freshKey, auto)
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            return fail(str(R.string.home_error_timeout))
        } catch (e: retrofit2.HttpException) {
            val detail = AppErrors.readBody(e) ?: ""
            AppErrors.log("connect ${server.server_type} HTTP ${e.code()}", e)
            val ctx = localized(app)
            return fail(when {
                e.code() == 403 && (detail.contains("подписк", true) || detail.contains("subscri", true)) ->
                    ctx.getString(R.string.home_error_subscription_only)
                e.code() == 403 && AppErrors.serverMessage(ctx, detail) == null ->
                    ctx.getString(R.string.home_limit_reached)
                // 503 «Настройки → Доступ» (сообщение сервера), 5xx, 401 и т.п. — фиксированные тексты
                else -> AppErrors.httpText(ctx, e.code(), detail)
            })
        } catch (e: Exception) {
            AppErrors.log("connect ${server.server_type}", e)
            return fail(AppErrors.text(localized(app), e))
        } finally {
            // byedpi работает, только пока «Режим РФ» подключён или ждёт разрешения VPN
            if (server.server_type == "bypass" && connectedServer.value?.id != server.id && pending.value == null) {
                stopBypass()
            }
        }
    }

    private suspend fun start(p: Pending, freshKey: Boolean, auto: Boolean): Outcome {
        val server = p.server
        connectingTo.value = server
        isConnecting.value = true
        statusMsg.value = str(if (freshKey) R.string.route_new_key else R.string.home_connecting)
        val startedAt = System.currentTimeMillis()
        val ok = try {
            if (KillSwitch.engaged) KillSwitch.expectReplacement()
            when (p.type) {
                "bypass" -> startSingbox(p, p.config)
                "vless", "hysteria", "trojan" -> startSingbox(p, VpnOptions.patchSingbox(app,
                    if (p.rules.sitesActive) SplitTunnelingManager.applySiteRules(p.config, p.rules, BypassManager.directDns(app))
                    else p.config))
                "wireguard_proxy" -> startWireGuardProxy(p)
                "openvpn_cloak" -> startOpenVpn(p)
                else -> startWireGuard(p, startedAt)
            }
        } catch (e: CancellationException) {
            KillSwitch.clearExpectedReplacement()
            if (p.type == "bypass") stopBypass()
            throw e
        } catch (e: Exception) {
            // напр. Android запретил запуск службы из фона
            AppErrors.log("start ${p.type}", e); false
        }
        if (!ok) {
            KillSwitch.clearExpectedReplacement()
            if (KillSwitch.requested) KillSwitch.engage(app, rearm = true)
            if (p.type == "bypass") stopBypass()
            // AmneziaWG через прокси проверяется сразу при запуске: не прошёл с сохранённым ключом — его
            // могли снять (лимит подключений, «Разорвать подключения») — один раз берём новый
            if (p.type in listOf("wireguard", "wireguard_proxy") && p.fromCache && !freshKey) {
                ConfigCache.clear(app, server.id)
                return connect(server, freshKey = true, auto = auto)
            }
            if (p.type != "bypass" && p.type != "wireguard") RouteHistory.record(server, RouteCheck.NoTraffic)
            return fail(str(when (p.type) {
                "bypass" -> R.string.bypass_error_start
                else -> R.string.home_error_server_unreachable
            }))
        }
        // All remote engines must verify the connection before publishing it.
        sessionVerified = p.type != "bypass"
        if (sessionVerified) RouteHistory.record(server, RouteCheck.Verified)
        onConnected(server, p.type)
        AppLog.i("подключено: ${server.server_type} ${server.id} (${p.type}), правила: сайты=${if (p.rules.sitesActive) "${p.rules.sitesMode}/${p.rules.sites.size}" else "нет"} приложения=${if (p.rules.appsActive) "${p.rules.appsMode}/${p.rules.apps.size}" else "нет"}")
        appliedRules.value = if (SplitTunnelingManager.supports(server.server_type)) p.rules.fingerprint() else null
        startMonitor(p.type)
        if (auto) AppErrors.log("auto-reconnect", IllegalStateException("reconnected to ${server.id}"))
        return Outcome.CONNECTED
    }

    /**
     * sing-box: «подключено» — только после проверки, что трафик идёт через сервер (probe).
     * [config] — с правилами сайтов; правила приложений применяет служба при поднятии интерфейса.
     */
    private suspend fun startSingbox(p: Pending, config: String): Boolean {
        SingboxManager.startResult.value = null
        val r = p.rules
        XrayVpnService.start(app, config, p.server.displayName(lang()),
            appsMode = if (r.appsActive) r.appsMode else null,
            apps = if (r.appsActive) r.apps else emptyList())
        var result: Boolean? = null
        try {
            result = withTimeoutOrNull(60_000) { SingboxManager.startResult.first { it != null } }
        } finally {
            // Таймаут или «Отмена»: служба ещё поднимает туннель — гасим, иначе он поднялся бы сам
            if (result == null) withContext(NonCancellable) { stopXray() }
        }
        return result == true
    }

    /** OpenVPN: «подключено» — только когда OpenVPN сообщил CONNECTED (раньше — сразу после запуска). */
    private suspend fun startOpenVpn(p: Pending): Boolean {
        OpenVpnService.startResult.value = null
        OpenVpnService.start(app, p.config, p.server.displayName(lang()))
        var result: Boolean? = null
        try {
            result = withTimeoutOrNull(60_000) { OpenVpnService.startResult.first { it != null } }
        } finally {
            if (result == null) withContext(NonCancellable) { stopOpenVpn() }
        }
        return result == true
    }

    private suspend fun startWireGuard(p: Pending, startedAt: Long): Boolean {
        var ok = false
        try {
            // Правила приложений (без правил сайтов) применяет сама библиотека
            val config = SplitTunnelingManager.applyAppRulesToWg(p.config, p.rules) {
                SplitTunnelingManager.isInstalled(app, it)
            }
            val wg = withTurn(p, config) ?: return false
            if (!VpnManager.connect(app, VpnOptions.patchWg(app, wg))) return false
            ok = withTimeoutOrNull(if (p.fromCache) 9_000L else 12_000L) {
                while (VpnManager.isConnected()) {
                    val stats = VpnManager.stats()
                    if (stats != null && (stats.third >= startedAt - 5_000 || stats.first > 0L)) return@withTimeoutOrNull true
                    delay(750L)
                }
                false
            } == true
            if (!ok) {
                RouteHistory.record(p.server, RouteCheck.NoReply)
                AppLog.w("AmneziaWG: сервер не ответил на начальное рукопожатие")
            }

        } finally {
            // Отменили, пока туннель поднимался, — не оставляем его висеть
            if (!ok) withContext(NonCancellable) { VpnManager.disconnect() }
        }
        return ok
    }

    /**
     * AmneziaWG с правилами сайтов: он — локальный прокси (SOCKS5 на 127.0.0.1, случайный порт и
     * пароль), а VPN-интерфейс и выбор «через VPN / напрямую» по имени сайта — у sing-box.
     */
    private suspend fun startWireGuardProxy(p: Pending): Boolean {
        val port = withContext(Dispatchers.IO) {
            try {
                java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            } catch (_: Exception) { 0 }
        }
        if (port <= 0) return false
        val user = java.util.UUID.randomUUID().toString()
        val pass = java.util.UUID.randomUUID().toString()
        var ok = false
        try {
            val wg = withTurn(p, p.config) ?: return false
            if (!VpnManager.connectProxy(app, VpnOptions.patchWg(app, wg), port, user, pass)) return false
            val config = VpnOptions.patchSingbox(app,
                SplitTunnelingManager.awgProxyConfig(port, user, pass, p.rules, BypassManager.directDns(app)))
            ok = startSingbox(p, config)
        } finally {
            if (!ok) withContext(NonCancellable) { VpnManager.disconnect() }
        }
        return ok
    }

    /**
     * «Белый список №2»: у сервера есть turn_peer — запускаем клиент TURN звонков VK (TurnProcess) и
     * направляем AmneziaWG на него. Обычный сервер — конфиг как есть. null — клиент не запустился.
     */
    private suspend fun withTurn(p: Pending, config: String): String? {
        val peer = p.server.turn_peer ?: run { TurnProcess.stop(); return config }
        val link = WhitelistLinks.vk(app) ?: return null
        val port = withContext(Dispatchers.IO) { TurnProcess.start(app, peer, link) } ?: return null
        return TurnProcess.patchWgConfig(config, port, app.packageName)
    }

    private suspend fun fetchCloakBundle(server: ServerResponse): String {
        var bodyBytes: ByteArray? = null
        var lastEx: Exception? = null
        for (attempt in 1..3) {
            try {
                if (attempt > 1) delay(1500)
                val raw = ApiClient.bundleService.getOpenVpnCloakBundle(bearer(), server.id)
                if (!raw.isSuccessful) throw retrofit2.HttpException(raw)
                bodyBytes = withContext(Dispatchers.IO) { raw.body()?.use { it.bytes() } }
                if (bodyBytes != null) break
            } catch (e: CancellationException) {
                throw e
            } catch (e: retrofit2.HttpException) {
                throw e   // 403/503 повтор не исправит
            } catch (e: Exception) {
                lastEx = e
            }
        }
        val bytes = bodyBytes ?: throw lastEx ?: java.io.IOException("Empty response from openvpn-cloak-bundle")
        val parsed = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        return org.json.JSONObject().apply {
            put("hostName", parsed.getString("host"))
            put("openvpn_config_data", org.json.JSONObject().put("config", parsed.getString("ovpn_config").reversed()))
            put("cloak_config", parsed.getString("cloak_config"))
        }.toString()
    }

    /** «Подключить» из уведомления: как раньше — лучший по пингу WireGuard с авто-подключением. */
    private suspend fun connectFromNotification() {
        connectingTo.value = null
        isConnecting.value = true
        statusMsg.value = str(R.string.home_getting_config)
        val best = try {
            val servers = ApiClient.service.getServers(bearer())
            val candidates = servers.filter { it.server_type == "wireguard" && it.canConnect && it.allow_auto_connect }
            autoSelectServer(candidates, measureAllPings(candidates), wireguardOnly = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppErrors.log("notification connect", e)
            val text = AppErrors.text(localized(app), e)
            fail(text); toast(text)
            return
        }
        if (best == null) {
            val text = str(R.string.notif_no_server)
            fail(text); toast(text)
            return
        }
        when (connect(best)) {
            Outcome.FAILED -> toast(statusMsg.value)
            Outcome.NEEDS_PERMISSION -> {
                // Разрешение VPN отозвали: системное окно из уведомления не показать (Android 12+
                // не даёт открыть приложение из ресивера) — просим открыть приложение
                pending.value = null
                prefs().edit().putBoolean(PREF_VPN_CONSENT, false).apply()
                idle("")
                syncNotification()
                toast(str(R.string.notif_open_app))
            }
            Outcome.CONNECTED -> {}
        }
    }

    private fun toast(text: String) {
        if (text.isNotEmpty()) android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun fail(message: String): Outcome {
        AppLog.w("не подключились: $message")
        KillSwitch.clearExpectedReplacement()
        idle(message)
        // Переключались между серверами: старый туннель уже погашен — уведомление «Отключено»
        if (connectedServer.value == null) syncNotification()
        return Outcome.FAILED
    }

    /** Ничего не делаем: кнопка снова «Подключить» / «Отключить». */
    private fun idle(message: String) {
        statusMsg.value = message
        isConnecting.value = false
        isDisconnecting.value = false
        connectingTo.value = null
    }

    // ── Сторож ───────────────────────────────────────────────────────────────

    private fun startMonitor(type: String) {
        stopMonitor()
        monitor = when (type) {
            "wireguard", "wireguard_proxy" -> scope.launch { watchWireGuard() }
            "vless", "hysteria", "trojan" -> scope.launch { watchSingbox() }
            // OpenVPN за сервером следит сам (OpenVpnService); здесь — только падение его процесса
            "openvpn_cloak" -> scope.launch { watchOpenVpnProcess() }
            else -> null   // «Режим РФ» — без сервера
        }
    }

    private fun stopMonitor() {
        monitor?.cancel()
        monitor = null
    }

    /** Only already verified AmneziaWG sessions reach this watchdog. */
    private suspend fun watchWireGuard() {
        var strikes = 0
        while (true) {
            delay(30_000L)
            if (!VpnManager.isConnected()) return
            val handshake = VpnManager.stats()?.third ?: continue
            val stale = System.currentTimeMillis() - handshake > 200_000L
            strikes = if (stale && hasInternet()) strikes + 1 else 0
            if (strikes >= 3) {
                connectedServer.value?.let { RouteHistory.record(it, RouteCheck.NoReply) }
                AppErrors.log("wireguard watchdog", IllegalStateException("no handshake since $handshake"))
                VpnEvents.vpnDropped.tryEmit(Unit)
                return
            }
        }
    }

    // UID counters include API traffic. Check the proxy independently even with incoming bytes.
    private suspend fun watchSingbox() {
        while (true) {
            delay(60_000)
            if (!SingboxManager.isConnected()) return
            var dead = !withContext(Dispatchers.IO) { SingboxManager.probeAlive() }
            if (dead) {
                delay(10_000)
                dead = !withContext(Dispatchers.IO) { SingboxManager.probeAlive() } && hasInternet()
            }
            if (dead && SingboxManager.isConnected()) {
                connectedServer.value?.let { RouteHistory.record(it, RouteCheck.NoTraffic) }
                AppErrors.log("sing-box watchdog", IllegalStateException("server stopped answering"))
                VpnEvents.vpnDropped.tryEmit(Unit)
                return
            }
        }
    }

    /**
     * Процесс «:ovpn» упал (Cloak на Go) — служба молча пропала, туннеля нет: как обрыв. Обычный обрыв
     * служба сообщает сама; отзыв VPN снаружи — тоже (onExternalStop отменит этого сторожа).
     */
    private suspend fun watchOpenVpnProcess() {
        while (true) {
            delay(3_000)
            if (OpenVpnService.isRunning) continue
            delay(1_500)   // событие самой службы (обрыв / отзыв) могло ещё не дойти
            if (op?.isActive == true || OpenVpnService.isRunning) return
            AppErrors.log("openvpn process", IllegalStateException("service process died"))
            OvpnBridge.cancelStaleNotification()
            VpnEvents.vpnDropped.tryEmit(Unit)
            return
        }
    }

    /**
     * Уведомления служб, оставшиеся после падения процесса: служб уже нет, а строка висит в шторке
     * (так висело уведомление OpenVPN рядом с уведомлением Hysteria2). В новом основном процессе
     * sing-box ещё не запущен; служба OpenVPN — в своём процессе, её проверяем.
     */
    private fun cancelStaleNotifications() {
        try {
            app.getSystemService(android.app.NotificationManager::class.java)
                ?.cancel(VpnNotificationHelper.NOTIFICATION_ID + 1)   // XrayVpnService
        } catch (_: Exception) {}
        OvpnBridge.cancelStaleNotification()
    }

    /** Рабочая сеть телефона (не VPN): без неё «сервер молчит» — не повод переподключаться. */
    private fun hasInternet(): Boolean = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm?.allNetworks?.any { n ->
            val c = cm.getNetworkCapabilities(n)
            c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } ?: true
    } catch (_: Exception) { true }

    /** Включён VPN другого приложения; собственный туннель и Kill Switch по UID не считаются чужими. */
    private fun otherVpnActive(): Boolean = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)!!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { n ->
                val c = cm.getNetworkCapabilities(n)
                c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.ownerUid != android.os.Process.myUid()
            }
        } else {
            @Suppress("DEPRECATION")
            val activeIsVpn = cm.getNetworkCapabilities(cm.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            // ownerUid появился только в Android 11. На 8–10 полагаемся на состояние своих служб.
            activeIsVpn && !anyTunnelUp() && !KillSwitch.engaged
        }
    } catch (_: Exception) { false }

    // ── Отключение ───────────────────────────────────────────────────────────

    private suspend fun disconnect() {
        AppLog.i("отключение пользователем")
        setWantConnected(false)
        sessionVerified = false
        pending.value = null
        isConnecting.value = false
        connectingTo.value = null
        isDisconnecting.value = true
        statusMsg.value = str(R.string.home_disconnecting)
        try {
            stopTunnels()
        } finally {
            KillSwitch.release(app)
            setDisconnected()
            idle("")
        }
    }

    /** Погасить всё, что запущено (туннели, byedpi, сторож). Kill Switch не трогает. */
    private suspend fun stopTunnels() {
        stopMonitor()
        if (OpenVpnService.isRunning) stopOpenVpn()
        if (XrayVpnService.isRunning || SingboxManager.isConnected()) stopXray()
        if (VpnManager.isConnected()) VpnManager.disconnect()
        stopBypass()
    }

    private suspend fun stopXray() {
        try { XrayVpnService.stop(app) } catch (e: Exception) { AppErrors.log("sing-box stop", e) }
        // Ждём реальной остановки: иначе «стоп» старого туннеля догонял запуск нового
        waitUntil(15_000) { !XrayVpnService.isRunning }
    }

    private suspend fun stopOpenVpn() {
        try { OpenVpnService.stop(app) } catch (e: Exception) { AppErrors.log("openvpn stop", e) }
        waitUntil(10_000) { !OpenVpnService.isRunning }
        OvpnBridge.cancelStaleNotification()
    }

    /** byedpi останавливается с ожиданием процесса — не на главном потоке. */
    private suspend fun stopBypass() = withContext(NonCancellable + Dispatchers.IO) { BypassManager.stop() }

    private suspend fun waitUntil(timeoutMs: Long, done: () -> Boolean) {
        withTimeoutOrNull(timeoutMs) { while (!done()) delay(100) }
    }

    // ── Состояние ────────────────────────────────────────────────────────────

    /**
     * Чьё уведомление показывать: у обычного AmneziaWG — VpnForegroundService, у sing-box (в т.ч.
     * AmneziaWG через прокси с правилами сайтов) и OpenVPN — уведомление их служб.
     */
    @Volatile private var ownNotification = false

    private fun onConnected(server: ServerResponse, type: String) {
        ownNotification = type != "wireguard"
        connectedServer.value = server
        // Разрешение VPN есть — «Подключить» в уведомлении может подключать без открытия приложения;
        // сервер запоминаем для «Постоянной VPN»
        prefs().edit()
            .putBoolean(PREF_VPN_CONSENT, true)
            .putBoolean(PREF_WANT_CONNECTED, true)
            .putString(PREF_LAST_SERVER, com.google.gson.Gson().toJson(server))
            .apply()
        VpnManager.connectedServerName = server.displayName(lang())
        KillSwitch.release(app)
        idle("")
        syncNotification()
    }

    private fun setDisconnected() {
        connectedServer.value = null
        appliedRules.value = null
        syncNotification()
    }

    /** WireGuard — уведомление VpnForegroundService (у sing-box / OpenVPN своё); без VPN — фоновый режим. */
    private fun syncNotification() {
        val s = connectedServer.value
        try {
            when {
                s != null && ownNotification -> VpnForegroundService.stop(app)
                s != null || prefs().getBoolean("background_mode", false) -> VpnForegroundService.start(app)
                else -> VpnForegroundService.stop(app)
            }
        } catch (e: Exception) {
            AppErrors.log("status notification", e)   // Android 12+ может запретить запуск из фона
        }
    }

    /** Туннель упал сам: служба остановилась или сторож решил, что сервер перестал отвечать. */
    private fun onDrop() {
        AppLog.w("обрыв туннеля")
        if (op?.isActive == true) return   // идёт подключение/отключение — оно само наведёт порядок
        val server = connectedServer.value ?: return
        launchOp { recover(server) }
    }

    /**
     * Kill Switch (если сессия была рабочей) и до 3 попыток переподключения. Если VPN тем временем
     * включили в другом приложении — не отбираем его.
     */
    private suspend fun recover(server: ServerResponse) {
        if (sessionVerified) KillSwitch.engage(app)
        stopTunnels()   // WireGuard после сторожа ещё «поднят», хотя сервер молчит
        setDisconnected()
        if (!prefs().getBoolean("auto_reconnect", true)) {
            idle(str(if (KillSwitch.engaged) R.string.reconnect_failed_killswitch else R.string.vpn_connection_lost))
            return
        }
        for (attempt in 1..3) {
            connectingTo.value = server
            isConnecting.value = true
            statusMsg.value = "${str(R.string.reconnecting)} ($attempt/3)…"
            delay(attempt * 2000L)   // 2, 4, 6 с
            if (otherVpnActive()) {
                KillSwitch.release(app)
                idle("")
                return
            }
            if (connect(server, auto = true) == Outcome.CONNECTED) return
            if (sessionVerified) KillSwitch.engage(app)
            AppErrors.log("auto-reconnect attempt $attempt", IllegalStateException(statusMsg.value))
        }
        idle(str(if (KillSwitch.engaged) R.string.reconnect_failed_killswitch else R.string.reconnect_failed))
    }

    /**
     * VPN выключили снаружи: другое VPN-приложение, «Отключить» в настройках Android. Это не обрыв —
     * без Kill Switch и переподключения. Раньше WireGuard в этом случае переподключался (а вызов
     * VpnService.prepare() при этом молча выключал VPN другого приложения), а VLESS/OpenVPN
     * продолжали показывать «Подключено».
     */
    private fun onExternalStop() {
        AppLog.i("VPN выключен снаружи (другое приложение / настройки Android)")
        val wasActive = connectedServer.value != null || isConnecting.value || KillSwitch.engaged
        setWantConnected(false)
        launchOp {
            stopTunnels()
            KillSwitch.release(app)
            sessionVerified = false
            pending.value = null
            setDisconnected()
            idle(if (wasActive) str(R.string.vpn_stopped_externally) else "")
        }
    }
}

internal fun matchesEndpoint(config: String, endpoint: String?): Boolean {
    if (endpoint.isNullOrBlank()) return false
    val address = config.lineSequence().firstOrNull {
        it.substringBefore('=').trim().equals("Endpoint", ignoreCase = true)
    }?.substringAfter('=')?.substringBefore('#')?.trim()
    return endpoint.trim().equals(address, ignoreCase = true)
}
