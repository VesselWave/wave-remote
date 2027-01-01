package me.vwave.remote

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.KeyEvent
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import me.vwave.remote.module.R

/** Expo boundary only: pairing, pins, SSAP and wake packets remain in the tested Java engine. */
class WaveRemoteModule : Module() {
  private val main = Handler(Looper.getMainLooper())
  private val network = Executors.newSingleThreadExecutor()
  /** App icons load a few at a time so a long app list doesn't queue behind one slow download. */
  private val icons = Executors.newFixedThreadPool(4)
  private lateinit var prefs: Prefs
  private lateinit var tv: Tv
  private lateinit var ble: Ble
  private var volume = -1
  private var muted = false
  private var detail: String? = null
  private var wakeUntil = 0L
  private var generation = 0
  private var foreground = true
  /** When the TV last went off; the probe holds back meanwhile so it doesn't catch the TV mid-shutdown. */
  private var offAt = 0L
  private var probing = false
  /** An automatic attempt is open but not yet trusted; the UI keeps showing the TV as disconnected. */
  private var quietAttempt = false
  /**
   * Someone is waiting on this attempt: they opened the app or asked to reconnect. Show it as connecting,
   * then why it failed, instead of the quiet treatment the background watch gets.
   */
  private var watched = false
  private var failedAttempts = 0
  /** The user disconnected on purpose (to add another TV); stay disconnected until they connect again. */
  private var paused = false
  /**
   * The TV connected while the app was open and RemoteService keeps it connected in the background,
   * reconnecting as needed, until the TV turns off, the user leaves, or reconnecting keeps failing.
   */
  private var session = false
  private val giveUp = Runnable { endSession() }
  private val confirm = Runnable {
    if (quietAttempt && tv.isReady) { quietAttempt = false; onState(Tv.State.READY, null) }
  }
  private val reconnect = Runnable { if (foreground && wakeUntil > System.currentTimeMillis()) probe() }
  /** Reconnects on its own once a paired TV is back, e.g. after it was turned on with its own remote. */
  private val watch = Runnable { probe() }
  private val wakeTimeout = Runnable {
    if (wakeUntil != 0L) {
      stopWake()
      detail = "The TV didn't wake up. Check Mobile TV On in the TV's settings."
      emit()
      watchSoon()
    }
  }
  private var held: HeldKey? = null
  private val scheduler = object : HeldKey.Scheduler {
    override fun now() = android.os.SystemClock.uptimeMillis()
    override fun post(task: Runnable, delayMs: Long) { main.postDelayed(task, delayMs) }
    override fun remove(task: Runnable) { main.removeCallbacks(task) }
  }

  companion object {
    private const val WATCH_MS = 3000L
    /** A TV in standby can keep its port open; probing it this often is still cheap. */
    private const val MAX_WATCH_MS = 10000L
    /** How long an automatic connection must hold before the app shows it, unless the TV says it is on first. */
    private const val CONFIRM_MS = 1500L
    private const val PROBE_TIMEOUT_MS = 1500
    /** webOS 24 keeps its socket open for about 6 s after "Request Power Off". */
    private const val OFF_QUIET_MS = 12000L
    /** Matches Tv.describe for a refused connection. */
    private const val NOT_REACHABLE = "TV not reachable (is it on?)"
    /** Awake time a background session keeps trying to reconnect, e.g. after leaving home Wi-Fi. */
    private const val GIVE_UP_MS = 120000L
    private var active: WeakReference<WaveRemoteModule>? = null
    /** A tap on RemoteService's notification, or the user closing it. */
    internal fun notificationAction(action: String) { active?.get()?.onNotificationAction(action) }
    internal fun pointer(action: (Tv) -> Unit) {
      val module = active?.get() ?: return
      if (module::tv.isInitialized && module.tv.isReady) action(module.tv)
    }
    @JvmStatic fun handleVolumeKey(event: KeyEvent): Boolean {
      val module = active?.get() ?: return false
      if (!module.foreground || module.quietAttempt || !module::tv.isInitialized || !module.tv.isReady) return false
      val uri = when (event.keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> "ssap://audio/volumeUp"
        KeyEvent.KEYCODE_VOLUME_DOWN -> "ssap://audio/volumeDown"
        else -> return false
      }
      if (event.action == KeyEvent.ACTION_DOWN) module.tv.request(uri)
      return true
    }
  }

