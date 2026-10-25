package org.circa.watchlink

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.SensorManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import java.util.LinkedHashMap

/**
 * Foreground service (connectedDevice|health) that makes the watch look like a Bangle.js to Gadgetbridge.
 * Stages (a) connect + battery, (b) notifications, (c) realtime HR/steps + 10-min push, (d) history fetch
 * of watchlink/README.md ("Protocol") Everything runs on one handler thread.
 */
class WatchLinkService : Service(), BleServer.Listener {

    private lateinit var thread: HandlerThread
    private lateinit var h: Handler
    private lateinit var ble: BleServer
    private lateinit var sensors: Sensors
    private lateinit var log: ActivityLog
    private lateinit var sleep: SleepTracking
    private lateinit var nm: NotificationManager
    private val notifyPolicy = NotifyPolicy()

    /** GB's reply/action handle queues as the phone sees them (see [GbHandles]); service thread only. */
    private val gbHandles = GbHandles()

    /** The last `notify` per GB id, to repost a card without the actions GB can no longer resolve. */
    private val lastNotify = object : LinkedHashMap<Long, Map<String, Any?>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Map<String, Any?>>?) = size > 64
    }
    private val navAlert = NavAlert()

    /** Route and health alerts are notification-grade buzzes, not alarms: the usage a notification's own vibration gets. */
    private val notificationVibration: VibrationAttributes =
        VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_NOTIFICATION).build()

    /** The last scheduled HR samples for [HeartAlerts] (oldest first, a few minutes' worth). */
    private val hrAlertSamples = ArrayList<HeartAlerts.Sample>()
    private var lastHighAlertMs = 0L
    private var lastLowAlertMs = 0L
    private lateinit var alertPrefs: SharedPreferences

    /** Gadgetbridge link state used to detect a drop (the phone-left-behind alert starts there). */
    private var linkWasConnected = false
    private var phoneLeftPending = false
    private var phoneLeftFired = false
    private var phoneLeftAt = 0L
    private var phoneLeftStepBase = -1L
    private var phoneLeftWorn = true
    private var phoneLeftEnabled = false
    private lateinit var power: PowerManager
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var vib: Vibrator
    private val liveHr = LiveHrPolicy()
    private val hrSchedule = HrSampleSchedule()
    private var fgsHealth = false
    private var fgsOk = false
    private var fgsNotif: Notification? = null
    private var name = ""

    private var batLevel = -1
    private var batChg = -1
    private var rtRunning = false
    private var rtHrm = false
    private var rtStp = false
    private var rtInt = 10
    private var rtStepBase = -1L
    private var rtSeq = 0
    private var finding = false
    private var findUntil = 0L
    private var nextBucketEnd = 0L
    private var bucketPi: PendingIntent? = null
    private var nextHrSampleAt = 0L
    private var hrSamplePi: PendingIntent? = null
    private var hrCapPi: PendingIntent? = null

    // ---- wakelock holders (see the "wakelock: token bookkeeping" section) ----
    private var wakeTokenSeq = 0
    private var wakeHrToken = 0
    private var wakeHrGraceToken = 0
    private var wakeRtToken = 0
    private var wakeFindToken = 0
    private val wakeHolds = LinkedHashMap<Int, WakeHold>()

    /** Non-null while the bucket's HR window is open. */
    private var hrWindow: HrWindow? = null

    /** True when the open window's wake also covers a bucket close (only for the per-acquisition log). */
    private var hrBatched = false
    private val hrWindowCap = Runnable {
        val w = hrWindow
        if (w != null && w.capReached(SystemClock.elapsedRealtime())) endHrWindow("cap")
    }

    /**
     * Backstop for the NO_CONTACT grace: the sensor reports no-contact once per window, so the first event arms
     * this and the window ends here if no usable reading arrived in the meantime (see [HrWindow.onNoContact]).
     */
    private val hrWindowNoContact = Runnable {
        val w = hrWindow
        if (w != null && w.noContactTimedOut(SystemClock.elapsedRealtime())) endHrWindow("no-contact")
    }

    private class WakeHold(val reason: String, val until: Long)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "WatchLink service", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationChannel(CH_NOTIFY, "Phone notifications", NotificationManager.IMPORTANCE_DEFAULT)
        n.enableVibration(true)
        n.vibrationPattern = longArrayOf(0, 60)   // short buzz; keeps the notification noticeable without a heads-up
        nm.createNotificationChannel(n)
        nm.deleteNotificationChannel(CH_NOTIFY_LEGACY)
        val c = NotificationChannel(CH_CALL, "Phone calls", NotificationManager.IMPORTANCE_HIGH)
        c.enableVibration(true)
        nm.createNotificationChannel(c)
        // Health alerts buzz through the vibrator only when theater mode is off, so the channels carry no pattern of
        // their own (a channel vibration would bypass that check).
        nm.createNotificationChannel(
            NotificationChannel(CH_HR_ALERTS, "Heart rate alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_PHONE_LEFT, "Phone left behind", NotificationManager.IMPORTANCE_DEFAULT).apply {
                enableVibration(false)
            }
        )
        vib = getSystemService(VibratorManager::class.java).defaultVibrator
        power = getSystemService(PowerManager::class.java)
        wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "watchlink:work")
        // Non-reference-counted: acquire()/release() must not nest (see "wakelock: token bookkeeping" for why every
        // holder goes through wakeAcquire/wakeRelease instead of touching `wake` directly).
        wake.setReferenceCounted(false)
        goForeground()
        if (!fgsOk) {
            // No foreground at all: don't run as a background service (it would be killed, and START_STICKY would
            // bring it straight back into the same failure). Stop and wait for the next Start / boot.
            Log.i(TAG, "no foreground service type could be started; stopping (no sticky restart)")
            stopSelf()
            return
        }
        thread = HandlerThread("watchlink")
        thread.start()
        h = Handler(thread.looper)
        h.post { startWork() }
    }

    private fun granted(p: String): Boolean = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun healthPermOk(): Boolean =
        granted("android.permission.health.READ_HEART_RATE") || granted("android.permission.BODY_SENSORS")
                || granted("android.permission.ACTIVITY_RECOGNITION")

    /** Local UTC offset used for "steps since local midnight": GB's tz once known, else the watch's default zone. */
    private fun tzOffsetMs(): Int {
        val now = if (::log.isInitialized) log.now() else System.currentTimeMillis()
        val tz = if (::log.isInitialized) log.tzHours else Double.NaN
        return if (tz.isNaN()) java.util.TimeZone.getDefault().getOffset(now)
        else Math.round(tz * 3_600_000.0).toInt()
    }

    /**
     * Follow the phone's UTC offset (GB's `E.setTimeZone`), but only when the user asked for an automatic time
     * zone: this watch has no SIM and no location provider, so time_zone_detector reports NOT_SUPPORTED and the
     * setting alone leaves it in GMT. TzPolicy picks the zone; AlarmManager.setTimeZone needs SET_TIME_ZONE
     * (privileged - declared in the manifest and allowlisted by the device build), so a missing grant is logged
     * and otherwise ignored. Called after every setTime line, i.e. on each connect and periodic time sync.
     */
    private fun applyPhoneTimeZone() {
        val now = log.now()
        val current = java.util.TimeZone.getDefault().id
        val auto = try {
            Settings.Global.getInt(contentResolver, Settings.Global.AUTO_TIME_ZONE, 0) == 1
        } catch (e: Exception) {
            Log.i(TAG, "tz: auto_time_zone unreadable: $e")
            false
        }
        val phone = if (log.tzHours.isNaN()) null else Math.round(log.tzHours * 3_600_000.0).toInt()
        val phoneText = if (phone == null) "?" else "" + phone / 3_600_000.0
        val id = TzPolicy.choose(auto, current, phone, now)
        if (id == null) {
            Log.i(TAG, "tz phone=$phoneText current=$current action=" + (if (!auto) "off" else "unknown"))
        } else if (id == current) {
            Log.i(TAG, "tz phone=$phoneText current=$current action=keep")
        } else {
            try {
                getSystemService(AlarmManager::class.java).setTimeZone(id)
                Log.i(TAG, "tz phone=$phoneText current=$current action=set $id")
            } catch (e: Exception) {
                Log.i(TAG, "tz phone=$phoneText current=$current action=set $id failed: $e")
            }
        }
    }

    /**
     * Foreground with connectedDevice|health if the platform allows it from the current context, else connectedDevice
     * only, so the BLE link always comes up (e.g. from BOOT_COMPLETED). health is added later by ensureHealth().
     */
    private fun goForeground() {
        fgsNotif = Notification.Builder(this, CH_SERVICE)
            .setSmallIcon(R.drawable.circa_ic_watch)
            .setContentTitle("WatchLink")
            .setContentText("Gadgetbridge link (Bangle.js mode)")
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        val n = fgsNotif!!
        val healthOk = healthPermOk()
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (healthOk) ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH else 0)
        try {
            startForeground(FGS_ID, n, type)
            fgsHealth = healthOk
            fgsOk = true
            Log.i(TAG, "startForeground ok, types=connectedDevice" + (if (healthOk) "|health" else ""))
        } catch (e: RuntimeException) {
            Log.i(TAG, "FGS_HEALTH_DENIED startForeground(connectedDevice|health) failed: $e; retrying connectedDevice only")
            try {
                startForeground(FGS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                fgsHealth = false
                fgsOk = true
                Log.i(TAG, "startForeground ok, types=connectedDevice (no health yet; will retry at each 10-min bucket"
                        + " and when the app is opened)")
            } catch (e2: RuntimeException) {
                Log.i(TAG, "startForeground failed: $e2")
            }
        }
    }

    /** Add the health FGS type if we don't hold it yet. Called when it may now be permitted; never loops. */
    private fun ensureHealth(why: String) {
        if (fgsHealth || !fgsOk || !healthPermOk()) return
        try {
            startForeground(
                FGS_ID, fgsNotif!!, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            )
            fgsHealth = true
            Log.i(TAG, "FGS health added ($why), types=connectedDevice|health")
        } catch (e: RuntimeException) {
            Log.i(TAG, "FGS health still not permitted ($why): $e; keeping connectedDevice")
        }
    }

    private val btRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val st = i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
            Log.i(TAG, "bluetooth adapter state $st (ble running=" + (if (::ble.isInitialized) ble.isRunning() else false) + ")")
            if (!::ble.isInitialized) return
            if (st == android.bluetooth.BluetoothAdapter.STATE_ON && !ble.isRunning()) {
                ble.start(name)
            } else if (st == android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF && ble.isRunning()) {
                ble.stop()
            }
        }
    }

    private fun startWork() {
        running = true
        Log.i(TAG, "service start: sdk=" + android.os.Build.VERSION.SDK_INT
                + " perms BT_CONNECT=" + granted("android.permission.BLUETOOTH_CONNECT")
                + " BT_ADVERTISE=" + granted("android.permission.BLUETOOTH_ADVERTISE")
                + " READ_HEART_RATE=" + granted("android.permission.health.READ_HEART_RATE")
                + " HEALTH_BG=" + granted("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND")
                + " BODY_SENSORS=" + granted("android.permission.BODY_SENSORS")
                + " ACTIVITY_RECOGNITION=" + granted("android.permission.ACTIVITY_RECOGNITION")
                + " POST_NOTIFICATIONS=" + granted("android.permission.POST_NOTIFICATIONS")
                + " exactAlarms=" + getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
                + " fgsHealth=" + fgsHealth)
        log = ActivityLog(this)
        // The launcher reads these through HealthProvider; the clock must be WatchLink's (phone-synced) time.
        HealthStore.attach(this) { log.now() }
        PhoneStore.attach(this) { log.now() }
        alertPrefs = getSharedPreferences(PREFS_ALERTS, MODE_PRIVATE)
        lastHighAlertMs = alertPrefs.getLong(KEY_LAST_HIGH, 0L)
        lastLowAlertMs = alertPrefs.getLong(KEY_LAST_LOW, 0L)
        instance = this
        sensors = Sensors(
            getSystemService(SensorManager::class.java),
            h,
            { bpm, acc, eventMs ->
                // The bucket mean (§4.3) is accumulated here as readings arrive, so the value is already in the
                // open bucket when it closes even if the window ends early; GB gets the mean of what was measured.
                // Sensors has already dropped the replayed cached event: only fresh readings get here.
                log.addHr(bpm)
                HealthStore.onHr(log.now(), bpm)
                val w = hrWindow
                if (w != null && w.onSample(bpm, acc, eventMs)) endHrWindow("reading")
            },
            { total ->
                HealthStore.onSteps(log.now(), total, tzOffsetMs())
                maybePhoneLeft(total)
            },
            { atMs ->
                // Off-wrist the PPG reports NO_CONTACT once per window; arm the grace backstop and end the window
                // early (reason "no-contact") if no usable reading arrives inside it (see HrWindow).
                val w = hrWindow
                if (w != null) {
                    val first = !w.noContactSeen()
                    if (w.onNoContact(atMs)) endHrWindow("no-contact")
                    else if (first) {
                        val left = w.noContactDeadlineMs() - atMs
                        h.postDelayed(hrWindowNoContact, left)
                        // On the wake-up variant nothing holds the CPU; keep it up for the grace (<= 3 s) only, so
                        // the backstop above runs instead of the PPG staying on until the cap alarm.
                        if (wakeHrToken == 0 && wakeHrGraceToken == 0) wakeHrGraceToken = wakeAcquire("hr-grace", left)
                    }
                }
            },
            setOf(REASON_HR_WINDOW),
        )
        sensors.startSteps()
        sleep = SleepTracking(this, getSystemService(SensorManager::class.java), h, log, ::wakeAcquire, ::wakeRelease) {
            PendingIntent.getService(
                this, 98, Intent(this, WatchLinkService::class.java).setAction(ACTION_SMART_TICK),
                PendingIntent.FLAG_IMMUTABLE,
            )
        }
        sleep.start()
        registerReceiver(batteryRx, IntentFilter(Intent.ACTION_BATTERY_CHANGED), null, h)
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
        val current = try {
            (getSystemService(BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter?.name
        } catch (e: SecurityException) {
            null
        }
        name = BleName.choose(current, id)
        uiName = name
        ui("starting", null)
        ble = BleServer(this, h, this)
        // At boot the adapter may still be turning on: (re)start the server whenever it reaches STATE_ON.
        registerReceiver(btRx, IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED), null, h)
        ble.start(name)
        // Live HR while the screen is on (and not in theater mode), plus the provider's notify throttle. See
        // updateLiveHr(): no wakelock, the display already keeps the AP awake.
        registerReceiver(
            screenRx,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            null,
            h
        )
        // Flush the step state at power-off (the counter resets on the next boot). Dynamic registration: a
        // manifest receiver would not get ACTION_SHUTDOWN anyway.
        registerReceiver(shutdownRx, IntentFilter(Intent.ACTION_SHUTDOWN), null, h)
        updateLiveHr("service start")
        // activity bucket clock
        log.startBucket(sensors.stepTotal())
        startHrWindow("service start")
        scheduleBucket()
        scheduleHrSample()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!fgsOk) {     // onCreate couldn't go foreground and already called stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null) {
            // START_STICKY restart after the process was killed. Honour a Stop pressed since then.
            val want = wantRunning(this)
            Log.i(TAG, "AUTOSTART sticky restart (process was killed) want_running=$want")
            if (!want) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val a = if (intent == null) ACTION_START else intent.action.toString()
        if (ACTION_STOP == a) {
            Log.i(TAG, "stop requested")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (::h.isInitialized) h.post { handleIntent(a, intent) }
        return START_STICKY
    }

    private fun handleIntent(a: String, intent: Intent?) {
        if (ACTION_ENSURE_HEALTH == a) {
            ensureHealth("app opened")
        } else if (ACTION_START == a && intent != null && "activity" == intent.getStringExtra(EXTRA_ORIGIN)) {
            ensureHealth("Start pressed")
        } else if (ACTION_BUCKET == a) {
            onBucketAlarm()
        } else if (ACTION_SMART_TICK == a) {
            if (::sleep.isInitialized) sleep.smartTick()
        } else if (ACTION_HR_SAMPLE == a) {
            onHrSampleAlarm()
        } else if (ACTION_HR_CAP == a) {
            hrWindowCap.run()
        } else if (ACTION_NOTIF_OPEN == a || ACTION_NOTIF_DISMISS == a) {
            val id = intent!!.getLongExtra("id", 0)
            val m = msg("notify")
            m["n"] = if (ACTION_NOTIF_OPEN == a) "OPEN" else "DISMISS"
            m["id"] = id
            Log.i(TAG, "user action on watch notification id=$id -> " + m["n"])
            if (ACTION_NOTIF_DISMISS == a) lastNotify.remove(id)
            sendAll(m)
        } else if (ACTION_NOTIF_REPLY == a) {
            val id = intent!!.getLongExtra("id", 0)
            val text = NotifActions.replyText(RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY))
            if (text == null) {
                Log.i(TAG, "user reply on watch notification id=$id: empty, not sent")
                return
            }
            deliverNotifAction(id, NotifActions.replyMsg(id, text))
        } else if (ACTION_NOTIF_INVOKE == a) {
            val id = intent!!.getLongExtra("id", 0)
            deliverNotifAction(id, NotifActions.invokeMsg(id, intent.getIntExtra("index", -1)))
        } else if (ACTION_CALL_ACCEPT == a || ACTION_CALL_REJECT == a) {
            val m = msg("call")
            m["n"] = if (ACTION_CALL_ACCEPT == a) "ACCEPT" else "REJECT"
            nm.cancel(TAG_CALL, 1)
            Log.i(TAG, "user call action -> " + m["n"])
            sendAll(m)
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "service destroy")
        instance = null
        PhoneStore.setConnected(false)
        running = false
        uiState = "stopped"
        if (::h.isInitialized) {
            h.post {
                stopRealtime("service stop")
                endHrWindow("service stop")
                stopFind()
                if (::sensors.isInitialized) sensors.stopAll()
                if (::sleep.isInitialized) sleep.stop()
                ble.stop()
                try { unregisterReceiver(batteryRx) } catch (ignored: Exception) {}
                try { unregisterReceiver(btRx) } catch (ignored: Exception) {}
                try { unregisterReceiver(screenRx) } catch (ignored: Exception) {}
                try { unregisterReceiver(shutdownRx) } catch (ignored: Exception) {}
                val am = getSystemService(AlarmManager::class.java)
                bucketPi?.let { am.cancel(it) }
                hrSamplePi?.let { am.cancel(it) }
                if (wake.isHeld) wake.release()
                thread.quitSafely()
            }
        }
        super.onDestroy()
    }

    // ---- UI state ----
    private fun ui(state: String?, last: String?) {
        if (state != null) {
            uiState = state
            Log.i(TAG, "STATE $state")
        }
        if (last != null) uiLast = last
        val linkCount = if (::ble.isInitialized) ble.links.size else 0
        uiDetail = "links $linkCount · bat $batLevel%" + (if (batChg == 1) "+" else "") +
                "\nHR " + (if (::sensors.isInitialized) sensors.latestHr(120_000) else 0) +
                (if (::sensors.isInitialized && sensors.hrOn()) " (on)" else "") +
                " · steps " + (if (::sensors.isInitialized) log.openSteps(sensors.stepTotal()) else -1) +
                (if (rtRunning) " · live ${rtInt}s" else "") +
                "\ntime " + (if (::log.isInitialized && log.synced()) "phone" else "watch")
    }

    private fun refreshState() {
        if (!::ble.isInitialized) return
        val connected = ble.subscribedLinks().isNotEmpty()
        PhoneStore.setConnected(connected)
        if (connected) {
            clearPhoneLeft("reconnected")
            linkWasConnected = true
        } else {
            if (linkWasConnected) startPhoneLeftWatch()
            linkWasConnected = false
        }
        if (ble.links.isNotEmpty()) {
            val sub = ble.subscribedLinks().size
            ui(if (sub > 0) "connected" else "connecting", null)
        } else if (ble.isAdvertising()) {
            ui("advertising", null)
        }
    }

    /**
     * The Gadgetbridge link dropped while the watch was worn: watch the step counter for [PhoneLeftAlert]'s
     * window. Off by setting, not worn, or no step counter leaves nothing to arm.
     */
    private fun startPhoneLeftWatch() {
        val enabled = PhoneLeftAlert.enabled(secure(PhoneLeftAlert.SETTING_KEY))
        if (!enabled) {
            Log.i(TAG, "PHONE_LEFT off (setting)")
            return
        }
        val worn = if (::sleep.isInitialized) sleep.wornNow() else true
        if (!worn) {
            Log.i(TAG, "PHONE_LEFT not armed (watch not worn)")
            return
        }
        val total = if (::sensors.isInitialized) sensors.stepTotal() else -1L
        if (total < 0) {
            Log.i(TAG, "PHONE_LEFT not armed (no step counter)")
            return
        }
        phoneLeftPending = true
        phoneLeftFired = false
        phoneLeftAt = log.now()
        phoneLeftStepBase = total
        phoneLeftWorn = worn
        phoneLeftEnabled = enabled
        Log.i(TAG, "PHONE_LEFT armed: " + PhoneLeftAlert.MIN_STEPS + " steps in "
                + PhoneLeftAlert.WINDOW_MS / 60_000 + " min")
    }

    /** Step-counter observation: fire once if the user has walked far enough while the link stayed down. */
    private fun maybePhoneLeft(total: Long) {
        if (!phoneLeftPending || phoneLeftFired) return
        val elapsed = log.now() - phoneLeftAt
        if (elapsed < 0 || elapsed > PhoneLeftAlert.WINDOW_MS) {
            phoneLeftPending = false
            return
        }
        val steps = if (total < 0 || phoneLeftStepBase < 0) 0 else Math.max(0L, total - phoneLeftStepBase)
        val connected = ::ble.isInitialized && ble.subscribedLinks().isNotEmpty()
        // The setting is read once the step threshold is reached, not on every step.
        val enabled = if (steps >= PhoneLeftAlert.MIN_STEPS) {
            PhoneLeftAlert.enabled(secure(PhoneLeftAlert.SETTING_KEY))
        } else {
            phoneLeftEnabled
        }
        if (!PhoneLeftAlert.shouldAlert(
                connected,
                phoneLeftWorn,
                Math.min(steps, Int.MAX_VALUE.toLong()).toInt(),
                elapsed,
                phoneLeftFired,
                enabled,
            )
        ) return
        phoneLeftPending = false
        phoneLeftFired = true
        val n = Notification.Builder(this, CH_PHONE_LEFT)
            .setSmallIcon(R.drawable.circa_ic_notifications)
            .setContentTitle("Phone left behind?")
            .setContentText("Lost connection to your phone")
            .setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .build()
        nm.notify(TAG_PHONE_LEFT, 1, n)
        Log.i(TAG, "PHONE_LEFT alert after " + elapsed / 1000 + " s, " + steps + " steps")
        if (theaterModeOn()) {
            Log.i(TAG, "PHONE_LEFT buzz skipped (theater mode)")
            return
        }
        vib.vibrate(VibrationEffect.createWaveform(PhoneLeftAlert.VIBRATION, -1), notificationVibration)
    }

    /** A reconnect ends the disconnection: disarm the watch and clear its notification. */
    private fun clearPhoneLeft(why: String) {
        if (phoneLeftPending || phoneLeftFired) Log.i(TAG, "PHONE_LEFT cleared ($why)")
        phoneLeftPending = false
        phoneLeftFired = false
        phoneLeftStepBase = -1L
        phoneLeftEnabled = false
        nm.cancel(TAG_PHONE_LEFT, 1)
    }

    // ---- BleServer.Listener ----
    override fun onServerState(state: String) {
        if ("advertising" == state) refreshState()
        else ui(state, null)
    }

    override fun onLinkUp(l: BleServer.Link) {
        refreshState()
    }

    override fun onSubscribed(l: BleServer.Link) {
        refreshState()
        // Like a real Bangle (BA-boot:19-23): ~2 s after connect send ver + status, as ONE buffer padded to ATT_MTU-3
        // so GB's write size grows to the full MTU right away (spec §2.3).
        h.postDelayed({
            if (ble.links[l.addr()] !== l || !l.subscribed) return@postDelayed
            val ver = msg("ver")
            ver["fw"] = FW
            ver["hw"] = HW
            val v = JsonOut.encode(ver)
            val s = JsonOut.encode(statusMsg())
            val b = StringBuilder("\r\n").append(v).append("\r\n").append(s).append("\r\n")
            val target = minOf(l.payload(), 512)
            while (b.length + 2 <= target) b.append("\r\n")
            logOut(l, v)
            logOut(l, s)
            Log.i(TAG, "hello buffer " + b.length + " B (mtu " + l.mtu + ")")
            ble.sendBytes(l, BleServer.ascii(b.toString()))
            requestWeather(l)
        }, HELLO_DELAY_MS)
    }

    override fun onLinkDown(l: BleServer.Link) {
        if (ble.subscribedLinks().isEmpty()) {
            stopRealtime("disconnect")
            stopFind()
        }
        refreshState()
    }

    override fun onLine(l: BleServer.Link, line: String) {
        Log.i(TAG, "IN " + l.addr() + " " + line.length + " chars")   // never log payloads: they carry notification text
        val input = Proto.classify(line)
        when (input.kind) {
            Proto.KIND_EMPTY -> return
            Proto.KIND_TIME -> {
                val delta = log.sync(input.unixSec, input.tzHours)
                Log.i(TAG, "IN.time setTime=" + input.unixSec + " tz=" + input.tzHours + " correction=" + delta + " ms"
                        + " (watch system clock off by " + (log.now() - System.currentTimeMillis()) + " ms)")
                applyPhoneTimeZone()
                if (Math.abs(delta) > 60_000) {
                    log.lastClosedEnd = 0
                    nextHrSampleAt = 0
                    hrAlertSamples.clear()   // the stored sample times belong to the old clock domain
                    scheduleBucket()
                    scheduleHrSample()
                }
                ui(null, "setTime " + input.unixSec)
                return
            }
            Proto.KIND_RAW -> {
                Log.i(TAG, "IN.raw ignored (no JS interpreter)")
                return
            }
            Proto.KIND_BAD_GB -> {
                Log.i(TAG, "IN.bad GB() line: " + input.error)
                return
            }
            else -> {}
        }
        val m = input.msg ?: return
        val t = input.type()
        Log.i(TAG, "IN.parsed t=$t")
        ui(null, "in: $t")
        if (t == null) return
        when (t) {
            "is_gps_active" -> {
                val r = msg("gps_power")
                r["status"] = false
                send(l, r)
            }
            "notify", "notify-", "canned_responses_sync" -> onNotifyLine(t, m)
            "call" -> onCall(m)
            "find" -> if (Proto.bool(m, "n", false)) startFind() else stopFind()
            // Phone data for the Circa apps (PhoneStore -> PhoneDataProvider). Same parser as the DEBUG_GB_LINE receiver.
            "weather", "musicinfo", "musicstate", "calendar", "calendar-" -> PhoneStore.onMessage(m)
            // Navigation also buzzes the coming maneuver, which only the service can do (see onNav).
            "nav" -> onNav(m)
            "force_calendar_sync_start" -> {
                // GB asks which event ids the "watch" holds (sent on every setTime); answering with ours makes it
                // delete what we dropped and resend what we lack (BJS handleCalendarSync).
                val r = msg("force_calendar_sync")
                r["ids"] = ArrayList<Any?>(PhoneStore.calendarIds())
                send(l, r)
            }
            "act" -> onAct(m)
            "actfetch" -> onActFetch(l, Proto.num(m, "ts", 0))
            // Finished workouts from the Exercise app, as Bangle.js recorder tracks (circa/exercise-sync.md).
            "listRecs" -> onListRecs(m) { send(l, it) }
            "fetchRec" -> onFetchRec(m, { trackPacketOut(l, it) }) { ble.links[l.addr()] === l && l.subscribed }
            else -> Log.i(TAG, "IN.ignored t=$t")
        }
    }

    // ---- workout tracks (GB recorder-track protocol; TrackSync has the wire format) ----
    private val exercise by lazy { ExerciseSource(this) }

    /** Bumped by every fetchRec (including "stop"): a transfer still in flight sees the change and ends. */
    private var trackSeq = 0
    private var wakeTrackToken = 0

    private fun onListRecs(m: Map<String, Any?>, out: (Map<String, Any?>) -> Unit) {
        val since = TrackSync.idOf(m)
        val ids = exercise.idsAfter(since)
        Log.i(TAG, "LISTRECS since=$since -> " + ids.size + " tracks")
        out(TrackSync.listReply(ids))
    }

    /** Sends one track as actTrk packets, one every [TrackSync.PACKET_INTERVAL_MS], while [alive] holds. */
    private fun onFetchRec(m: Map<String, Any?>, out: (Map<String, Any?>) -> Unit, alive: () -> Boolean) {
        val seq = ++trackSeq
        val id = TrackSync.idOf(m)
        if (id == TrackSync.STOP_ID) {
            Log.i(TAG, "FETCHREC stop")
            wakeRelease(wakeTrackToken)
            wakeTrackToken = 0
            return
        }
        val csv = exercise.csv(id)
        val packets = TrackSync.packets(id, csv ?: "")
        Log.i(TAG, "FETCHREC id=$id last=" + TrackSync.lastOf(m) + " -> " + packets.size + " packets"
                + (if (csv == null) " (no such track)" else ""))
        wakeRelease(wakeTrackToken)
        wakeTrackToken = wakeAcquire("track", packets.size * TrackSync.PACKET_INTERVAL_MS + 2_000L)
        sendTrackPacket(seq, packets, 0, out, alive)
    }

    private fun sendTrackPacket(
        seq: Int, packets: List<Map<String, Any?>>, i: Int,
        out: (Map<String, Any?>) -> Unit, alive: () -> Boolean,
    ) {
        if (seq != trackSeq) return
        if (!alive()) { Log.i(TAG, "FETCHREC link gone at packet $i"); return }
        out(packets[i])
        if (i + 1 < packets.size) {
            h.postDelayed({ sendTrackPacket(seq, packets, i + 1, out, alive) }, TrackSync.PACKET_INTERVAL_MS)
        } else {
            wakeRelease(wakeTrackToken)
            wakeTrackToken = 0
        }
    }

    /** Like [send], but logs a summary: the CSV holds GPS positions and must not land in logcat. */
    private fun trackPacketOut(l: BleServer.Link, m: Map<String, Any?>) {
        Log.i(TAG, "OUT " + l.addr() + " " + trackSummary(m))
        ble.sendBytes(l, BleServer.ascii("\r\n" + JsonOut.encode(m) + "\r\n"))
    }

    /** DEBUG_GB_LINE entry for listRecs / fetchRec (no GB link involved): replies are logged as "OUT.debug ...". */
    private fun debugTrackLine(m: Map<String, Any?>) {
        val out: (Map<String, Any?>) -> Unit = { Log.i(TAG, "OUT.debug " + trackSummary(it)) }
        when (m["t"]) {
            "listRecs" -> onListRecs(m) { Log.i(TAG, "OUT.debug " + JsonOut.encode(it)) }
            "fetchRec" -> onFetchRec(m, out) { true }
        }
    }

    /**
     * DEBUG_GB_LINE sleep_replay: run a synthetic night ([SleepReplay] spec, or "night") through a fresh
     * [SleepTracker] with the live constants and log the `act` lines it would send as "OUT.debug ...". Nothing is
     * stored or sent to GB, and the live tracker is not touched. The spec's HH:MM is the most recent such local time.
     */
    private fun debugSleepReplay(spec: String) {
        val text = if (spec.trim() == "night") SleepReplay.NIGHT else spec
        val now = log.now()
        val tz = java.util.TimeZone.getDefault()
        val recs = try {
            SleepReplay.parse(text) { minute ->
                val local = now + tz.getOffset(now)
                val dayStart = local - Math.floorMod(local, 86_400_000L)
                var t = dayStart + minute * 60_000L - tz.getOffset(now)
                if (t > now) t -= 86_400_000L
                t
            }
        } catch (e: Exception) {
            Log.i(TAG, "sleep_replay: bad spec ($e)")
            return
        }
        val t = SleepTracker { ms ->
            val local = ms + tz.getOffset(ms)
            (Math.floorMod(local, 86_400_000L) / 60_000L).toInt()
        }
        val resting = SleepModel.restingHr(recs.map { it.hr }.toIntArray())
        val labels = java.util.TreeMap<Long, String>()
        var maxHeld = 0
        val emit: (Labelled) -> Unit = { x ->
            x.kind?.let { if (SleepModel.isSleep(it)) labels[x.record.ts] = it }
            Log.i(TAG, "OUT.debug " + JsonOut.encode(actRecord(x.record, x.kind)))
        }
        for (r in recs) {
            t.offer(r, resting).forEach(emit)
            maxHeld = Math.max(maxHeld, t.heldCount())
        }
        t.flush().forEach(emit)
        val s = SleepModel.lastSession(labels)
        Log.i(TAG, "sleep_replay: " + recs.size + " buckets, resting " + resting + " bpm, max held " + maxHeld
                + ", " + labels.values.count { it == SleepModel.LIGHT } + " sleep / "
                + labels.values.count { it == SleepModel.AWAKE } + " awake buckets"
                + (if (s != null) ", last session " + s.startMs + ".." + s.endMs + " asleep " + s.asleepMin + " min" else ""))
    }

    // ---- phone data (weather request, provider commands) ----
    /** Asks GB for the weather with the v2 forecast (what a Bangle's weather app does); repeats hourly while linked. */
    private fun requestWeather(l: BleServer.Link) {
        if (ble.links[l.addr()] !== l || !l.subscribed) return
        val r = msg("weather")
        r["v"] = 2
        r["f"] = true
        send(l, r)
        h.postDelayed({ requestWeather(l) }, WEATHER_REFRESH_MS)
    }

    /** Runs on the handler thread; false when no GB link is subscribed. */
    private fun sendToSubscribed(m: Map<String, Any?>, quiet: Boolean = false): Boolean {
        if (!::ble.isInitialized) return false
        val ls = ble.subscribedLinks()
        for (l in ls) send(l, m, quiet)
        return ls.isNotEmpty()
    }

    // ---- sending ----
    private fun logOut(l: BleServer.Link, json: String) {
        Log.i(TAG, "OUT " + l.addr() + " " + json)
        uiLast = "out: " + json.substring(0, minOf(json.length, 40))
    }

    /** One line, framed like Bangle's gbSend: "\r\n" + json + "\r\n" (spec §2.6: the trailing \r is mandatory). */
    private fun send(l: BleServer.Link, m: Map<String, Any?>, quiet: Boolean = false) {
        val j = JsonOut.encode(m)
        // quiet: a reply's text must not land in logcat; log its summary (length only) instead.
        logOut(l, if (quiet) NotifActions.summary(m) else j)
        ble.sendBytes(l, BleServer.ascii("\r\n" + j + "\r\n"))
    }

    private fun sendAll(m: Map<String, Any?>) {
        val ls = ble.subscribedLinks()
        if (ls.isEmpty()) Log.i(TAG, "OUT dropped (not connected): " + JsonOut.encode(m))
        for (l in ls) send(l, m)
    }

    // ---- (a) battery ----
    private fun statusMsg(): LinkedHashMap<String, Any?> {
        val s = msg("status")
        s["bat"] = Math.max(0, batLevel)
        s["chg"] = if (batChg == 1) 1 else 0
        return s
    }

    private val batteryRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val pct = if (level < 0 || scale <= 0) -1 else Math.round(level * 100f / scale)
            val chg = if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) 1 else 0
            if (::sleep.isInitialized && chg != batChg) sleep.setCharging(chg == 1)
            if (pct != batLevel || chg != batChg) {
                val first = batLevel < 0
                batLevel = pct
                batChg = chg
                Log.i(TAG, "battery $pct% chg=$chg")
                ui(null, null)
                if (!first && ::ble.isInitialized) sendAll(statusMsg())
            }
        }
    }

    // ---- (c) live HR while the screen is on ----
    private val screenRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            updateLiveHr(if (i.action == Intent.ACTION_SCREEN_ON) "screen on" else "screen off")
        }
    }

    /** Power-off: get the last step counter onto disk before the reboot resets it. */
    private val shutdownRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            HealthStore.flushStepState()
        }
    }

    /**
     * Screen interactivity changed, or the service just started. Hold the HR sensor open for live values while the
     * screen is on and theater mode is off (reason "screen" — no wakelock: an interactive display keeps the AP
     * awake, and the sensor is unregistered on screen-off). The same transition speeds the health provider's
     * observer notifications up to 3 s while interactive, back to 30 s when idle.
     */
    private fun updateLiveHr(why: String) {
        if (!::sensors.isInitialized) return
        val interactive = power.isInteractive
        val theater = theaterModeOn()
        liveHr.setTheaterMode(theater)
        val want = liveHr.setScreenOn(interactive)
        HealthStore.setInteractive(interactive)
        sensors.wantHr(REASON_SCREEN, want)
        Log.i(TAG, "live HR " + (if (want) "on" else "off")
                + " ($why: interactive=$interactive theater=$theater)")
    }

    /** Wear's theater-mode setting; not in the public SDK, so the key is spelled out. Absent/unreadable = off. */
    private fun theaterModeOn(): Boolean = try {
        Settings.Global.getInt(contentResolver, SETTING_THEATER_MODE_ON, 0) == 1
    } catch (e: Exception) {
        false
    }

    // ---- (b) notifications, calls, find ----
    private fun svcPi(action: String, id: Long): PendingIntent {
        val i = Intent(this, WatchLinkService::class.java).setAction(action).putExtra("id", id)
        val kind = if (ACTION_NOTIF_OPEN == action) 0 else if (ACTION_NOTIF_DISMISS == action) 1
        else if (ACTION_CALL_ACCEPT == action) 2 else 3
        val req = ((id and 0x0fffffffL) * 4 + kind).toInt()
        return PendingIntent.getService(this, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /**
     * 48 dp large icon: a circle in the app's deterministic [NotifIcon.color] with its first letter in white, so
     * the shade and heads-up card identify the app at a glance. Null `src` still gets the fallback color and '?'.
     */
    private fun avatar(src: String?): Bitmap {
        val size = Math.round(48 * resources.displayMetrics.density)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val circle = Paint(Paint.ANTI_ALIAS_FLAG)
        circle.color = NotifIcon.color(src)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, circle)
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        text.color = 0xFFFFFFFF.toInt()
        text.textSize = size * 0.6f
        text.textAlign = Paint.Align.CENTER
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val fm = text.fontMetrics
        canvas.drawText(NotifIcon.letter(src).toString(), size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, text)
        return bmp
    }

    /** `notify`, `notify-` and `canned_responses_sync`, from GB or the DEBUG_GB_LINE hook. Service thread. */
    private fun onNotifyLine(t: String, m: Map<String, Any?>) {
        when (t) {
            "notify" -> showNotification(m)
            "notify-" -> {
                val id = Proto.num(m, "id", 0)
                nm.cancel(TAG_GB, id.toInt())
                gbHandles.onDelete(id)
                lastNotify.remove(id)
                Log.i(TAG, "NOTIFY removed id=$id")
            }
            "canned_responses_sync" -> {
                val list = CannedReplies.parse(m)
                getSharedPreferences(PREFS_NOTIF, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CANNED, CannedReplies.encode(list)).apply()
                Log.i(TAG, "canned replies synced: " + list.size + (if (list.isEmpty()) " (defaults offered)" else ""))
            }
        }
    }

    private fun cannedReplies(): List<String> = CannedReplies.effective(
        CannedReplies.decode(getSharedPreferences(PREFS_NOTIF, Context.MODE_PRIVATE).getString(KEY_CANNED, null)))

    /**
     * A reply or action tapped on the watch, to GB. Not connected: the card is reposted silently with a "Not sent"
     * line and keeps its actions, so it can be tried again. The reply text is logged only as its length (set
     * `log.tag.WatchLink` to DEBUG to see the whole line).
     */
    private fun deliverNotifAction(id: Long, m: Map<String, Any?>) {
        val ok = sendToSubscribed(m, quiet = true)
        Log.i(TAG, "user action on watch notification id=$id -> " + NotifActions.summary(m)
                + (if (ok) "" else " dropped (not connected)"))
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "OUT.full " + JsonOut.encode(m))
        if (!ok) lastNotify[id]?.let { postGbNotification(it, alert = false, status = "Not sent: phone not connected") }
    }

    private fun showNotification(m: Map<String, Any?>) {
        val spec = NotifActions.parse(m)
        val id = spec.id
        val lost = gbHandles.onNotify(id, spec.reply, spec.actions.isNotEmpty())
        lastNotify.remove(id)
        lastNotify[id] = m
        val (head, text) = notifText(m)
        // Alert only when this post is new content outside the rate-limit window; the shade always gets the update.
        val alert = notifyPolicy.decide(id, head, text, SystemClock.elapsedRealtime())
        postGbNotification(m, alert, null)
        Log.i(TAG, "NOTIFY posted id=$id alert=$alert reply=" + spec.reply + " actions=" + spec.actions.size
                + (if (spec.sms) " sms" else ""))
        ui(null, "notify: " + (head ?: ""))
        // GB evicted these ids' reply or action handles: repost them silently without what no longer works. Later,
        // not now: NotificationManagerService sheds posts beyond ~5/s per app, and evictions come with bursts.
        if (lost.isEmpty()) return
        staleIds.addAll(lost)
        h.removeCallbacks(repostStale)
        h.postDelayed(repostStale, STALE_REPOST_DELAY_MS)
    }

    /** Ids whose GB handles were evicted, waiting for [repostStale]. Service thread only. */
    private val staleIds = LinkedHashSet<Long>()

    private val repostStale: Runnable = Runnable {
        val active = nm.activeNotifications.filter { it.tag == TAG_GB }.map { it.id.toLong() }.toSet()
        val ids = ArrayList(staleIds)
        staleIds.clear()
        for ((n, old) in ids.withIndex()) {
            if (n >= STALE_REPOSTS_PER_RUN) {   // stay under the post rate limit; the rest go in the next run
                staleIds.addAll(ids.subList(n, ids.size))
                h.postDelayed(repostStale, STALE_REPOST_DELAY_MS)
                break
            }
            val om = lastNotify[old] ?: continue
            if (old.toInt().toLong() !in active) continue
            postGbNotification(om, alert = false, status = null)
            Log.i(TAG, "NOTIFY id=$old reposted: GB dropped its reply/action handles")
        }
    }

    private fun notifText(m: Map<String, Any?>): Pair<String?, String> {
        val src = Proto.str(m, "src")
        val title = Proto.str(m, "title")
        val subject = Proto.str(m, "subject")
        val body = Proto.str(m, "body")
        val sender = Proto.str(m, "sender")
        val head = if (title != null && title.isNotEmpty()) title
        else if (sender != null && sender.isNotEmpty()) sender else src
        val text = StringBuilder()
        if (subject != null && subject.isNotEmpty()) text.append(subject).append('\n')
        if (body != null) text.append(body)
        return head to text.toString()
    }

    /**
     * Posts (or reposts) one mirrored notification. Its actions: "Reply" first when GB flagged one (a RemoteInput
     * with the canned replies as choices), then GB's simple actions in GB's order; only those whose GB handles are
     * still alive ([gbHandles]). [status] is a line shown above the text ("Not sent: ...").
     */
    private fun postGbNotification(m: Map<String, Any?>, alert: Boolean, status: String?) {
        val spec = NotifActions.parse(m)
        val id = spec.id
        val src = Proto.str(m, "src")
        val (head, body) = notifText(m)
        val text = if (status != null) status + "\n" + body else body
        val b = Notification.Builder(this, CH_NOTIFY)
            .setSmallIcon(R.drawable.circa_ic_notifications)
            .setLargeIcon(avatar(src))
            .setContentTitle(head ?: "Notification")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(!alert)
            .setContentIntent(svcPi(ACTION_NOTIF_OPEN, id))
            .setDeleteIntent(svcPi(ACTION_NOTIF_DISMISS, id))
        if (spec.reply && gbHandles.hasReply(id)) {
            val ri = RemoteInput.Builder(KEY_REPLY)
                .setLabel("Reply")
                .setChoices(cannedReplies().toTypedArray<CharSequence>())
                .setAllowFreeFormInput(true)
                .build()
            b.addAction(Notification.Action.Builder(null, "Reply", actionPi(ACTION_NOTIF_REPLY, id, -1))
                .addRemoteInput(ri)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .setAllowGeneratedReplies(false)
                .build())
        }
        if (gbHandles.hasActions(id)) {
            for ((index, title) in NotifActions.shownActions(spec)) {
                b.addAction(Notification.Action.Builder(null, title, actionPi(ACTION_NOTIF_INVOKE, id, index)).build())
            }
        }
        // Show the phone app's own name (substName) instead of WatchLink's package label. "SMS Message" is the
        // phone's SMS app under a name users don't recognise; see NotifIcon.appName.
        NotifIcon.appName(src)?.let { app ->
            b.addExtras(Bundle().apply { putString(EXTRA_SUBSTITUTE_APP_NAME, app) })
        }
        if (!alert) b.setGroup(GROUP_KEY_SILENT).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        nm.notify(TAG_GB, id.toInt(), b.build())
    }

    /**
     * One PendingIntent per (notification, action): the data URI keeps them apart (request codes stay those of
     * [svcPi]). The reply's is mutable, as RemoteInput fills its results into it; the component is explicit.
     */
    private fun actionPi(action: String, id: Long, index: Int): PendingIntent {
        val i = Intent(this, WatchLinkService::class.java).setAction(action)
            .setData(Uri.parse("watchlink://notif/$id/$index"))
            .putExtra("id", id)
            .putExtra("index", index)
        val mut = if (ACTION_NOTIF_REPLY == action) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, 0, i, mut or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun onCall(m: Map<String, Any?>) {
        val cmd = Proto.str(m, "cmd")
        if ("incoming" == cmd) {
            val name = Proto.str(m, "name")
            val number = Proto.str(m, "number")
            val who = if (name != null && name.isNotEmpty()) name else number ?: "Unknown"
            val n = Notification.Builder(this, CH_CALL)
                .setSmallIcon(R.drawable.circa_ic_call)
                .setContentTitle("Incoming call")
                .setContentText(who + (if (name != null && number != null) " ($number)" else ""))
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Reject", svcPi(ACTION_CALL_REJECT, 1)).build())
                .addAction(Notification.Action.Builder(null, "Accept", svcPi(ACTION_CALL_ACCEPT, 1)).build())
                .build()
            nm.notify(TAG_CALL, 1, n)
            Log.i(TAG, "CALL incoming shown")
        } else {
            nm.cancel(TAG_CALL, 1)
            Log.i(TAG, "CALL $cmd -> call notification cleared")
        }
    }

    private fun startFind() {
        findUntil = SystemClock.elapsedRealtime() + FIND_MAX_MS
        if (finding) return
        finding = true
        Log.i(TAG, "FIND start")
        ui(null, "find: buzzing")
        buzz()
    }

    private fun buzz() {
        if (!finding) return
        if (SystemClock.elapsedRealtime() > findUntil) { stopFind(); return }
        wakeRelease(wakeFindToken)                       // drop the previous buzz's hold; this one covers the next 1 s
        wakeFindToken = wakeAcquire("find", FIND_BUZZ_MS)
        vib.vibrate(
            VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE),
            VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_ALARM).build()
        )
        Log.i(TAG, "FIND buzz")
        h.postDelayed({ buzz() }, 1000)
    }

    private fun stopFind() {
        if (!finding) return
        finding = false
        vib.cancel()
        wakeRelease(wakeFindToken)
        wakeFindToken = 0
        Log.i(TAG, "FIND stop")
    }

    /**
     * One `nav` message (Google Maps through Gadgetbridge): store the state the provider serves, then buzz for the
     * maneuver the route is on. The decision is pure ([NavAlert]); the vibration is here, and theater mode mutes it
     * the way it mutes the notification channel's (no wakeup, the buzz is shorter than the notification pattern).
     */
    private fun onNav(m: Map<String, Any?>) {
        PhoneStore.onMessage(m)
        val nav = PhoneStore.nav()
        if (nav == null) {
            navAlert.onEnd()
            Log.i(TAG, "NAV route ended (blank message)")
            return
        }
        val kind = navAlert.onNav(nav.instruction, nav.action, nav.distanceM)
        if (kind == NavAlert.Kind.NONE) return
        if (theaterModeOn()) {
            Log.i(TAG, "NAV $kind skipped (theater mode)")
            return
        }
        when (kind) {
            NavAlert.Kind.TURN -> vib.vibrate(
                VibrationEffect.createWaveform(
                    longArrayOf(0, NavAlert.TURN_ON_MS, NavAlert.TURN_GAP_MS, NavAlert.TURN_ON_MS), -1
                ),
                notificationVibration,
            )
            else -> vib.vibrate(
                VibrationEffect.createOneShot(NavAlert.FINISH_MS, VibrationEffect.DEFAULT_AMPLITUDE),
                notificationVibration,
            )
        }
        Log.i(TAG, "NAV $kind buzz distance=" + nav.distanceM + "m action=" + (nav.action ?: "-"))
    }

    // ---- (c) realtime HR/steps ----
    private fun onAct(m: Map<String, Any?>) {
        val hrm = Proto.bool(m, "hrm", false)
        val stp = Proto.bool(m, "stp", false)
        val iv = Math.max(1L, Math.min(3600L, Proto.num(m, "int", 10))).toInt()
        Log.i(TAG, "REALTIME request hrm=$hrm stp=$stp int=$iv")
        if (!hrm && !stp) {
            stopRealtime("request")
            return
        }
        rtHrm = hrm
        rtStp = stp
        sensors.wantHr("realtime", hrm)
        val restart = !rtRunning || iv != rtInt
        rtInt = iv
        if (!rtRunning) rtStepBase = sensors.stepTotal()
        rtRunning = true
        if (restart) {
            val seq = ++rtSeq
            h.postDelayed({ rtTick(seq) }, rtInt * 1000L)
        }
        ui(null, null)
    }

    private fun rtTick(seq: Int) {
        if (!rtRunning || seq != rtSeq) return
        // The hold covers this tick's work only, not the interval: rtInt can be up to 3600 s and the old code held
        // rtInt + 10 s, i.e. pinned the CPU between ticks. A Handler delay is not a wakeup, so with no hold at all a
        // tick fires whenever the CPU next wakes (the active HR sensor and the BLE link usually keep it ticking, but
        // that is HAL behaviour we don't control); a 2 s hold covers the send and degrades gracefully to best-effort
        // timing instead of pinning the CPU. No per-tick exact alarm: that would wake the AP more often than the
        // samples are worth (spec §4.2 tolerates realtime jitter).
        wakeRelease(wakeRtToken)
        wakeRtToken = wakeAcquire("realtime", RT_TICK_HOLD_MS)
        val total = sensors.stepTotal()
        val steps = if (rtStepBase < 0 || total < 0) 0 else Math.max(0L, total - rtStepBase).toInt()
        if (total >= 0) rtStepBase = total
        val hr = sensors.latestHr(Math.max(15_000L, 3000L * rtInt))
        val m = msg("act")
        m["hrm"] = hr
        m["stp"] = steps
        m["rt"] = 1
        sendAll(m)
        ui(null, null)
        h.postDelayed({ rtTick(seq) }, rtInt * 1000L)
    }

    private fun stopRealtime(why: String) {
        if (!rtRunning && (!::sensors.isInitialized || !sensors.hrOn())) {
            if (::sensors.isInitialized) sensors.wantHr("realtime", false)
            wakeRelease(wakeRtToken)
            wakeRtToken = 0
            return
        }
        rtRunning = false
        rtSeq++
        if (::sensors.isInitialized) sensors.wantHr("realtime", false)
        wakeRelease(wakeRtToken)
        wakeRtToken = 0
        Log.i(TAG, "REALTIME stopped ($why)")
        ui(null, null)
    }

    // ---- wakelock: token bookkeeping ----
    // The lock is created with setReferenceCounted(false): acquire()/release() do not nest, and a timed acquire()
    // replaces the timeout of the previous one. With one shared lock that let a 3 s find buzz cut a 60 s HR window
    // short, and a 60 s window extend a buzz. So every holder gets a token here; the platform lock is held exactly
    // while at least one token is alive, and its timeout is re-armed to the longest remaining holder purely as a
    // backstop in case a release callback never runs (the lock dies with the process in any case).
    private fun wakeAcquire(reason: String, ms: Long): Int {
        val token = ++wakeTokenSeq
        wakeHolds[token] = WakeHold(reason, SystemClock.elapsedRealtime() + ms)
        h.postDelayed({ wakeRelease(token) }, ms)
        syncWake()
        return token
    }

    private fun wakeRelease(token: Int) {
        if (token == 0) return
        if (wakeHolds.remove(token) == null) return
        syncWake()
    }

    /** Hold while any token lives; re-arm the backstop to the longest remaining one. */
    private fun syncWake() {
        val now = SystemClock.elapsedRealtime()
        var left = 0L
        var longest = ""
        for (w in wakeHolds.values) {
            if (w.until - now > left) {
                left = w.until - now
                longest = w.reason
            }
        }
        if (wakeHolds.isEmpty()) {
            if (wake.isHeld) {
                wake.release()
                Log.i(TAG, "wake: released")
            }
            return
        }
        val wasHeld = wake.isHeld
        wake.acquire(left + WAKE_SLACK_MS)   // non-refcounted: refreshes the backstop, never shorter than the longest
        if (!wasHeld) Log.i(TAG, "wake: held " + (left + WAKE_SLACK_MS) + " ms, " + wakeHolds.size
                + " holder(s), longest " + longest)
    }

    // ---- (c) 5-minute HR samples + 10-minute activity push + (d) storage ----
    /**
     * Open one HR acquisition: at most [HR_WINDOW_MAX_MS], ended early by [HrWindow] at the first fresh usable
     * reading or after the NO_CONTACT grace. Called by the 5-minute sample alarm, at service start, and — for the
     * bucket grid points it shares — from [runScheduledWork] too. The bucket mean is accumulated per reading (see
     * the sensor sink), so ending early loses nothing GB stores. [batched] is only for the per-acquisition log.
     *
     * On the wake-up HR variant ([Sensors.hrWakeUp]) nothing holds the CPU: the hub wakes it with the reading, and
     * an exact wake-up alarm at the cap ends a window that never gets one. Without that variant the `"hr-window"`
     * wakelock is held for the window as before (about 6 s per reading). Skipped while charging or off the wrist.
     */
    private fun startHrWindow(why: String, batched: Boolean = false) {
        endHrWindow("restart")   // invariant: at most one open window / wakelock token
        val skip = HrSampleSchedule.skipReason(batChg == 1, if (::sleep.isInitialized) sleep.wornNow() else true)
        if (skip != null) {
            Log.i(TAG, "HR acq ($why) outcome=skipped($skip)" + (if (batched) " bucket-batched" else ""))
            return
        }
        val start = SystemClock.elapsedRealtime()
        hrWindow = HrWindow(start, HR_WINDOW_MAX_MS)
        hrBatched = batched
        sensors.resetHrStats()
        sensors.wantHr(REASON_HR_WINDOW, true)
        // The platform timeout is only a backstop: the window (and this lock) ends at the reading or at the cap.
        // Nothing here or in the wake path waits on BLE, so the lock is never held across a radio transfer.
        if (!sensors.hrWakeUp()) wakeHrToken = wakeAcquire("hr-window", HR_WINDOW_MAX_MS)
        h.postDelayed(hrWindowCap, HR_WINDOW_MAX_MS)
        armHrCap(start + HR_WINDOW_MAX_MS)
    }

    /** Wake-up alarm at the window's cap: a Handler delay does not run while the CPU sleeps. Cancelled at the end. */
    private fun armHrCap(atElapsed: Long) {
        val am = getSystemService(AlarmManager::class.java)
        var pi = hrCapPi
        if (pi == null) {
            pi = PendingIntent.getService(
                this, 97, Intent(this, WatchLinkService::class.java).setAction(ACTION_HR_CAP),
                PendingIntent.FLAG_IMMUTABLE
            )
            hrCapPi = pi
        }
        if (am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, pi)
        else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, atElapsed, pi)
    }

    /**
     * End the HR acquisition (reading, no-contact, or cap): sensor off, wakelock and cap alarm released, at most
     * once per window. Only a fresh reading is stored; any other outcome leaves the slot empty.
     */
    private fun endHrWindow(why: String) {
        val w = hrWindow ?: return
        hrWindow = null
        h.removeCallbacks(hrWindowCap)
        h.removeCallbacks(hrWindowNoContact)
        hrCapPi?.let { getSystemService(AlarmManager::class.java).cancel(it) }
        val variant = sensors.variant()
        val stale = sensors.hrDropped() + w.earlySamples()
        val staleAge = sensors.hrDroppedOldestMs()
        sensors.wantHr(REASON_HR_WINDOW, false)
        wakeRelease(wakeHrToken)
        wakeHrToken = 0
        wakeRelease(wakeHrGraceToken)
        wakeHrGraceToken = 0
        val bpm = w.lastBpm()
        // One line per acquisition: the variant, whether a fresh reading came, and how many replayed/older events
        // were dropped (with the oldest one's age), so the timestamp clock can be checked on the watch.
        Log.i(TAG, "HR acq variant=" + variant
                + " outcome=" + (if (bpm > 0) "fresh" else "no-fresh") + "(" + why + ")"
                + " samples=" + w.validSamples() + " stale=" + stale + " staleAge=" + staleAge + "ms"
                + " held=" + w.holdMs(SystemClock.elapsedRealtime()) + "ms"
                + (if (bpm > 0) " bpm=$bpm" else "")
                + (if (hrBatched) " bucket-batched" else ""))
        hrBatched = false
        if (bpm > 0) {
            val at = log.now()
            val total = sensors.stepTotal()
            HealthStore.onRestingSample(at, bpm, if (total < 0) -1 else log.openSteps(total))
            onHrAlertSample(at, bpm)
            // The 5-minute sample (HR + steps so far today) goes to the exercise app's walk/run detection.
            val steps = HealthStore.snapshot().stepsToday()
            if (steps != null) ExerciseLink.send(this, HealthStore.nowMs(), bpm, steps)
        }
    }

    /**
     * The two newest scheduled samples decide a [HeartAlerts] alert. The buckets are the closed ones covering the
     * samples plus the open bucket's steps so far; the workout check is the Exercise app's live state.
     */
    private fun onHrAlertSample(at: Long, bpm: Int) {
        hrAlertSamples.add(HeartAlerts.Sample(at, bpm))
        while (hrAlertSamples.size > MAX_ALERT_SAMPLES) hrAlertSamples.removeAt(0)
        val high = HeartAlerts.high(secure(HeartAlerts.SETTING_HIGH))
        val low = HeartAlerts.low(secure(HeartAlerts.SETTING_LOW))
        val alert = HeartAlerts.decide(
            hrAlertSamples,
            alertBuckets(at),
            if (::sleep.isInitialized) sleep.wornNow() else true,
            exercise.activeKind() != null,
            high,
            low,
            lastHighAlertMs,
            lastLowAlertMs,
            at,
        ) ?: return
        // Inactivity cannot be established without a step-counter value; a low alert does not need one.
        if (alert.kind == HeartAlerts.Kind.HIGH && sensors.stepTotal() < 0) return
        if (alert.kind == HeartAlerts.Kind.HIGH) {
            lastHighAlertMs = at
            alertPrefs.edit().putLong(KEY_LAST_HIGH, at).apply()
        } else {
            lastLowAlertMs = at
            alertPrefs.edit().putLong(KEY_LAST_LOW, at).apply()
        }
        showHeartAlert(alert)
    }

    private fun alertBuckets(now: Long): List<HeartAlerts.StepBucket> {
        val out = ArrayList<HeartAlerts.StepBucket>()
        for (r in log.since(now - 2 * Buckets.BUCKET_MS)) out.add(HeartAlerts.StepBucket(r.ts, r.steps))
        if (::sensors.isInitialized) {
            val total = sensors.stepTotal()
            if (total >= 0) out.add(HeartAlerts.StepBucket(Buckets.nextBoundary(now), log.openSteps(total)))
        }
        return out
    }

    private fun showHeartAlert(alert: HeartAlerts.Alert) {
        val high = alert.kind == HeartAlerts.Kind.HIGH
        val n = Notification.Builder(this, CH_HR_ALERTS)
            .setSmallIcon(R.drawable.circa_ic_heart)
            .setContentTitle(if (high) "High heart rate" else "Low heart rate")
            .setContentText(
                if (high) "${alert.bpm} bpm while resting for 10 min" else "${alert.bpm} bpm for 10 min",
            )
            .setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .build()
        nm.notify(TAG_HR_ALERT, 1, n)
        Log.i(TAG, "HR alert " + alert.kind + " bpm=" + alert.bpm)
        if (theaterModeOn()) {
            Log.i(TAG, "HR alert buzz skipped (theater mode)")
            return
        }
        vib.vibrate(VibrationEffect.createWaveform(HeartAlerts.VIBRATION, -1), notificationVibration)
    }

    private fun secure(key: String): String? = try {
        Settings.Secure.getString(contentResolver, key)
    } catch (e: Exception) {
        null
    }

    private fun scheduleBucket() {
        val am = getSystemService(AlarmManager::class.java)
        val now = log.now()
        // max(): the alarm can fire a few hundred ms before the boundary on the phone-synced clock
        nextBucketEnd = Buckets.nextBoundary(Math.max(now, log.lastClosedEnd))
        val at = SystemClock.elapsedRealtime() + (nextBucketEnd - now) + ALARM_ARM_SLACK_MS
        var pi = bucketPi
        if (pi == null) {
            pi = PendingIntent.getService(
                this, 99, Intent(this, WatchLinkService::class.java).setAction(ACTION_BUCKET),
                PendingIntent.FLAG_IMMUTABLE
            )
            bucketPi = pi
        }
        val exact = am.canScheduleExactAlarms()
        if (exact) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        Log.i(TAG, "bucket alarm for end=$nextBucketEnd in " + (nextBucketEnd - now) / 1000 + " s (exact=$exact)")
    }

    private fun onBucketAlarm() = runScheduledWork("bucket")

    /**
     * One scheduled wake on the HR-sample / bucket grid. Both alarms land here; whichever fires first does all the
     * work that is due, so at a shared grid point the bucket close and its Gadgetbridge push run under the HR
     * window's single wakelock instead of the bucket alarm's bare handler post (see [SampleWake]). [sendAll] only
     * queues notifications — the BLE pump is asynchronous — so nothing here waits on the radio and the wake is
     * never held across a BLE transfer.
     */
    private fun runScheduledWork(why: String) {
        // The HR window no longer holds a wakelock on the wake-up sensor, so this wake's own work (bucket close,
        // queueing its push, re-arming) runs under a short token of its own (a few ms in practice).
        val token = wakeAcquire("grid", GRID_WAKE_MAX_MS)
        try {
            runScheduledWorkHeld(why)
        } finally {
            wakeRelease(token)
        }
    }

    private fun runScheduledWorkHeld(why: String) {
        val now = log.now()
        val plan = SampleWake.plan(now, log.lastClosedEnd, nextBucketEnd, nextHrSampleAt)
        if (!plan.anythingDue()) {
            Log.i(TAG, "wake alarm early/duplicate ($why now=$now bucket=$nextBucketEnd sample=$nextHrSampleAt),"
                    + " rescheduling")
            scheduleBucket()
            scheduleHrSample()
            return
        }
        // The HR window is opened first: its wakelock then covers the bucket close and push of the same wake.
        if (plan.sampleDue) startHrWindow(why, plan.batched())
        if (plan.bucketEndMs > SampleWake.NO_BUCKET) {
            ensureHealth(why + " alarm")
            val end = plan.bucketEndMs
            // Sleep tracking first collects the accelerometer batch (bounded wait, own wakelock with a hard timeout).
            sleep.beforeClose { closeBucket(end) }
        }
        scheduleBucket()
        scheduleHrSample()
    }

    /**
     * Close the bucket ending at [end] and push what is final (spec §4.3) — under the caller's wake when there is one.
     * Sleep tracking may hold the bucket back until its label is known and later release several at once
     * (see [SleepTracking]); with tracking off every bucket goes out at once, unlabelled, as before.
     */
    private fun closeBucket(end: Long) {
        val endElapsed = SystemClock.elapsedRealtime() - (log.now() - end)
        val r = log.closeBucket(end, sensors.stepTotal(), sleep.measure(endElapsed))
        Log.d(TAG, "BUCKET closed ts=" + r.ts + " steps=" + r.steps + " hr=" + r.hr + " (n=" + r.hrCount + ")"
                + (if (r.measured()) " still=" + r.still + " restless=" + r.restless + " worn=" + r.worn else "")
                + (if (log.synced()) "" else " [pending: time not synced]"))
        if (!log.synced()) return
        // During a workout the sample carries GB's activity kind (RUNNING, WALKING, ...; GB >= 0.83 labels the
        // minutes with it). Backfill (actfetch) can't know past workouts and stays unlabelled.
        val linked = ble.subscribedLinks().isNotEmpty()
        val out = sleep.onBucket(r, if (linked) exercise.activeKind() else null)
        if (sleep.heldCount() > 0 || out.size != 1) {
            Log.d(TAG, "sleep: released " + out.size + " (" + out.joinToString(" ") { (it.kind ?: "-") } + "), held "
                    + sleep.heldCount())
        }
        if (linked) {
            sendBacklog()
            for (x in out) sendAll(actRecord(x.record, x.kind))    // spec §4.3 push, like BA-boot:32-36
            sendAll(statusMsg())     // plus status at least every 10 min (spec §4.1)
        } else {
            sleep.markUndelivered(out)
        }
    }

    /** Re-send buckets released while no GB link was up (GB's own actfetch cursor has already passed them). */
    private fun sendBacklog() {
        val from = sleep.undeliveredSince()
        if (from <= 0L) return
        val held = sleep.heldFrom()
        val recs = log.since(from).filter { held == 0L || it.ts < held }
        for (r in recs) sendAll(actRecord(r, sleep.label(r.ts)))
        sleep.clearUndelivered()
        Log.i(TAG, "sleep: sent backlog of " + recs.size + " buckets since " + from)
    }

    /**
     * Arm the next HR sample on the 5-minute grid with the same exact-alarm mechanism as the bucket (falling back
     * to inexact when the platform refuses exact alarms). [HrSampleSchedule.dueAt] keeps a pending sample that is
     * still in the future, so a clock jump that fires this alarm early does not skip the sample.
     */
    private fun scheduleHrSample() {
        val am = getSystemService(AlarmManager::class.java)
        val now = log.now()
        nextHrSampleAt = hrSchedule.dueAt(now, nextHrSampleAt)
        val at = SystemClock.elapsedRealtime() + (nextHrSampleAt - now) + ALARM_ARM_SLACK_MS
        var pi = hrSamplePi
        if (pi == null) {
            pi = PendingIntent.getService(
                this, 98, Intent(this, WatchLinkService::class.java).setAction(ACTION_HR_SAMPLE),
                PendingIntent.FLAG_IMMUTABLE
            )
            hrSamplePi = pi
        }
        val exact = am.canScheduleExactAlarms()
        if (exact) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        Log.i(TAG, "HR sample alarm for " + nextHrSampleAt + " in " + (nextHrSampleAt - now) / 1000 + " s (exact=$exact)")
    }

    private fun onHrSampleAlarm() = runScheduledWork("sample")

    private fun onActFetch(l: BleServer.Link, since: Long) {
        // Sleep tracking: start no later than the oldest bucket released while GB was away (GB's cursor has passed
        // it), and leave out buckets still held back (they are sent once their label is final).
        val und = sleep.undeliveredSince()
        val from = if (und > 0L && since > 0L && und < since) und else since
        val held = sleep.heldFrom()
        val recs = log.since(from).filter { held == 0L || it.ts < held }
        val st = msg("actfetch")
        st["state"] = "start"
        send(l, st)
        for (r in recs) send(l, actRecord(r, sleep.label(r.ts)))
        sleep.clearUndelivered()
        val end = msg("actfetch")
        end["state"] = "end"
        end["count"] = recs.size
        send(l, end)
        Log.i(TAG, "ACTFETCH since=$since from=$from sent " + recs.size + " records"
                + (if (held > 0L) " (" + sleep.heldCount() + " held for sleep labels)" else "")
                + (if (log.pendingCount() > 0) " (" + log.pendingCount() + " unsynced buckets held back)" else ""))
    }

    companion object {
        const val TAG = "WatchLink"
        const val FW = "watchlink-0.1"
        const val HW = "PixelWatch2"   // never "2": that turns on GB's screenshot feature (spec §4.1)

        const val ACTION_START = "org.circa.watchlink.START"
        const val ACTION_STOP = "org.circa.watchlink.STOP"
        const val ACTION_BUCKET = "org.circa.watchlink.BUCKET"
        const val ACTION_SMART_TICK = "org.circa.watchlink.SMART_TICK"
        const val ACTION_HR_SAMPLE = "org.circa.watchlink.HR_SAMPLE"
        const val ACTION_HR_CAP = "org.circa.watchlink.HR_CAP"
        const val ACTION_NOTIF_OPEN = "org.circa.watchlink.NOTIF_OPEN"
        const val ACTION_NOTIF_DISMISS = "org.circa.watchlink.NOTIF_DISMISS"
        const val ACTION_CALL_ACCEPT = "org.circa.watchlink.CALL_ACCEPT"
        const val ACTION_CALL_REJECT = "org.circa.watchlink.CALL_REJECT"
        const val ACTION_NOTIF_REPLY = "org.circa.watchlink.NOTIF_REPLY"
        const val ACTION_NOTIF_INVOKE = "org.circa.watchlink.NOTIF_INVOKE"

        /** RemoteInput result key of the "Reply" action. */
        const val KEY_REPLY = "reply"
        const val PREFS_NOTIF = "notif"
        const val KEY_CANNED = "canned_replies"
        const val STALE_REPOST_DELAY_MS = 1500L
        const val STALE_REPOSTS_PER_RUN = 3

        /** Sent by MainActivity on resume: while it is in the foreground, try to add the health FGS type if missing. */
        const val ACTION_ENSURE_HEALTH = "org.circa.watchlink.ENSURE_HEALTH"
        const val EXTRA_ORIGIN = "origin"

        // ---- "user wants it running" flag: set by the Start/Stop button, read by BootReceiver and sticky restarts ----
        const val PREFS_CONTROL = "control"
        const val KEY_WANT = "want_running"

        @JvmStatic
        fun wantRunning(c: Context): Boolean =
            c.getSharedPreferences(PREFS_CONTROL, Context.MODE_PRIVATE).getBoolean(KEY_WANT, false)

        @JvmStatic
        fun setWantRunning(c: Context, want: Boolean) {
            c.getSharedPreferences(PREFS_CONTROL, Context.MODE_PRIVATE).edit().putBoolean(KEY_WANT, want).commit()
            Log.i(TAG, "want_running=$want")
        }

        // CH_NOTIFY is the v2 channel: the old "phone_notifications" channel was IMPORTANCE_HIGH, which pulses the
        // display on every mirrored phone notification (70 of 84 screen-ons in the battery run). A channel's importance
        // can't be changed after it is created, so v2 is IMPORTANCE_DEFAULT (no heads-up => no screen wake) with a short
        // vibration and the legacy channel is deleted on startup.
        const val CH_SERVICE = "service"
        const val CH_NOTIFY = "phone_notifications_v2"
        const val CH_CALL = "phone_calls"
        const val CH_HR_ALERTS = "heart_rate_alerts"
        const val CH_PHONE_LEFT = "phone_left_behind"
        const val CH_NOTIFY_LEGACY = "phone_notifications"

        /**
         * Group key that mutes one post. The framework's Notification.Builder has no public setSilent (only
         * NotificationCompat does, and this app has no androidx), but NotificationCompat.setSilent is just this: a child
         * of the `"silent"` group with GROUP_ALERT_SUMMARY, which NotificationManagerService drops in
         * shouldMuteNotificationLocked without hiding the update from the shade.
         */
        const val GROUP_KEY_SILENT = "silent"
        const val FGS_ID = 1
        const val TAG_GB = "gb"
        const val TAG_CALL = "call"
        const val TAG_HR_ALERT = "hr_alert"
        const val TAG_PHONE_LEFT = "phone_left"

        /** The last-fired times of the heart-rate alerts (WatchLink's clock), so the cooldown survives a restart. */
        const val PREFS_ALERTS = "alerts"
        const val KEY_LAST_HIGH = "last_high_ms"
        const val KEY_LAST_LOW = "last_low_ms"

        /** The two newest samples decide an alert; a few more are kept for the "consecutive" check after a miss. */
        const val MAX_ALERT_SAMPLES = 6
        const val HELLO_DELAY_MS = 2000L
        const val WEATHER_REFRESH_MS = 60L * 60 * 1000

        @Volatile
        private var instance: WatchLinkService? = null

        /** Smart Wake request from Clock ([SmartWakeReceiver]); false when the service is not running. */
        @JvmStatic
        fun smartWake(deadlineWallMs: Long, callback: PendingIntent?): Boolean {
            val s = instance ?: return false
            if (!s::h.isInitialized) return false
            s.h.post {
                if (!s::sleep.isInitialized) return@post
                if (callback == null) s.sleep.smartCancel() else s.sleep.smartRequest(deadlineWallMs, callback)
            }
            return true
        }

        /** DEBUG_GB_LINE: run a listRecs / fetchRec on the service thread; false when the service is not running. */
        @JvmStatic
        fun debugTrack(m: Map<String, Any?>): Boolean {
            val s = instance ?: return false
            if (!s::h.isInitialized) return false
            s.h.post { s.debugTrackLine(m) }
            return true
        }

        /** DEBUG_GB_LINE sleep_replay: replay a synthetic night on the service thread; false when not running. */
        @JvmStatic
        fun debugSleepReplay(spec: String): Boolean {
            val s = instance ?: return false
            if (!s::h.isInitialized) return false
            s.h.post { s.debugSleepReplay(spec) }
            return true
        }

        /**
         * DEBUG_GB_LINE nav line: store the state and run the alert on the service thread (the vibration only
         * exists there); false when not running, so the receiver falls back to storing the line itself.
         */
        @JvmStatic
        fun debugNav(m: Map<String, Any?>): Boolean {
            val s = instance ?: return false
            if (!s::h.isInitialized) return false
            s.h.post { s.onNav(m) }
            return true
        }

        /** DEBUG_GB_LINE notify / notify- / canned_responses_sync / call on the service thread; false when not running. */
        @JvmStatic
        fun debugNotify(t: String, m: Map<String, Any?>): Boolean {
            val s = instance ?: return false
            if (!s::h.isInitialized) return false
            s.h.post { if (t == "call") s.onCall(m) else s.onNotifyLine(t, m) }
            return true
        }

        /** "actTrk log=<id> cnt=<n> lines=erase|<chars>|none" (the end packet has no lines key). */
        @JvmStatic
        fun trackSummary(m: Map<String, Any?>): String {
            if (m["t"] != "actTrk") return JsonOut.encode(m)
            val lines = m["lines"]
            val l = when {
                !m.containsKey("lines") -> "none"
                lines == "erase" -> "erase"
                else -> (lines as? String)?.length?.toString() + "ch/" + (lines as? String)?.count { it == '\n' } + "rows"
            }
            return "actTrk log=" + m["log"] + " cnt=" + m["cnt"] + " lines=" + l
        }

        /** For PhoneDataProvider.call (binder thread): send one line to the subscribed GB link; false = not connected. */
        @JvmStatic
        fun sendToPhone(m: Map<String, Any?>): Boolean {
            val s = instance ?: return false
            if (!s::h.isInitialized) return false
            val ok = java.util.concurrent.atomic.AtomicBoolean(false)
            val done = java.util.concurrent.CountDownLatch(1)
            s.h.post { try { ok.set(s.sendToSubscribed(m)) } finally { done.countDown() } }
            done.await(2, java.util.concurrent.TimeUnit.SECONDS)
            return ok.get()
        }

        /**
         * Hard cap of one HR acquisition (was 20 s, then 12 s; a real PPG reading takes about 6.2 s on the watch).
         * The window normally ends at the first usable reading (see [HrWindow]); this bounds the case where the
         * sensor has nothing to give, which is recorded as "no reading" (GB `hrm` = 0).
         */
        const val HR_WINDOW_MAX_MS = 10_000L

        /** Backstop of the short wakelock around one scheduled grid wake ([runScheduledWork]). */
        const val GRID_WAKE_MAX_MS = 2_000L

        /** Sensors.wantHr reason: the window opened by the 5-minute sample schedule (feeds the open GB bucket too). */
        const val REASON_HR_WINDOW = "hr-window"

        /** Sensors.wantHr reason: live HR held while the screen is interactive (no wakelock). */
        const val REASON_SCREEN = "screen"

        /** Wear's theater-mode setting (Settings.Global); not in the public SDK, so the key is spelled out. */
        const val SETTING_THEATER_MODE_ON = "theater_mode_on"

        /**
         * Notification.EXTRA_SUBSTITUTE_APP_NAME: the name the shade shows instead of the posting package's label.
         * @SystemApi, gated by SUBSTITUTE_NOTIFICATION_APP_NAME, and absent from the public android.jar, so the
         * key is spelled out (see AndroidManifest.xml for the declaration).
         */
        const val EXTRA_SUBSTITUTE_APP_NAME = "android.substName"

        /** Slack added to every elapsed-time alarm: the phone-synced clock can sit a few hundred ms off the grid. */
        const val ALARM_ARM_SLACK_MS = 200L

        /** Wakelock held around one realtime tick — only this tick's work, never the whole rtInt interval. */
        const val RT_TICK_HOLD_MS = 2_000L

        /** Wakelock held per find buzz (500 ms vibration + one 1 s re-post). */
        const val FIND_BUZZ_MS = 3_000L
        const val FIND_MAX_MS = 60_000L

        /** Slack on the single platform timeout that backs the token bookkeeping. */
        const val WAKE_SLACK_MS = 2_000L

        // ---- state shown by MainActivity (written on the handler thread, read on the UI thread) ----
        @Volatile
        var running = false

        @Volatile
        var uiState = "stopped"

        @Volatile
        var uiName = ""

        @Volatile
        var uiLast = ""

        @Volatile
        var uiDetail = ""

        private fun msg(t: String): LinkedHashMap<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            m["t"] = t
            return m
        }

        /** One `act` sample; [kind] is GB's ActivityKind name (sleep or a workout), null = unlabelled. */
        private fun actRecord(r: Buckets.Record, kind: String? = null): LinkedHashMap<String, Any?> {
            val m = msg("act")
            m["ts"] = r.ts
            m["stp"] = r.steps
            m["hrm"] = r.hr
            if (kind != null) m["act"] = kind
            return m
        }
    }
}
