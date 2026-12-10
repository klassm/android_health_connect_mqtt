package li.klass.walkingpad2hc.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import android.util.Log
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import li.klass.walkingpad2hc.MainActivity
import li.klass.walkingpad2hc.R
import li.klass.walkingpad2hc.settings.AppSettings
import li.klass.walkingpad2hc.settings.LastSeen
import li.klass.walkingpad2hc.settings.LastWritten
import li.klass.walkingpad2hc.settings.PendingRecord
import li.klass.walkingpad2hc.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class StepSyncService : LifecycleService() {

    private val settingsRepository by lazy { SettingsRepository(applicationContext) }

    private val writer by lazy { HealthConnectWriter(applicationContext) }
    private val calculator = StepDeltaCalculator()
    private val gate = NetworkGate(
        hasLocationPermission = {
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        },
        isLocationEnabled = { locationServicesEnabled() },
    )

    @Volatile
    private lateinit var settings: AppSettings
    @Volatile
    private var mqttClient: Mqtt3AsyncClient? = null
    @Volatile
    private var lastKnownSsid: String? = null
    @Volatile
    private var destroyed = false
    private var pendingRecord: DeltaResult.Record? = null
    // A retained message is the broker's stored snapshot (replayed on every
    // subscribe), NOT proof of what Health Connect already holds. After any
    // retained message the calculator's baseline may be stale-low (e.g.
    // stepsTotal: 0 replayed after a treadmill reboot), so the next live
    // delta (counter − baseline) would re-post already-written steps as one
    // record — slow enough to pass the rate guard. Route it through the
    // catch-up reconciliation instead, which caps coverage at
    // max(lastWritten marker, own Health Connect records).
    private var reconcileAfterRetainedSnapshot = false
    private var connectivityManager: ConnectivityManager? = null
    @Volatile
    private var lastPersistedSeenSteps: Long? = null
    private var persistedLastSeen: LastSeen? = null
    private val initOnce = AtomicBoolean(false)
    private val retryScheduled = AtomicBoolean(false)
    private var lastGateEvalMillis = 0L
    private val messages = Channel<Pair<String, Boolean>>(64, BufferOverflow.DROP_OLDEST)
    private val connectDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "mqtt-connect") }.asCoroutineDispatcher()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (destroyed) return
            wifiNetwork = network
            lifecycleScope.launch(connectDispatcher) {
                evaluateGate()
                delay(3000)
                evaluateGate()
            }
        }

        override fun onLost(network: Network) {
            if (destroyed) return
            if (wifiNetwork == network) wifiNetwork = null
            lastKnownSsid = null
            lifecycleScope.launch(connectDispatcher) { evaluateGate() }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (destroyed) return
            wifiNetwork = network
            lifecycleScope.launch(connectDispatcher) { evaluateGate() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundInternal()
        Log.i(TAG, "onStartCommand action=${intent?.action} destroyed=$destroyed mqtt=${mqttClient != null}")
        lifecycleScope.launch(connectDispatcher) {
            if (initOnce.compareAndSet(false, true)) {
                settings = try {
                    settingsRepository.settings.first()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    SyncStatusHolder.setError("Settings load failed: ${e.message}")
                    AppSettings()
                }
                val loadedPending = settingsRepository.loadPending()?.let {
                    DeltaResult.Record(it.startTime, it.endTime, it.count, it.endSteps)
                }
                if (loadedPending != null && pendingCovered(loadedPending)) {
                    Log.i(TAG, "pending record already covered by lastWritten — dropping (endSteps=${loadedPending.endSteps})")
                    settingsRepository.savePending(null)
                } else {
                    pendingRecord = loadedPending
                }
                val lastSeen = settingsRepository.loadLastSeen()
                lastPersistedSeenSteps = lastSeen?.steps
                persistedLastSeen = lastSeen
                if (lastSeen != null) {
                    SyncStatusHolder.update { status ->
                        if (status.mqttSteps == null) status.copy(
                            mqttSteps = lastSeen.steps,
                            lastMessageAt = lastSeen.at,
                        ) else status
                    }
                }
                connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                connectivityManager?.registerNetworkCallback(
                    NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                    networkCallback,
                )

                startMessageConsumer()
            }
            if (!destroyed) {
                if (mqttClient != null) {
                    // Re-start while already running (e.g. app reopened):
                    // do not demote a live connection to "waiting for network".
                    SyncStatusHolder.setPhase(SyncPhase.CONNECTED)
                } else {
                    SyncStatusHolder.setPhase(SyncPhase.WAITING_FOR_NETWORK)
                    evaluateGate()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        connectivityManager?.let { unbindProcessNetwork(it) }
        connectivityManager?.unregisterNetworkCallback(networkCallback)
        disconnectMqtt()
        (connectDispatcher.executor as java.util.concurrent.ExecutorService).shutdown()
        SyncStatusHolder.update { it.copy(phase = SyncPhase.OFF, phaseDetail = null) }
    }

    override fun onTimeout(startId: Int) {
        handleTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout()
    }

    private fun handleTimeout() {
        Log.w(TAG, "foreground service time limit reached")
        destroyed = true
        connectivityManager?.let { unbindProcessNetwork(it) }
        disconnectMqtt()
        connectDispatcher.executor.let { it as java.util.concurrent.ExecutorService }.shutdown()
        SyncStatusHolder.setPhase(SyncPhase.DISCONNECTED, "sync stopped by Android (foreground time limit)")
        SyncStatusHolder.setError("Android stopped the sync after its foreground time budget — press Start to resume")
        stopSelf()
        // NEVER call super.onDestroy() here: it desynchronizes the
        // LifecycleService registry (DESTROYED → CREATED crash when the
        // system delivers further lifecycle events to this instance).
        // stopSelf() lets the framework drive onDestroy normally.
    }

    private fun locationServicesEnabled(): Boolean = try {
        val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
        lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
    } catch (_: Exception) {
        false
    }

    private fun localIpv4(): String? = try {
        java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }

    private fun evaluateGate() {
        if (destroyed) return
        val cm = connectivityManager ?: return
        val evalNow = System.currentTimeMillis()
        if (evalNow - lastGateEvalMillis < 1_500) return
        lastGateEvalMillis = evalNow
        val (isWifi, ssid) = currentWifiState(cm)
        val reason = gate.reason(isWifi, ssid, settings.ssid)
        Log.i(TAG, "gate: isWifi=$isWifi ssid=$ssid configured=${settings.ssid} reason=$reason mqtt=${mqttClient != null}")
        if (reason != null) {
            if (mqttClient != null) {
                // SSID reads are unreliable while the screen is off or the app
                // is backgrounded; a live MQTT connection is itself proof that
                // we are on the right network. Keep it and let the connection
                // state (not the gate) decide when it is gone.
                Log.i(TAG, "gate blocked but connection established — keeping MQTT")
                return
            }
            SyncStatusHolder.setPhase(SyncPhase.WAITING_FOR_NETWORK, reason)
            unbindProcessNetwork(cm)
            return
        }
        if (mqttClient == null) {
            bindToWifiNetwork(cm)
            connectMqtt()
        } else {
            // Gate passed with a live connection — make sure the status
            // reflects it (evaluateGate can run after a service re-start).
            SyncStatusHolder.setPhase(SyncPhase.CONNECTED)
        }
    }

    @Volatile
    private var wifiNetwork: Network? = null

    private fun bindToWifiNetwork(cm: ConnectivityManager) {
        val network = wifiNetwork ?: return
        val bound = try {
            cm.bindProcessToNetwork(network)
        } catch (e: Exception) {
            Log.w(TAG, "bindProcessToNetwork failed", e)
            false
        }
        Log.i(TAG, "process bound to wifi network=$network bound=$bound localIp=${localIpv4()}")
    }

    private fun unbindProcessNetwork(cm: ConnectivityManager) {
        try {
            cm.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
    }

    private fun probeTcp() {
        Thread({
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(settings.host, settings.port), 5000)
                    Log.i(TAG, "probe: raw TCP OK to ${settings.host}:${settings.port} localAddr=${socket.localAddress}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "probe: raw TCP FAILED to ${settings.host}:${settings.port}: ${e.javaClass.simpleName} ${e.message}")
            }
        }, "tcp-probe").start()
    }

    private fun currentWifiState(cm: ConnectivityManager): Pair<Boolean, String?> {
        val (isWifi, ssid) = WifiSsidScanner.currentWifiState(applicationContext)
        if (ssid != null) lastKnownSsid = ssid
        return isWifi to (ssid ?: lastKnownSsid)
    }

    private fun connectMqtt() {
        if (destroyed || mqttClient != null) return
        val validationError = settings.validationError()
        if (validationError != null) {
            SyncStatusHolder.setPhase(SyncPhase.DISCONNECTED)
            SyncStatusHolder.setError("Cannot connect: $validationError")
            return
        }
        Log.i(TAG, "connecting to ${settings.host}:${settings.port} tls=${settings.tls} localIp=${localIpv4()}")
        probeTcp()
        SyncStatusHolder.setPhase(SyncPhase.CONNECTING)
        var built: Mqtt3AsyncClient? = null
        try {
            built = MqttClient.builder()
                .useMqttVersion3()
                .identifier("walkingpad2hc-${UUID.randomUUID()}")
                .serverHost(settings.host)
                .serverPort(settings.port)
                .apply { if (settings.tls) sslWithDefaultConfig() }
                .addConnectedListener { _ ->
                    val self = built
                    if (self == null || mqttClient !== self) return@addConnectedListener
                    Log.i(TAG, "CONNACK received — subscribing to ${settings.topic}")
                    SyncStatusHolder.setPhase(SyncPhase.CONNECTED)
                    SyncStatusHolder.setError(null)
                    self.subscribeWith()
                        .topicFilter(settings.topic)
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .callback { publish ->
                            onMessage(
                                String(publish.payloadAsBytes, Charsets.UTF_8),
                                publish.isRetain,
                            )
                        }
                        .send()
                        .whenComplete { _, ex ->
                            if (ex != null) {
                                Log.w(TAG, "subscribe failed", ex)
                                SyncStatusHolder.setPhase(SyncPhase.DISCONNECTED)
                                SyncStatusHolder.setError("Subscribe failed for topic '${settings.topic}' — ${ex.message}")
                            }
                        }
                }
                .addDisconnectedListener { context ->
                    val cause = context.cause
                    val self = built
                    Log.w(TAG, "disconnected: ${cause?.let { it.javaClass.simpleName } ?: "client"} ${cause?.message ?: ""}")
                    if (self == null || mqttClient !== self) return@addDisconnectedListener
                    mqttClient = null
                    SyncStatusHolder.setPhase(SyncPhase.DISCONNECTED)
                    SyncStatusHolder.setError("Broker disconnected — ${cause?.let { c -> SyncErrors.classify(c) } ?: "connection lost"}")
                    scheduleRetry()
                }
                .buildAsync()
            mqttClient = built

            val connect = built.connectWith()
            if (settings.username.isNotBlank()) {
                connect.simpleAuth()
                    .username(settings.username)
                    .password(settings.password.toByteArray())
                    .applySimpleAuth()
            }
            connect.send().whenComplete { _, ex ->
                connectDispatcher.executor.execute {
                    if (ex != null) {
                        Log.w(TAG, "connect failed: ${ex.javaClass.simpleName}: ${ex.message}", ex)
                        if (mqttClient === built) {
                            built.disconnect()
                            mqttClient = null
                            SyncStatusHolder.setPhase(SyncPhase.DISCONNECTED)
                            SyncStatusHolder.setError("Connect failed: ${SyncErrors.classify(ex)}")
                            scheduleRetry()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "connect threw: ${e.javaClass.simpleName}: ${e.message}", e)
            built?.disconnect()
            if (mqttClient === built) mqttClient = null
            SyncStatusHolder.setPhase(SyncPhase.DISCONNECTED)
            SyncStatusHolder.setError("Connect failed: ${SyncErrors.classify(e)}")
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (retryScheduled.compareAndSet(false, true)) {
            Log.i(TAG, "retry scheduled in 30s")
            lifecycleScope.launch(connectDispatcher) {
                delay(30_000)
                retryScheduled.set(false)
                Log.i(TAG, "retry firing — re-evaluating gate")
                evaluateGate()
            }
        }
    }

    private fun disconnectMqtt() {
        mqttClient?.disconnect()?.whenComplete { _, _ -> }
        mqttClient = null
    }

    private fun startMessageConsumer() {
        lifecycleScope.launch(Dispatchers.Default) {
            for (payload in messages) {
                try {
                    handlePayload(payload.first, payload.second)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "payload handling failed", e)
                    SyncStatusHolder.setError("Processing failed: ${e.message}")
                }
            }
        }
    }

    private fun onMessage(payload: String, retained: Boolean) {
        messages.trySend(payload to retained)
    }

    private suspend fun handlePayload(payload: String, retained: Boolean) {
        val steps = StepMessageParser.parse(payload, settings.stepsKey)
        if (steps == null) {
            SyncStatusHolder.setError("Unparseable message: ${payload.take(200)}")
            return
        }
        Log.d(TAG, "msg: steps=$steps retained=$retained payload=${payload.take(120)}")
        val now = System.currentTimeMillis()
        SyncStatusHolder.update {
            if (it.lastMessageAt == null || now - it.lastMessageAt >= 5_000 || it.mqttSteps != steps)
                it.copy(lastMessageAt = now, mqttSteps = steps)
            else it
        }
        if (lastPersistedSeenSteps != steps) {
            lastPersistedSeenSteps = steps
            settingsRepository.saveLastSeen(steps, now)
        }
        if (retained) reconcileAfterRetainedSnapshot = true
        val previousCounter = calculator.currentLastSteps()
        when (val result = calculator.onMessage(steps, now)) {
            is DeltaResult.Record -> {
                if (reconcileAfterRetainedSnapshot) {
                    reconcileAfterRetainedSnapshot = false
                    Log.i(
                        TAG,
                        "delta after retained snapshot — routing through reconciliation " +
                            "(counter=$steps, raw delta=+${result.count})"
                    )
                    // The calculator already sits at the snapshot position;
                    // reconciliation decides how much of the delta is
                    // genuinely new.
                    handleBaseline(steps, now)
                } else if (DeltaRatePolicy.isImplausible(result.count, result.endTime - result.startTime)) {
                    Log.w(
                        TAG,
                        "delta implausible: ${result.count} steps in ${(result.endTime - result.startTime) / 1000} s — " +
                            "treating as baseline (counter jump, e.g. treadmill reboot)"
                    )
                    // The calculator already sits at the new counter position;
                    // reconciliation decides how much of it is genuinely new.
                    handleBaseline(steps, now)
                } else if (tryWrite(result)) {
                    saveLastWrittenIfNewer(result.endSteps, result.endTime)
                    setPending(null)
                    SyncStatusHolder.setError(null)
                } else {
                    calculator.revert(result)
                    setPending(result)
                    SyncStatusHolder.setError(RETRY_MESSAGE)
                }
            }
            DeltaResult.BaselineSet -> handleBaseline(steps, now, reset = isCounterReset(previousCounter, steps))
            DeltaResult.Skipped -> {
                val retry = pendingRecord ?: return
                if (pendingCovered(retry)) {
                    Log.i(TAG, "pending record already covered by lastWritten — dropping (endSteps=${retry.endSteps})")
                    setPending(null)
                    return
                }
                if (DeltaRatePolicy.isImplausible(retry.count, retry.endTime - retry.startTime)) {
                    Log.w(TAG, "pending record implausible (${retry.count} steps in ${retry.endTime - retry.startTime} ms) — dropping")
                    setPending(null)
                    return
                }
                if (tryWrite(retry)) {
                    if (calculator.currentLastSteps() == retry.endSteps - retry.count) {
                        calculator.commit(retry)
                    }
                    saveLastWrittenIfNewer(retry.endSteps, retry.endTime)
                    setPending(null)
                    SyncStatusHolder.setError(null)
                } else {
                    SyncStatusHolder.setError(RETRY_MESSAGE)
                }
            }
        }
    }

    /**
     * A counter decrease is the one unambiguous reset signal: mid-session it
     * is observed live against the in-memory position, after a restart
     * against the last persisted one.
     */
    private fun isCounterReset(previous: Long?, steps: Long): Boolean =
        if (previous != null) steps < previous
        else persistedLastSeen?.let { steps < it.steps } == true

    private suspend fun handleBaseline(steps: Long, now: Long, reset: Boolean = false) {
        var lastWritten = settingsRepository.loadLastWritten()
        var pendingWritten = true
        val pending = pendingRecord
        if (pending != null) {
            when {
                pendingCovered(pending) -> {
                    Log.i(TAG, "pending record already covered by lastWritten — dropping (endSteps=${pending.endSteps})")
                    setPending(null)
                }
                DeltaRatePolicy.isImplausible(pending.count, pending.endTime - pending.startTime) -> {
                    // Physically impossible gap = bogus counter value, never
                    // real walking. Drop it (under-count bias) — keeping it
                    // parked would retry the same doomed write forever.
                    Log.w(TAG, "pending record implausible (${pending.count} steps in ${pending.endTime - pending.startTime} ms) — dropping")
                    setPending(null)
                }
                tryWrite(pending) -> {
                    saveLastWrittenIfNewer(pending.endSteps, pending.endTime)
                    lastWritten = LastWritten(pending.endSteps, pending.endTime)
                    setPending(null)
                }
                else -> {
                    pendingWritten = false
                    SyncStatusHolder.setError(RETRY_MESSAGE)
                }
            }
        }
        if (reset) {
            Log.i(TAG, "counter decreased ($steps) — new counter epoch, coverage restarts at zero")
            settingsRepository.saveEpochStart(now)
            // The old marker is in dead-epoch units; keeping it would let it
            // swallow the new session's first steps.
            settingsRepository.saveLastWritten(0L, now)
            lastWritten = LastWritten(0L, now)
        }
        var catchUpWritten = true
        when (val decision = CatchUpPolicy.decide(
            CatchUpPolicy.Input(
                steps = steps,
                now = now,
                zone = ZoneId.systemDefault(),
                lastWritten = lastWritten,
                lastSeen = persistedLastSeen,
                own = writer.ownStepsSummary(now, settingsRepository.loadEpochStart()),
                resetDetected = reset,
            )
        )) {
            CatchUpPolicy.Decision.None -> {}
            CatchUpPolicy.Decision.Covered -> {
                Log.i(TAG, "baseline: HC already holds everything up to $steps own steps today — skipping write")
                saveLastWrittenIfNewer(steps, now)
            }
            is CatchUpPolicy.Decision.Defer -> {
                Log.w(TAG, "baseline: reconciliation unavailable — parking catch-up as pending (endSteps=$steps)")
                catchUpWritten = false
                if (pendingWritten && pendingRecord == null) {
                    setPending(DeltaResult.Record(decision.start, decision.end, decision.count, steps))
                }
                SyncStatusHolder.setError(RETRY_MESSAGE)
            }
            is CatchUpPolicy.Decision.Write -> {
                if (DeltaRatePolicy.isImplausible(decision.count, decision.end - decision.start)) {
                    // Physically impossible gap = bogus counter value (e.g. a
                    // doubled stepsTotal). Refuse the write and leave the
                    // marker untouched — the next real message reconciles
                    // cleanly against the last true state.
                    Log.w(TAG, "baseline catch-up gap implausible (${decision.count} steps in ${decision.end - decision.start} ms) — refusing write")
                } else {
                    Log.i(TAG, "baseline catch-up: writing ${decision.count} steps from ${decision.start}")
                    catchUpWritten = tryWrite(DeltaResult.Record(decision.start, decision.end, decision.count, steps))
                    if (catchUpWritten) {
                        saveLastWrittenIfNewer(steps, now)
                    } else if (pendingWritten && pendingRecord == null) {
                        setPending(DeltaResult.Record(decision.start, decision.end, decision.count, steps))
                    }
                }
            }
        }
        if (pendingWritten && catchUpWritten) SyncStatusHolder.setError(null)
    }

    private suspend fun tryWrite(record: DeltaResult.Record): Boolean =
        withTimeoutOrNull(30_000) { writer.writeSteps(record.startTime, record.endTime, record.count) } == true

    private suspend fun pendingCovered(retry: DeltaResult.Record): Boolean {
        val lastWritten = settingsRepository.loadLastWritten()
        if (SyncStatePolicy.isCoveredByLastWritten(lastWritten?.endSteps, retry.endSteps)) return true
        // The persisted marker can lag reality (process death between a
        // successful write and persisting the marker), so also treat the
        // retry as covered when Health Connect already holds that many own
        // steps within the current counter epoch.
        val own = writer.ownStepsSummary(System.currentTimeMillis(), settingsRepository.loadEpochStart())
        return own != null && (own.sinceTotal ?: own.total) >= retry.endSteps
    }

    private suspend fun saveLastWrittenIfNewer(endSteps: Long, endTime: Long) {
        val current = settingsRepository.loadLastWritten()
        if (SyncStatePolicy.shouldPersistLastWritten(
                current?.endSteps,
                current?.let { dayOf(it.endTime) },
                endSteps,
                dayOf(endTime),
            )
        ) {
            settingsRepository.saveLastWritten(endSteps, endTime)
        }
    }

    private fun dayOf(millis: Long): LocalDate =
        LocalDate.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())

    private suspend fun setPending(record: DeltaResult.Record?) {
        pendingRecord = record
        settingsRepository.savePending(
            record?.let { PendingRecord(it.startTime, it.endTime, it.count, it.endSteps) }
        )
    }

    private fun startForegroundInternal() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.sync_channel_name), NotificationManager.IMPORTANCE_LOW)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(getString(R.string.sync_notification_running)),
            foregroundServiceTypes(),
        )
    }

    /**
     * The `dataSync` foreground service type is limited to 6 hours per 24h on
     * Android 15+, after which the system stops the service. The `health`
     * type (Android 14+) has no such limit and fits this app exactly: a
     * Health Connect data exchange.
     *
     * The health type is only valid with a QUALIFYING permission (see
     * [hasQualifyingHealthPermission]) — checking the write permission
     * here crashed with SecurityException at startForeground. Without
     * qualification we fall back to `dataSync`, which is valid everywhere.
     */
    private fun foregroundServiceTypes(): Int {
        val useHealth = ForegroundServiceTypePolicy.shouldUseHealthType(
            Build.VERSION.SDK_INT, hasQualifyingHealthPermission()
        )
        return if (useHealth) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
    }

    /**
     * The system requires, for the `health` FGS type, ANY of these runtime
     * permissions to be granted (mirrors the framework's requirement list
     * exactly): ACTIVITY_RECOGNITION, HIGH_SAMPLING_RATE_SENSORS, or one of
     * the listed health READ permissions. WRITE_STEPS / READ_STEPS do not
     * qualify. The app requests ACTIVITY_RECOGNITION from MainActivity so
     * that the non-limited health type becomes available when granted.
     */
    private fun hasQualifyingHealthPermission(): Boolean =
        listOf(
            "android.permission.ACTIVITY_RECOGNITION",
            "android.permission.HIGH_SAMPLING_RATE_SENSORS",
            "android.permission.health.READ_HEART_RATE",
            "android.permission.health.READ_SKIN_TEMPERATURE",
            "android.permission.health.READ_OXYGEN_SATURATION",
            "android.permission.health.READ_BLOOD_PRESSURE",
            "android.permission.health.READ_HEART_RATE_VARIABILITY",
            "android.permission.health.READ_RESPIRATORY_RATE",
            "android.permission.health.READ_VO2_MAX",
        ).any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle("WalkingPad Sync")
            .setContentText(text)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .setOngoing(true)
            .setSilent(true)
            .build()

    companion object {
        const val ACTION_STOP = "li.klass.walkingpad2hc.action.STOP"
        private const val TAG = "MqttSync"
        private const val RETRY_MESSAGE = "Health Connect write failed — will retry with the next message"
        private const val CHANNEL_ID = "sync"
        private const val NOTIFICATION_ID = 1
    }
}