  private fun prepare() {
    if (::tv.isInitialized) return
    val context = requireNotNull(appContext.reactContext)
    prefs = Prefs(context)
    tv = Tv(prefs, object : Tv.Listener {
      override fun onState(state: Tv.State, detail: String?) { this@WaveRemoteModule.onState(state, detail) }
      override fun onVolume(value: Int, muted: Boolean) { this@WaveRemoteModule.onVolume(value, muted) }
      override fun onName(name: String) { this@WaveRemoteModule.onName(name) }
      override fun onPlayback() { emit() }
      override fun onAwake() { main.removeCallbacks(confirm); confirm.run() }
    })
    ble = Ble(context)
    active = WeakReference(this)
  }

  override fun definition() = ModuleDefinition {
    Name("WaveRemote")
    Events("onChange")
    View(TvTouchpadView::class) {
      Prop("naturalEdge") { view: TvTouchpadView, natural: Boolean -> view.setNaturalEdge(natural) }
      Prop("naturalTwoFinger") { view: TvTouchpadView, natural: Boolean -> view.setNaturalTwoFinger(natural) }
    }

    AsyncFunction("snapshot") {
      prepare()
      snapshot()
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("connect") { host: String, name: String, btMac: String? ->
      prepare()
      require(host.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) && host.split('.').all { it.toInt() in 0..255 }) { "Enter a valid IPv4 address" }
      generation++
      endSession()
      stopWake()
      stopHeld()
      volume = -1
      muted = false
      tv.disconnect()
      prefs.setTv(host, name)
      if (btMac != null && btMac.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}"))) prefs.setBtMac(btMac)
      userConnect()
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("rename") { host: String, label: String ->
      prepare()
      require(label.trim().length <= 40) { "Use a name of 40 characters or fewer" }
      prefs.setLabel(host, label)
      emit()
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("reconnect") { prepare(); stopWake(); userConnect() }.runOnQueue(Queues.MAIN)
    AsyncFunction("disconnect") { prepare(); paused = true; quietAttempt = false; watched = false; endSession(); stopHeld(); stopWake(); tv.disconnect() }.runOnQueue(Queues.MAIN)
    AsyncFunction("forget") {
      prepare()
      generation++
      endSession(); stopHeld(); stopWake(); tv.disconnect(); prefs.forget()
      volume = -1; muted = false; detail = null; watched = false
      emit()
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("discover") {
      val context = requireNotNull(appContext.reactContext)
      Net.discover(context, 2500).map { (host, found) ->
        mapOf("host" to host, "name" to found.name, "btMac" to found.btMac)
      }
    }

    AsyncFunction("request") { uri: String, payload: Map<String, Any?>?, promise: Promise ->
      prepare()
      tv.request(uri, payload?.let { JSONObject(it) }, answer(promise))
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("playPause") { promise: Promise -> prepare(); tv.playPause(answer(promise)) }.runOnQueue(Queues.MAIN)

    AsyncFunction("button") { key: String -> prepare(); tv.button(key) }.runOnQueue(Queues.MAIN)
    AsyncFunction("move") { dx: Int, dy: Int -> prepare(); tv.move(dx, dy) }.runOnQueue(Queues.MAIN)
    AsyncFunction("scroll") { dx: Int, dy: Int -> prepare(); tv.scroll(dx, dy) }.runOnQueue(Queues.MAIN)
    AsyncFunction("click") { prepare(); tv.click() }.runOnQueue(Queues.MAIN)
    AsyncFunction("startHeld") { key: String, pointer: Boolean ->
      prepare(); stopHeld()
      if (tv.isReady) {
        held = HeldKey(scheduler, { if (pointer) tv.button(key) else tv.request(key) }, pointer)
        held?.start()
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("stopHeld") { stopHeld() }.runOnQueue(Queues.MAIN)
    AsyncFunction("preferences") { touchpad: Boolean, naturalEdge: Boolean, naturalTwoFinger: Boolean ->
      prepare(); stopHeld(); prefs.setTouchpad(touchpad); prefs.setNaturalEdge(naturalEdge)
      prefs.setNaturalTwoFinger(naturalTwoFinger); emit()
    }.runOnQueue(Queues.MAIN)

    // Resolves a TV icon URL to a cached local file; the UI can't trust the TV's certificate itself.
    AsyncFunction("icon") { url: String, promise: Promise ->
      prepare()
      val host = prefs.host()
      val pin = prefs.certPin()
      val dir = java.io.File(requireNotNull(appContext.reactContext).cacheDir, "tv-icons")
      icons.execute {
        try {
          // The URL names the TV and a content hash, so a cached file never goes stale.
          val name = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
          val file = java.io.File(dir, name)
          if (!file.isFile) {
            val bytes = Tv.fetchResource(url, host, pin)
            dir.mkdirs()
            val partial = java.io.File(dir, "$name.part")
            partial.writeBytes(bytes)
            if (!partial.renameTo(file)) throw java.io.IOException("Could not cache the icon")
          }
          promise.resolve(android.net.Uri.fromFile(file).toString())
        } catch (error: Exception) {
          promise.reject("ICON_UNAVAILABLE", error.message ?: "Icon unavailable", error)
        }
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("setBackground") { on: Boolean ->
      prepare(); prefs.setBackground(on)
      if (!on) endSession() else if (tv.isReady && !quietAttempt) beginSession()
      emit()
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("setSeparatePlayPause") { on: Boolean -> prepare(); prefs.setSeparatePlayPause(on); emit() }.runOnQueue(Queues.MAIN)
    // Asks Android to stop battery optimization from cutting the background connection. Automatic
    // requests (always = false) happen once; the settings sheet can ask again.
    AsyncFunction("allowBackground") { always: Boolean ->
      prepare()
      if (batteryRestricted() && (always || !prefs.batteryPrompted())) {
        prefs.setBatteryPrompted()
        val activity = requireNotNull(appContext.currentActivity) { "Open Wave Remote first" }
        val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
        try { activity.startActivity(ask) }
        catch (missing: ActivityNotFoundException) {
          // Some Android builds leave out the prompt; their battery settings list still works.
          activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("openNotificationSettings") {
      val activity = requireNotNull(appContext.currentActivity) { "Open Wave Remote first" }
      activity.startActivity(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("setFavorites") { ids: List<String> -> prepare(); prefs.setFavorites(ids); emit() }.runOnQueue(Queues.MAIN)
    AsyncFunction("setHidden") { ids: List<String> -> prepare(); prefs.setHidden(ids); emit() }.runOnQueue(Queues.MAIN)
    AsyncFunction("power") { bluetooth: Boolean, promise: Promise ->
      prepare()
      paused = false
      if (tv.isReady) {
        tv.powerOff()
        promise.resolve()
      } else {
        val macs = prefs.macs()
        val canBle = prefs.btMac() != null && prefs.wakeRegistered()
        if (macs.isEmpty() && !canBle) {
          promise.reject("WAKE_UNAVAILABLE", "Turn on and connect to the TV once to learn its wake-up addresses.", null)
        } else {
          stopWake()
          watched = false // Waking reports its own progress and failure.
          wakeUntil = System.currentTimeMillis() + 40000
          detail = null
          if (bluetooth && canBle) detail = ble.start(prefs.wakeAddress(), prefs.btMac())
          val host = prefs.host()
          val token = generation
          network.execute {
            try { if (macs.isNotEmpty()) Net.wake(macs, host) }
            catch (error: Exception) {
              main.post { if (token == generation && wakeUntil != 0L) { detail = "Wake-on-LAN failed: ${error.message}"; emit() } }
            }
          }
          main.postDelayed(reconnect, 1500)
          main.postDelayed(wakeTimeout, 40000)
          emit()
          promise.resolve()
        }
      }
    }.runOnQueue(Queues.MAIN)

    OnActivityEntersForeground {
      main.post {
        foreground = true
        if (::tv.isInitialized) {
          if (tv.isReady) {
            tv.checkConnection()
            if (!quietAttempt) { beginSession(); tv.preparePointer() }
          } else if (!paused && prefs.host() != null && tv.state() == Tv.State.DISCONNECTED) {
            if (prefs.clientKey() != null) watched = true
            probe()
          }
          // Battery and notification permissions may have changed in Settings meanwhile.
          emit()
          RemoteService.refresh()
        }
      }
    }
    OnActivityEntersBackground {
      main.post {
        foreground = false; watched = false
        if (!session) main.removeCallbacks(watch)
        // The notification only needs the control socket; leave the cursor to whichever remote is in use.
        if (::tv.isInitialized) { stopHeld(); stopWake(); tv.closePointer() }
      }
    }
    OnDestroy {
      main.post {
        generation++
        foreground = false
        if (::tv.isInitialized) endSession()
        main.removeCallbacks(watch)
        if (::tv.isInitialized) { stopHeld(); stopWake(); tv.disconnect() }
        if (active?.get() === this@WaveRemoteModule) active = null
        network.shutdownNow()
      }
    }
  }

  /** Settles [promise] with the TV's answer, or rejects it when the TV stays silent. */
  private fun answer(promise: Promise): Tv.Callback {
    var completed = false
    val timeout = Runnable {
      if (!completed) { completed = true; promise.reject("TIMEOUT", "The TV didn't respond. Try again.", null) }
    }
    main.postDelayed(timeout, 12000)
    return Tv.Callback { result, error ->
      if (!completed) {
        completed = true
        main.removeCallbacks(timeout)
        if (error != null) promise.reject("TV_REQUEST", error, null)
        else promise.resolve(jsonMap(result ?: JSONObject()))
      }
    }
  }
  private fun stopHeld() { held?.stop(); held = null }
  private fun stopWake() {
    wakeUntil = 0
    main.removeCallbacks(reconnect)
    main.removeCallbacks(wakeTimeout)
    if (::ble.isInitialized) ble.stop()
  }

  private fun onState(state: Tv.State, info: String?) {
    android.util.Log.d("WaveRemote", "TV connection: ${state.name}")
    if (quietAttempt) {
      when (state) {
        Tv.State.READY -> { main.removeCallbacks(confirm); main.postDelayed(confirm, CONFIRM_MS); return }
        Tv.State.CONNECTING -> return
        // The TV wants its prompt accepted; show that as usual.
        Tv.State.PAIRING -> quietAttempt = false
        Tv.State.DISCONNECTED -> {
          quietAttempt = false
          main.removeCallbacks(confirm)
          // Didn't hold: the TV is in standby or still shutting down. Back off before verifying its
          // address again, and keep showing what was there unless someone is waiting on this attempt.
          failedAttempts++; watchSoon()
          if (watched) { watched = false; detail = info ?: NOT_REACHABLE; emit() }
          return
        }
      }
    }
    detail = info
    if (state != Tv.State.CONNECTING) watched = false
    if (state != Tv.State.READY) stopHeld()
    if (state == Tv.State.READY) {
      failedAttempts = 0
      stopWake()
      main.removeCallbacks(giveUp)
      if (foreground) { beginSession(); tv.preparePointer() }
      if (prefs.udn() == null || prefs.btMac() == null) {
        val host = prefs.host()
        val token = generation
        network.execute {
          val found = Net.discover(requireNotNull(appContext.reactContext), 2500, host)[host]
          main.post {
            if (token == generation && host == prefs.host() && found != null) {
              if (found.btMac != null) prefs.setBtMac(found.btMac)
              if (found.udn != null) prefs.setUdn(found.udn)
              emit()
            }
          }
        }
      }
    } else if (state == Tv.State.DISCONNECTED && wakeUntil > System.currentTimeMillis()) {
      main.removeCallbacks(reconnect)
      main.postDelayed(reconnect, 2000)
    } else if (state == Tv.State.DISCONNECTED) {
      if (info == "TV is off") { offAt = android.os.SystemClock.uptimeMillis(); endSession() }
      else if (session) { main.removeCallbacks(giveUp); main.postDelayed(giveUp, GIVE_UP_MS) }
      // The old IP may now belong to another TV. Rediscover using our saved certificate.
      watchSoon()
    }
    emit()
  }

  private fun userConnect() {
    paused = false
    quietAttempt = false
    failedAttempts = 0
    main.removeCallbacks(confirm)
    if (prefs.clientKey() == null) tv.connect()
    else {
      tv.disconnect()
      // Finding the TV takes a few seconds before its socket opens; that is still connecting.
      watched = true
      emit()
      probe()
    }
  }

  private fun watchSoon() {
    main.removeCallbacks(watch)
    val backoff = minOf(WATCH_MS shl minOf(failedAttempts, 4), MAX_WATCH_MS)
    val quiet = offAt + OFF_QUIET_MS - android.os.SystemClock.uptimeMillis()
    main.postDelayed(watch, maxOf(backoff, quiet))
  }

  private fun probe() {
    if (!(foreground || session) || paused || probing || !::tv.isInitialized || tv.state() != Tv.State.DISCONNECTED) return
    val host = prefs.host() ?: return
    if (prefs.clientKey() == null) return // Pairing needs the user at the TV; don't start it unasked.
    val pin = prefs.certPin()
    val udn = prefs.udn()
    val btMac = prefs.btMac()
    val name = prefs.name()
    val token = generation
    probing = true
    network.execute {
      val resolved = Net.findPaired(requireNotNull(appContext.reactContext), host, pin, udn, btMac, name, PROBE_TIMEOUT_MS)
      main.post {
        probing = false
        if (token != generation || host != prefs.host() || !(foreground || session) || paused) return@post
        if (tv.state() != Tv.State.DISCONNECTED) return@post
        if (resolved != null) {
          if (resolved != host) { prefs.relocate(resolved); emit() }
          quietAttempt = wakeUntil == 0L
          tv.connect()
        } else if (wakeUntil > System.currentTimeMillis()) {
          main.postDelayed(reconnect, 2000)
        } else {
          watchSoon()
          if (watched) { watched = false; detail = NOT_REACHABLE; emit() }
        }
      }
    }
  }
  private fun onVolume(value: Int, mute: Boolean) { volume = value; muted = mute; emit() }
  private fun onName(name: String) { emit() }

  private fun snapshot(): Map<String, Any?> = mapOf(
    "host" to prefs.host(), "name" to (prefs.host()?.let { prefs.label(it) } ?: prefs.name()), "paired" to (prefs.clientKey() != null),
    "state" to (if (quietAttempt || tv.state() == Tv.State.DISCONNECTED) { if (watched) "connecting" else "disconnected" }
      else tv.state().name.lowercase()), "detail" to detail,
    "volume" to volume, "muted" to muted, "playback" to tv.playback().name.lowercase(),
    "separatePlayPause" to prefs.separatePlayPause(), "touchpad" to prefs.touchpad(),
    "naturalEdge" to prefs.naturalEdge(), "naturalTwoFinger" to prefs.naturalTwoFinger(),
    "waking" to (wakeUntil != 0L), "favorites" to prefs.favorites(), "hidden" to prefs.hidden(),
    "canWakeBluetooth" to (prefs.btMac() != null && prefs.wakeRegistered()),
    "background" to prefs.background(), "batteryRestricted" to batteryRestricted(),
    "notifications" to context().getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled(),
    "tvs" to prefs.hosts().filter { prefs.paired(it) || it == prefs.host() }
      .map { mapOf("host" to it, "name" to (prefs.label(it) ?: prefs.name(it)), "tvName" to prefs.name(it),
        "label" to prefs.label(it), "paired" to prefs.paired(it)) }
  )
  private fun emit() { syncService(); sendEvent("onChange", snapshot()) }

  private fun context() = requireNotNull(appContext.reactContext)
  private fun batteryRestricted() =
    !context().getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context().packageName)

  /** Only from the foreground: Android doesn't let a background app start a foreground service. */
  private fun beginSession() { if (prefs.background()) session = true }

  /** Ends the background session; a connection left in the background is closed so it can reconnect later. */
  private fun endSession() {
    main.removeCallbacks(giveUp)
    if (!session) return
    session = false
    syncService()
    if (!foreground) {
      main.removeCallbacks(watch)
      quietAttempt = false
      tv.disconnect()
    }
  }

  /** Starts, updates or stops RemoteService to match the session. */
  private fun syncService() {
    if (!session || !prefs.background()) { RemoteService.stop(); return }
    val ready = tv.isReady && !quietAttempt
    val name = prefs.host()?.let { prefs.label(it) } ?: prefs.name() ?: "LG TV"
    val res = context().resources
    val text = when {
      !ready -> res.getString(R.string.wave_status_reconnecting)
      muted -> res.getString(R.string.wave_status_muted)
      volume >= 0 -> res.getString(R.string.wave_status_volume, volume)
      else -> res.getString(R.string.wave_status_connected)
    }
    if (!RemoteService.show(context(), RemoteService.Status(name, text, ready, if (prefs.separatePlayPause()) null else tv.playback()))) session = false
  }

  private fun onNotificationAction(action: String) {
    if (!::tv.isInitialized) return
    if (action == RemoteService.DISMISSED) { endSession(); return }
    if (!tv.isReady || quietAttempt) {
      // The connection dropped while the phone slept; a tap is a good moment to try again now.
      failedAttempts = 0
      probe()
      return
    }
    when (action) {
      RemoteService.VOLUME_UP -> tv.request("ssap://audio/volumeUp")
      RemoteService.VOLUME_DOWN -> tv.request("ssap://audio/volumeDown")
      RemoteService.PLAY_PAUSE -> tv.playPause(null)
      RemoteService.PLAY -> tv.request("ssap://media.controls/play")
      RemoteService.PAUSE -> tv.request("ssap://media.controls/pause")
    }
  }
  private fun jsonMap(value: JSONObject): Map<String, Any?> = value.keys().asSequence().associateWith { jsonValue(value.opt(it)) }
  private fun jsonValue(value: Any?): Any? = when (value) {
    JSONObject.NULL -> null
    is JSONObject -> jsonMap(value)
    is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
    else -> value
  }
}
