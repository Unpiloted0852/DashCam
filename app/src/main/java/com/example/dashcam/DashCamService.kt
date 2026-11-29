package com.example.dashcam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.preference.PreferenceManager
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Owns the cameras, so recording keeps going with the screen off or the app in the background.
 * Runs as a foreground service while the UI is open (preview) or while recording.
 */
class DashCamService : Service(), CameraPipeline.Listener,
    SharedPreferences.OnSharedPreferenceChangeListener {

    inner class LocalBinder : Binder() { val service: DashCamService get() = this@DashCamService }

    private val binder = LocalBinder()
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var settings: DashSettings
    private var wakeLock: PowerManager.WakeLock? = null

    var mainCam: CameraPipeline? = null; private set
    var cabinCam: CameraPipeline? = null; private set
    private var cabinGaveUp = false
    private var concurrentSupported: Boolean? = null

    var recording = false; private set
    var stopping = false; private set
    var recordingStartElapsed = 0L; private set
    private var audio: AudioCapture? = null
    var audioActive = false; private set
    private var pendingRestart = false
    private var bound = false

    /** Short human-readable problem to show on screen, or null. */
    var warning: String? = null; private set
    var toast: String? = null

    private val listeners = mutableSetOf<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() = ui.post { listeners.toList().forEach { it() } }

    private class Preview(val surface: Surface, val w: Int, val h: Int)
    private var previewMain: Preview? = null
    private var previewCabin: Preview? = null

    var displayRotationDeg = 0
        set(v) {
            if (v == field) return
            field = v
            applyRotation(chosen = false)
        }

    /** The cameras' rotation: the one the main phone chose for this remote camera, or the screen's. */
    private val rotationDeg: Int get() = settings.forcedRotationDeg ?: displayRotationDeg

    /** [chosen]: the orientation was picked on the main phone, so it applies even mid-recording. */
    private fun applyRotation(chosen: Boolean) {
        val r = rotationDeg
        val cams = listOfNotNull(mainCam, cabinCam)
        if (cams.all { it.displayRotation == r }) return
        // A remote camera is stuck to a window: turning its screen off or on (or bumping it) must not
        // split the recording into new clips, so it keeps the shape it started with until it stops.
        if (!chosen && settings.isRemote && (recording || stopping)) return
        cams.forEach { it.displayRotation = r }
        if (recording) { ui.removeCallbacks(followRotation); ui.postDelayed(followRotation, 800) }
        if (chosen && liveVideo) restartLiveVideo()
    }

    /**
     * The phone was turned while recording. Portrait <-> landscape: both cameras finish their clip
     * and continue in a new clip pair in the new shape (same start time, so they still pair up).
     * A 180° flip just rotates the picture.
     */
    private val followRotation = Runnable {
        if (!recording) return@Runnable
        val cams = listOfNotNull(mainCam, cabinCam).filter { it.isRecording }
        worker.execute {
            val current = recClock ?: return@execute
            // A new clip pair shares one fresh start time so front and rear still pair up.
            // A remote camera stays on the main phone's timeline whatever happens.
            val newClock = if (!settings.isRemote && cams.any { it.needsNewClipForRotation() }) {
                EventLog.log("Rec", "phone rotated to $displayRotationDeg° — continuing in new clips")
                SegmentClock(TrueTime.nowMs(), settings.segmentMs).also { recClock = it }
            } else current
            for (cam in cams) {
                val old = cam.reorient(newClock) {
                    SegmentMuxer(this, tagOf(cam), recVolume, recWantAudio && audio != null, newClock,
                        ::onSegmentClosed).also { audio?.addMuxer(it) }   // new clip gets sound from the start
                }
                old?.let { audio?.removeMuxer(it) }
            }
            if (newClock !== current) sendState()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        settings = DashSettings(this)
        EventLog.init(this)
        createChannel()
        goForeground()
        PreferenceManager.getDefaultSharedPreferences(this).registerOnSharedPreferenceChangeListener(this)
        Telemetry.start(this)
        Altimeter.start(this)
        TrueTime.start()
        PlaceName.start(this) { settings.showPlace }
        Thread({ Storage.repairUnfinished(applicationContext) }, "repair").start()
        getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, thermalListener)
        Updater.beforeInstall = { done -> ui.post { stopForUpdate(done) } }
        getSystemService(CameraManager::class.java).registerAvailabilityCallback(availability, ui)
        startCameras()
        startLink()
        backupOverlay = BackupOverlay(this)
        ui.post(overlayTick)
    }

    // ------------------------------------------------------------------ Backup Cam over other apps

    private var backupOverlay: BackupOverlay? = null

    /** Main phone: float the Backup Cam button over other apps while a remote camera is ready and the car is slow. */
    private val overlayTick = object : Runnable {
        override fun run() {
            val kmh = Telemetry.speedMps()?.let { Telemetry.kph(it) }
            backupOverlay?.update(settings.backupButton && settings.backupOverlay && remoteCamReady &&
                (kmh == null || kmh <= settings.backupShowKmh))
            ui.postDelayed(this, 500)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { if (recording) userStop() else if (!bound) stopSelf() }
            ACTION_LOCK -> lockClip()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder { bound = true; userActive(); exitIdle(); return binder }
    override fun onRebind(intent: Intent?) { bound = true; userActive(); exitIdle() }
    override fun onUnbind(intent: Intent?): Boolean {
        bound = false
        previewMain = null; previewCabin = null
        if (!recording && !stopping) {
            // A remote camera keeps listening for the main phone (it can't be started from the background).
            if (settings.isRemote) enterIdle() else if (!downloadsBusy) stopSelf()
        }
        return true
    }

    override fun onDestroy() {
        PreferenceManager.getDefaultSharedPreferences(this).unregisterOnSharedPreferenceChangeListener(this)
        getSystemService(CameraManager::class.java).unregisterAvailabilityCallback(availability)
        getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener)
        Updater.beforeInstall = null
        ui.removeCallbacks(retry)
        ui.removeCallbacks(overlayTick)
        backupOverlay?.remove(); backupOverlay = null
        stopLive("app closed")
        dlExec.shutdownNow()
        stopLink()
        audio?.stop(); audio = null
        stopCameras()
        Telemetry.stop()
        Altimeter.stop()
        TrueTime.stop()
        PlaceName.stop()
        releaseWakeLock()
        worker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ cameras

    private fun startCameras() {
        val mgr = getSystemService(CameraManager::class.java)
        val lens = Lenses.resolve(this, settings.mainLens)
        var backId: String? = lens?.cameraId
        var frontId: String? = null
        try {
            frontId = mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            }
            if (Build.VERSION.SDK_INT >= 30) {
                val combos = mgr.concurrentCameraIds
                if (backId != null && frontId != null) {
                    concurrentSupported = combos.any { it.contains(backId) && it.contains(frontId) }
                }
                EventLog.log("Cam", "lens ${lens?.label} [${Lenses.lastProbe}]; concurrent pairs: ${combos.joinToString { it.sorted().toString() }}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "camera enumeration", e)
        }
        var zoom = lens?.zoom
        if (settings.isRemote && settings.remoteCamera == "selfie" && frontId != null) {
            backId = frontId; zoom = null   // the remote records one camera: here the selfie one
        }
        warning = null
        cabinGaveUp = !settings.cabinEnabled || frontId == null
        cabinOpenFailures = 0
        if (backId != null) {
            mainCam = CameraPipeline(this, CameraPipeline.Role.MAIN, backId, settings.mainSize, this, zoom).also {
                configure(it); it.displayRotation = rotationDeg; it.start(); previewMain?.let { p -> it.setPreview(p.surface, p.w, p.h) }
            }
        } else {
            warning = "No rear-facing camera found"
            startCabin()
        }
        changed()
    }

    /** Started after the main camera is up so the road camera always wins if only one can run. */
    private fun startCabin() {
        if (cabinGaveUp || cabinCam != null) return
        val mgr = getSystemService(CameraManager::class.java)
        val frontId = mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: return
        cabinCam = CameraPipeline(this, CameraPipeline.Role.CABIN, frontId, settings.cabinSize, this).also {
            configure(it); it.displayRotation = rotationDeg; it.start(); previewCabin?.let { p -> it.setPreview(p.surface, p.w, p.h) }
            EventLog.log("Cam", "rear camera $frontId starting (concurrent pair listed: $concurrentSupported)")
            // Recording may already be running (auto-start, or the rear camera came back later):
            // the rear camera joins it instead of being left out of the whole drive.
            if (recording) joinRecording(it)
        }
        if (concurrentSupported == false) {
            warning = "This phone doesn't list front+back as a supported pair; trying anyway"
        }
        changed()
    }

    private fun stopCameras() {
        mainCam?.release(); mainCam = null
        cabinCam?.release(); cabinCam = null
    }

    private fun restartCameras() {
        stopCameras()
        startCameras()
    }

    private fun configure(p: CameraPipeline) {
        val main = p.role == CameraPipeline.Role.MAIN
        p.focus = if (main) settings.mainFocus else settings.cabinFocus
        p.stabilization = if (main) settings.mainStabilization else settings.cabinStabilization
        p.mirror = !main && settings.cabinMirror
        p.rotate180 = if (main) settings.mainRotate180 else settings.cabinRotate180
        p.overlayOptions = settings.overlayOptions(if (settings.isRemote) REMOTE_LABEL else p.role.label)
    }

    override fun onCameraStarted(p: CameraPipeline) {
        ui.post {
            EventLog.log("Cam", "${p.role.label} streaming ${p.size.width}x${p.size.height}, focus ${p.focusStatus}" +
                if (p.stabStatus.isNotEmpty()) ", ${p.stabStatus}" else "")
            if (p === cabinCam) cabinOpenFailures = 0
            if (warning?.contains("will resume automatically") == true &&
                listOfNotNull(mainCam, cabinCam).all { it.cameraOpen }) warning = null
            if (p === mainCam) { startCabin(); liveServer?.takeIf { liveVideo }?.let { srv -> worker.execute { p.startLive(srv) } } }
            if (p === cabinCam && warning?.startsWith("This phone doesn't list") == true) warning = null
            changed()
        }
    }

    override fun onCameraLost(p: CameraPipeline, reason: String, kind: CameraPipeline.Loss) {
        ui.post {
            Log.w(TAG, "${p.role.label} camera lost: $reason ($kind)")
            EventLog.log("Cam", "${p.role.label} lost: $reason ($kind), recording=${p.isRecording}")
            val now = SystemClock.elapsedRealtime()
            val c = cabinCam
            when {
                p === cabinCam && (kind == CameraPipeline.Loss.TOO_MANY ||
                        (p.startedAt == 0L && ++cabinOpenFailures >= 3)) -> {
                    // The phone can't run both cameras (or the selfie camera never came up at all).
                    giveUpOnCabin("Rear (selfie) camera unavailable while the front camera runs — this phone " +
                        "probably can't use both cameras at once. Recording front only.")
                }
                p === mainCam && c != null && c.startedAt != 0L && now - c.startedAt < 5000 -> {
                    // Starting the selfie camera kicked the road camera off: concurrency isn't supported.
                    giveUpOnCabin("This phone can't record both cameras at once. Recording front only.")
                    worker.execute { ui.post { mainCam?.reopen() } }
                }
                else -> {
                    // Borrowed (face unlock, another camera app…) or a transient error: keep the clip
                    // going and grab the camera back as soon as it is free.
                    warning = "${p.role.label.lowercase().replaceFirstChar { it.uppercase() }} camera is in use by " +
                        "something else (face unlock?) — it will resume automatically"
                    scheduleRetry()
                }
            }
            changed()
        }
    }

    private var cabinOpenFailures = 0

    private fun checkStorage() {
        val w = Storage.lowSpaceWarning(this, recVolume)
        if (w != storageWarning) {
            storageWarning = w
            if (w != null) EventLog.log("Rec", w)
            changed()
        }
    }

    /** An update is about to replace the app: finish the clips properly first, then call [done]. */
    private fun stopForUpdate(done: () -> Unit) {
        if (!recording && !stopping) { done(); return }
        EventLog.log("Rec", "stopping for the app update")
        stopRecording("app update")
        val poll = object : Runnable {
            var tries = 0
            override fun run() { if ((recording || stopping) && tries++ < 50) ui.postDelayed(this, 200) else done() }
        }
        ui.post(poll)
    }

    private fun giveUpOnCabin(msg: String) {
        EventLog.log("Cam", "giving up on rear camera: $msg")
        cabinGaveUp = true
        warning = msg
        val c = cabinCam; cabinCam = null
        if (c != null) worker.execute { c.release() }
    }

    /** Reopen any camera that isn't running. Also driven by the camera-availability callback. */
    private val retry = object : Runnable {
        override fun run() {
            val down = listOfNotNull(mainCam, cabinCam).filter { !it.cameraOpen }
            down.forEach { it.reopen() }
            if (down.isNotEmpty()) ui.postDelayed(this, 5000)
        }
    }

    private fun scheduleRetry() {
        ui.removeCallbacks(retry)
        ui.postDelayed(retry, 1500)
    }

    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            listOfNotNull(mainCam, cabinCam).firstOrNull { it.cameraId == cameraId && !it.cameraOpen }?.let {
                Log.i(TAG, "${it.role.label} camera free again — reopening")
                EventLog.log("Cam", "${it.role.label} free again — reopening")
                it.reopen()
            }
        }
    }

    fun setPreview(role: CameraPipeline.Role, surface: Surface?, w: Int, h: Int) {
        val p = surface?.let { Preview(it, w, h) }
        if (role == CameraPipeline.Role.MAIN) { previewMain = p; mainCam?.setPreview(surface, w, h) }
        else { previewCabin = p; cabinCam?.setPreview(surface, w, h) }
    }

    fun setPreviewSize(role: CameraPipeline.Role, w: Int, h: Int) {
        if (role == CameraPipeline.Role.MAIN) {
            previewMain = previewMain?.let { Preview(it.surface, w, h) }; mainCam?.setPreviewSize(w, h)
        } else {
            previewCabin = previewCabin?.let { Preview(it.surface, w, h) }; cabinCam?.setPreviewSize(w, h)
        }
    }

    // ------------------------------------------------------------------ recording

    /** Record button / notification. A linked remote camera asks the main phone instead. */
    fun userStart() {
        if (settings.isRemote && link?.connected == true) { link?.send("req", JSONObject().put("do", "start")); return }
        startRecording()
    }

    fun userStop() {
        if (settings.isRemote && link?.connected == true) { link?.send("req", JSONObject().put("do", "stop")); return }
        stopRecording()
    }

    /** [linkClock]: the main phone's segment timeline, so a remote camera's clips pair up with its clips. */
    fun startRecording(linkClock: SegmentClock? = null) {
        if (recording || stopping) return
        if (idle) exitIdle()
        val cams = listOfNotNull(mainCam, cabinCam)
        if (cams.isEmpty()) { warning = "No camera available"; changed(); return }
        val clock = linkClock ?: SegmentClock(TrueTime.nowMs(), settings.segmentMs)
        recVolume = Storage.resolveVolume(this, settings.storageVolume)
        worker.execute { checkStorage() }
        val volumeNote = if (recVolume != settings.storageVolume)
            "Chosen storage isn't available (SD card removed?) — saving to internal storage" else null
        val wantAudio = settings.audioEnabled && hasPerm(Manifest.permission.RECORD_AUDIO)
        recClock = clock
        recWantAudio = wantAudio
        stopReason = null
        AutoRotate.onDriveStart(this, settings.autoRotateMode)
        val muxers = ArrayList<SegmentMuxer>()
        val errors = ArrayList<String>()
        for (cam in cams) {
            val m = SegmentMuxer(this, tagOf(cam), recVolume, wantAudio, clock, ::onSegmentClosed)
            val err = cam.startRecording(m, clock, settings.bitrateFor(cam.size))
            if (err == null) muxers += m else errors += err
        }
        EventLog.log("Rec", "start: ${cams.joinToString { it.role.label + if (it.isRecording) " ok" else " FAILED" }}" +
            (if (errors.isEmpty()) "" else " — ${errors.joinToString("; ")}"))
        if (muxers.isEmpty()) {
            warning = errors.joinToString("\n"); changed(); return
        }
        audioActive = false
        if (wantAudio) {
            val a = AudioCapture(muxers)
            if (a.start()) { audio = a; audioActive = true }
            else {
                muxers.forEach { it.expectAudio = false }
                errors += "Microphone unavailable — recording without sound"
            }
        }
        volumeNote?.let { errors += it }
        if (errors.isNotEmpty()) warning = errors.joinToString("\n")
        recording = true
        driveEnd?.stop()
        driveEnd = DriveEndDetector(this, settings, ::onDriveEnded) {
            settings.isRemote && link?.connected == true
        }.also { it.start() }
        impact?.stop()
        impact = ImpactDetector.thresholdFor(settings.impactSensitivity)?.let { g ->
            ImpactDetector(this, g) { what -> ui.post { onImpact(what) } }.also { it.start() }
        }
        ui.removeCallbacks(autoStopCheck)
        ui.postDelayed(autoStopCheck, 2000)
        recordingStartElapsed = SystemClock.elapsedRealtime()
        acquireWakeLock()
        goForeground()
        sendState()
        changed()
    }

    /** Start recording on a camera that came up after recording began. */
    private fun joinRecording(cam: CameraPipeline) {
        val clock = recClock ?: return
        if (cam.isRecording) return
        val m = SegmentMuxer(this, tagOf(cam), recVolume, recWantAudio && audio != null, clock, ::onSegmentClosed)
        val err = cam.startRecording(m, clock, settings.bitrateFor(cam.size))
        if (err == null) {
            audio?.addMuxer(m)
            EventLog.log("Rec", "${cam.role.label} joined the recording")
        } else {
            warning = err
            EventLog.log("Rec", "${cam.role.label} could not join: $err")
        }
    }

    @Volatile private var recClock: SegmentClock? = null
    private var recWantAudio = false

    fun stopRecording(reason: String? = null) {
        if (!recording) return
        EventLog.log("Rec", "stop" + (reason?.let { " ($it)" } ?: ""))
        // Recording stopped (by hand or at the end of a drive): auto-rotate off if chosen. Not for an
        // app update, which only pauses the drive.
        if (reason?.endsWith("app update") != true) AutoRotate.onDriveEnd(this, settings.autoRotateMode)
        stopReason = reason
        ui.removeCallbacks(autoStopCheck)
        driveEnd?.stop(); driveEnd = null
        impact?.stop(); impact = null
        ui.removeCallbacks(lockAftermath)
        recording = false
        stopping = true
        sendState()
        changed()
        val a = audio; audio = null; audioActive = false
        val cams = listOfNotNull(mainCam, cabinCam)
        worker.execute {
            a?.stop()
            cams.forEach { it.stopRecording() }
            ui.post {
                stopping = false
                listOfNotNull(mainCam, cabinCam).forEach { it.displayRotation = rotationDeg }
                releaseWakeLock()
                goForeground()
                if (!bound && settings.isRemote) { pendingRestart = false; enterIdle(); changed(); return@post }
                if (settings.isRemote) scheduleIdleCheck()
                if (!bound) { stopSelf(); return@post }
                if (pendingRestart) { pendingRestart = false; restartCameras() }
                changed()
            }
        }
    }

    private var impact: ImpactDetector? = null

    /** Crash detected: lock what's being recorded, and again 30 s later to keep the aftermath. */
    private fun onImpact(what: String) {
        if (!recording) return
        EventLog.log("Rec", "impact detected: $what")
        lockClip()
        toast = "Impact detected ($what) — clip locked"
        changed()
        ui.removeCallbacks(lockAftermath)
        ui.postDelayed(lockAftermath, 30_000)
    }

    private val lockAftermath = Runnable { if (recording) { lockClip(); toast = null; changed() } }

    fun lockClip(fromPeer: Boolean = false) {
        if (!recording) return
        // Lock on either phone locks both.
        if (!fromPeer) link?.send("lock")
        EventLog.log("Rec", "lock" + if (fromPeer) " (from the other phone)" else "")
        mainCam?.lockClip(); cabinCam?.lockClip()
        // Also the clip just before (covers a clip that ended because the phone was turned).
        val previous = lastClosed.values.toList(); lastClosed.clear()
        if (previous.isNotEmpty()) Thread { previous.forEach { Storage.lock(this, it) } }.start()
        toast = "Clip locked — it won't be deleted by loop recording"
        changed()
    }

    /** Each camera's most recently finished clip, so Lock also covers the clip before a rotation. */
    private val lastClosed = java.util.concurrent.ConcurrentHashMap<String, Uri>()

    private fun onSegmentClosed(uri: Uri, locked: Boolean, tag: String) {
        if (!locked) lastClosed[tag] = uri else lastClosed.remove(tag)
        worker.execute {
            Storage.enforceLimit(this, recVolume, settings.storageLimitBytes)
            checkStorage()
        }
    }

    // ------------------------------------------------------------------ auto-stop when parked

    private var recVolume = "external_primary"
    /** Why and how soon recording will stop on its own, or null. */
    val autoStopCountdown: Pair<String, Long>? get() = driveEnd?.countdown
    private var driveEnd: DriveEndDetector? = null

    /** Runs the end-of-drive detector every 2 s while recording. */
    private val autoStopCheck = object : Runnable {
        override fun run() {
            if (!recording) return
            driveEnd?.tick()
            if (recording) ui.postDelayed(this, 2000)
        }
    }

    private fun onDriveEnded(reason: String) {
        Log.i(TAG, "drive ended: $reason")
        toast = "Drive ended ($reason) — recording stopped"
        notifyAutoStopped(reason)
        stopRecording("drive ended: $reason")
    }

    private fun notifyAutoStopped(reason: String) {
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("DashCam stopped")
            .setContentText("Drive ended ($reason) — recording stopped")
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE))
            .build()
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_AUTOSTOP, n) } catch (_: Exception) {}
    }

    /** First problem reported by a muxer, e.g. storage full. */
    fun muxerError(): String? = mainCam?.muxerError ?: cabinCam?.muxerError ?: storageWarning ?: thermalWarning

    /** Storage nearly full (checked when recording starts and whenever a clip is finished). */
    @Volatile private var storageWarning: String? = null

    // ------------------------------------------------------------------ heat

    /** A phone in the sun behind a windscreen overheats; say so before Android shuts the camera off. */
    @Volatile private var thermalWarning: String? = null
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        val name = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "normal"; PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"; PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"; PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            else -> "shutdown"
        }
        EventLog.log("Heat", "phone temperature: $name" + if (recording) " (recording)" else "")
        thermalWarning = when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL ->
                "Phone is overheating — Android may stop the cameras. Cool it down (shade, air vent)."
            status >= PowerManager.THERMAL_STATUS_SEVERE ->
                "Phone is very hot — move it out of the sun or into the air stream to keep recording."
            else -> null
        }
        changed()
    }

    // ------------------------------------------------------------------ settings

    override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
        key ?: return
        if (key in DashSettings.LINK_KEYS) restartLink()
        if (key == "remote_orientation" || key == "link_role") ui.post { applyRotation(chosen = true) }
        if (settings.isPrimary && key in DashSettings.MIRRORED_KEYS) link?.send("settings", settings.mirroredJson())
        if (key in DashSettings.RESTART_KEYS) {
            if (recording || stopping) pendingRestart = true else restartCameras()
        } else {
            listOfNotNull(mainCam, cabinCam).forEach { configure(it) }
        }
        changed()
    }

    // ------------------------------------------------------------------ remote camera link

    private var link: RemoteLink? = null
    @Volatile var linkState = RemoteLink.State(RemoteLink.Phase.OFF); private set
    /** Last status report from the remote camera (main phone only). */
    @Volatile private var peerStatus: JSONObject? = null
    @Volatile private var peerStatusAt = 0L
    private var stopReason: String? = null
    private var linkExec: ScheduledExecutorService? = null
    /** Remote camera with the app closed and not recording: cameras and GPS off, link listening. */
    private var idle = false

    private fun tagOf(cam: CameraPipeline) = if (settings.isRemote) "remote" else cam.role.tag

    private fun startLink() {
        if (settings.linkRole == "normal") return
        val l = RemoteLink(this, settings.isPrimary, settings.linkDevice, linkListener)
        link = l
        l.start()
        linkExec = Executors.newSingleThreadScheduledExecutor().also { ex ->
            ex.scheduleWithFixedDelay({ try { linkTick() } catch (t: Throwable) { EventLog.log("Link", "tick: $t") } },
                1, 1, TimeUnit.SECONDS)
        }
    }

    private fun stopLink() {
        linkExec?.shutdownNow(); linkExec = null
        link?.stop(); link = null
        linkState = RemoteLink.State(RemoteLink.Phase.OFF)
        peerStatus = null
    }

    private fun restartLink() { stopLink(); startLink(); changed(); updateNotification() }

    private var tickCount = 0L
    private var lastTimeSync = 0L

    /** Once a second on the link executor. */
    private fun linkTick() {
        val l = link ?: return
        if (!l.connected) return
        tickCount++
        if (settings.isPrimary) {
            l.send("tel", Telemetry.relayJson())
            if (tickCount % 20 == 0L) ui.post {
                val a = liveAnswer
                if (a != null && a.optBoolean("ok") && liveAddr == null && !liveJoining) joinLive(a)
            }
            if (tickCount % 5 == 0L) sendState()
            if (tickCount % 10 == 1L) l.send("wifi", JSONObject().put("freq", wifiStationFreq(this)))
            if (tickCount % 5 == 3L) ui.post { maybeUpdateRemote() }
        } else {
            if (tickCount % 3 == 0L) sendStatus()
            if (liveVideo && now0() - liveAskedAt > LIVE_KEEPALIVE_MS) ui.post { stopLiveVideo("main phone stopped asking") }
            if (liveCreds == null && tickCount % 10 == 0L) ui.post { ensureLiveGroup() }
            if (liveCreds != null && tickCount % 10 == 5L) ui.post { retuneLiveGroup() }
            val now = SystemClock.elapsedRealtime()
            if (lastTimeSync == 0L || now - lastTimeSync > TIME_SYNC_EVERY_MS) { lastTimeSync = now; syncTimeFromPeer() }
        }
    }

    private val linkListener = object : RemoteLink.Listener {
        override fun onLinkState(state: RemoteLink.State) {
            val was = linkState.phase
            linkState = state
            if (state.phase == RemoteLink.Phase.CONNECTED && was != RemoteLink.Phase.CONNECTED) {
                if (settings.isPrimary) {
                    link?.send("settings", settings.mirroredJson())
                    sendState()
                } else {
                    lastTimeSync = 0L   // sync the clock right away
                    // The main phone is here: cameras and GPS on, ready to record at once.
                    ui.post { if (idle) EventLog.log("Link", "main phone connected — waking up"); exitIdle(); scheduleIdleCheck() }
                    sendStatus()
                    ui.post { verifyLiveGroup() }
                }
            }
            if (state.phase != RemoteLink.Phase.CONNECTED) {
                peerStatus = null
                ui.post { if (settings.isRemote) stopLiveVideo("Bluetooth link lost") else leaveLive() }
                if (was == RemoteLink.Phase.CONNECTED && settings.isRemote) ui.post { linkLostAt = now0(); scheduleIdleCheck() }
            }
            if (was == RemoteLink.Phase.CONNECTED && state.phase != RemoteLink.Phase.CONNECTED && settings.isRemote && recording) {
                EventLog.log("Link", "main phone gone — still recording; own end-of-drive detection takes over")
            }
            ui.post { changed(); updateNotification() }
        }

        override fun onMessage(type: String, m: JSONObject) {
            if (settings.isPrimary) when (type) {
                "ping" -> link?.send("pong", JSONObject().put("id", m.optInt("id")).put("ms", TrueTime.nowMsExact())
                    .put("unc", TrueTime.uncertaintyMs).put("src", TrueTime.source))
                "status" -> { peerStatus = m; peerStatusAt = SystemClock.elapsedRealtime(); ui.post { changed() } }
                "lock" -> ui.post { lockClip(fromPeer = true) }
                "live" -> ui.post { onLiveAnswer(m) }
                "req" -> ui.post {
                    when (m.optString("do")) {
                        "start" -> { startRecording(); if (!recording) sendState() }
                        "stop" -> stopRecording("stopped on the remote camera")
                    }
                }
            } else when (type) {
                "pong" -> onPong(m)
                "tel" -> Telemetry.onRelay(m)
                "settings" -> {
                    val changedKeys = settings.applyMirrored(m)
                    if (changedKeys.isNotEmpty()) EventLog.log("Link", "settings from main phone: ${changedKeys.joinToString()}")
                }
                "state" -> ui.post { applyPeerState(m) }
                "lock" -> ui.post { lockClip(fromPeer = true) }
                "live" -> ui.post { if (m.optBoolean("on")) liveRequested() else stopLiveVideo("main phone closed the view") }
                "wifi" -> mainWifiFreq = m.optInt("freq")
            }
        }
    }

    /** Main phone: tell the remote camera whether to record and on which segment timeline. */
    private fun sendState() {
        if (!settings.isPrimary) return
        val l = link ?: return
        val c = recClock
        val o = JSONObject().put("rec", recording && c != null)
        if (recording && c != null) o.put("start", c.startMs).put("len", c.lengthMs)
        stopReason?.let { o.put("why", it) }
        l.send("state", o)
    }

    /** Remote camera: follow the main phone. */
    private fun applyPeerState(m: JSONObject) {
        val rec = m.optBoolean("rec")
        if (rec) {
            val c = SegmentClock(m.getLong("start"), m.getLong("len"))
            val cur = recClock
            when {
                stopping -> {}   // the next state message (every 5 s) starts it again
                !recording -> {
                    EventLog.log("Rec", "main phone is recording — starting")
                    startRecording(c)
                }
                cur == null || cur.startMs != c.startMs || cur.lengthMs != c.lengthMs -> {
                    EventLog.log("Rec", "joining the main phone's clip timeline")
                    recClock = c
                    worker.execute { listOfNotNull(mainCam, cabinCam).forEach { it.switchClock(c) } }
                }
            }
        } else if (recording) {
            val why = m.optString("why").ifEmpty { "stopped on the main phone" }
            toast = "Main phone stopped recording ($why)"
            stopRecording("main phone: $why")
        }
    }

    private fun battery(): Pair<Int, Boolean> {
        val bm = getSystemService(android.os.BatteryManager::class.java)
        return (bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1) to (bm?.isCharging == true)
    }

    private fun sendStatus() {
        val l = link ?: return
        val (pct, chg) = battery()
        val o = JSONObject().put("rec", recording).put("batt", pct).put("chg", chg)
            .put("unc", TrueTime.uncertaintyMs).put("rtt", TrueTime.linkRttMs).put("tsrc", TrueTime.source)
            .put("cam", mainCam?.let { if (it.cameraOpen) "ok" else "down" } ?: if (idle) "idle" else "none")
        (muxerError() ?: warning)?.let { o.put("warn", it) }
        o.put("fix", Telemetry.freshFix() != null)
        o.put("inst", Updater.canInstallQuietly(this)).put("ovl", Updater.canReopen(this))
        l.send("status", o)
    }

    // NTP-style exchange with the main phone: several pings, keep the one with the shortest round trip.
    private class Ping(val sentNs: Long)
    private class PongSample(val trueMs: Double, val atNs: Long, val rttMs: Double, val unc: Long, val src: String)
    private val pings = java.util.concurrent.ConcurrentHashMap<Int, Ping>()
    private val pongs = java.util.Collections.synchronizedList(ArrayList<PongSample>())
    private var pingId = 0

    private fun syncTimeFromPeer() {
        val l = link ?: return
        pings.clear(); pongs.clear()
        repeat(PINGS) {
            val id = ++pingId
            pings[id] = Ping(SystemClock.elapsedRealtimeNanos())
            l.send("ping", JSONObject().put("id", id))
            try { Thread.sleep(80) } catch (_: InterruptedException) { return }
        }
        try { Thread.sleep(800) } catch (_: InterruptedException) { return }
        val got = synchronized(pongs) { pongs.toList() }
        val best = got.minByOrNull { it.rttMs } ?: run { EventLog.log("Time", "no answer to time pings"); return }
        // Offsets implied by each sample; their spread shows how much to trust the best one.
        val offs = got.map { it.trueMs - it.atNs / 1e6 }
        Log.i(TAG, String.format(java.util.Locale.US, "time pings: %d/$PINGS, rtt %s ms, offset spread %.1f ms",
            got.size, got.map { it.rttMs.toInt() }.sorted(), (offs.maxOrNull() ?: 0.0) - (offs.minOrNull() ?: 0.0)))
        if (best.rttMs > 500) { EventLog.log("Time", "link round trip too long (${best.rttMs.toInt()} ms) — skipped"); return }
        TrueTime.onLinkSample(best.trueMs, best.atNs, best.rttMs, best.unc, best.src)
    }

    private fun onPong(m: JSONObject) {
        val now = SystemClock.elapsedRealtimeNanos()
        val p = pings.remove(m.optInt("id")) ?: return
        val rtt = (now - p.sentNs) / 1e6
        // The main phone read its clock about half way through the round trip.
        pongs += PongSample(m.optDouble("ms") + rtt / 2, now, rtt, m.optLong("unc", -1), m.optString("src"))
    }

    /** One- or two-line link status for the main screen, or null when the feature is off. */
    fun linkStatusText(): String? {
        if (settings.linkRole == "normal") return null
        val st = linkState
        val who = if (settings.isPrimary) "Remote camera" else "Main phone"
        val name = st.peerName.ifEmpty { "the other phone" }
        return when (st.phase) {
            RemoteLink.Phase.OFF -> "$who: off"
            RemoteLink.Phase.ERROR -> "$who: ${st.detail}"
            RemoteLink.Phase.MISMATCH -> "⚠ ${st.detail}"
            RemoteLink.Phase.WAITING -> "$who: waiting for $name…"
            RemoteLink.Phase.CONNECTING -> "$who: looking for $name…"
            RemoteLink.Phase.CONNECTED -> if (settings.isPrimary) {
                val p = peerStatus?.takeIf { SystemClock.elapsedRealtime() - peerStatusAt < 10_000 }
                if (p == null) "$who: connected to $name" else {
                    val parts = ArrayList<String>()
                    parts += if (p.optBoolean("rec")) "● REC" else "standby"
                    val b = p.optInt("batt", -1)
                    if (b >= 0) parts += "$b%" + if (p.optBoolean("chg")) "⚡" else ""
                    val unc = p.optLong("unc", -1)
                    if (p.optString("tsrc").startsWith("main phone") && unc >= 0) parts += "time ±$unc ms"
                    if (p.optString("cam") == "down") parts += "camera busy"
                    "$who ($name): ${parts.joinToString(" · ")}" + (p.optString("warn").takeIf { it.isNotEmpty() }?.let { "\n⚠ $it" } ?: "")
                } + (remoteUpdateNote?.let { "\n$it" } ?: "")
            } else {
                val t = if (TrueTime.linkFresh()) " · time ±${TrueTime.uncertaintyMs} ms" else " · syncing time…"
                "$who: connected to $name$t" + if (liveVideo) " · showing live view" else ""
            }
        }
    }

    // ------------------------------------------------------------------ live view (Wi‑Fi Direct)
    //
    // While the phones are linked the remote keeps a Wi‑Fi Direct group up and the main phone stays
    // joined to it, so opening the live view only has to start the camera feed (about a second).

    private var liveServer: LiveServer? = null
    private var clipServer: ClipServer? = null
    private var liveWifi: WifiDirect? = null
    private var liveCreds: JSONObject? = null
    /** Remote: the main phone is watching, so the live encoder (and camera) run. */
    private var liveVideo = false
    private var liveWifiFast: WifiFast? = null
    @Volatile private var liveAskedAt = 0L
    private var liveGroupRetryAt = 0L
    private fun now0() = SystemClock.elapsedRealtime()

    /** Main phone: the remote's group credentials (or error), and where it is once joined. */
    var liveAnswer: JSONObject? = null; private set
    @Volatile var liveAddr: java.net.InetAddress? = null; private set
    var liveJoinStatus: String = ""; private set
    private var liveJoining = false
    private var liveJoinedFor: JSONObject? = null
    var liveListener: (() -> Unit)? = null

    /** Main phone: ask the remote to start (or keep running, or stop) its live feed. */
    fun requestLive(on: Boolean) {
        link?.send("live", JSONObject().put("on", on))
    }

    val linkConnected: Boolean get() = link?.connected == true

    // ------------------------------------------------------------------ updating the remote camera

    /** What is happening with the remote camera's update, for the status line (null = nothing). */
    @Volatile var remoteUpdateNote: String? = null; private set
    private var remoteUpdateBusy = false
    private var remoteUpdateTriedAt = 0L
    private var remoteUpdateTriedFor = ""

    /** The remote camera's DashCam version, while linked. */
    private fun peerVersion(): String? = linkState.takeIf { it.phase == RemoteLink.Phase.CONNECTED }
        ?.detail?.removePrefix("v")?.takeIf { it.isNotEmpty() && it != "?" }

    /** Main phone: the linked remote camera runs an older DashCam than this phone. */
    /** Main phone: false if the remote camera reported it can't put itself back on screen after an update. */
    val remoteCanReopen: Boolean get() = peerStatus?.let { !it.has("ovl") || it.optBoolean("ovl") } ?: true
    val remoteOutdated: Boolean get() = BuildConfig.UPDATES_ENABLED && settings.isPrimary &&
        peerVersion()?.let { Updater.isNewer(BuildConfig.VERSION_NAME, it) } == true

    /**
     * Main phone: if the remote camera runs an older DashCam, send it this phone's own copy over the
     * Wi‑Fi link; the remote installs it and reopens itself. Automatic only while neither phone is
     * recording (the update restarts the remote's app); [manual] = asked for by the user, now.
     */
    fun maybeUpdateRemote(manual: Boolean = false) {
        val peer = peerVersion()
        if (!remoteOutdated || peer == null) { if (!remoteUpdateBusy) remoteUpdateNote = null; return }
        if (remoteUpdateBusy) return
        val p = peerStatus?.takeIf { SystemClock.elapsedRealtime() - peerStatusAt < 10_000 }
        val addr = liveAddr
        val token = liveAnswer?.optString("token")
        val apk = java.io.File(applicationInfo.sourceDir)
        val waiting = "⬆ Remote camera has v$peer — it will be updated to v${BuildConfig.VERSION_NAME} "
        val why = when {
            applicationInfo.splitSourceDirs?.isNotEmpty() == true || !apk.canRead() -> "⚠ This phone's DashCam can't be copied to the remote — update the remote by hand"
            p != null && p.has("inst") && !p.optBoolean("inst") ->
                "⚠ Remote camera has v$peer and can't take updates yet — on the remote: Settings → Remote camera → Hands-free updates"
            // Without "display over other apps" the remote would stay closed after the update (not recording).
            !manual && p != null && p.has("ovl") && !p.optBoolean("ovl") ->
                "⚠ Remote camera has v$peer but couldn't reopen itself after an update — on the remote: " +
                    "Settings → Remote camera → Hands-free updates (or hold here to update it anyway)"
            addr == null || token.isNullOrEmpty() -> waiting + "once the Wi‑Fi link is up"
            !manual && (recording || stopping || p == null || p.optBoolean("rec")) -> waiting + "when neither phone is recording (hold here to do it now)"
            !manual && remoteUpdateTriedFor == peer && now0() - remoteUpdateTriedAt < 30 * 60_000 -> remoteUpdateNote ?: (waiting + "(hold here to try again)")
            else -> null
        }
        if (why != null) { if (why != remoteUpdateNote) { remoteUpdateNote = why; changed() }; return }
        remoteUpdateBusy = true
        remoteUpdateTriedAt = now0(); remoteUpdateTriedFor = peer
        remoteUpdateNote = "⬆ Sending v${BuildConfig.VERSION_NAME} to the remote camera…"
        EventLog.log("Update", "remote camera has v$peer: sending v${BuildConfig.VERSION_NAME}")
        changed()
        dlExec.execute {
            val err = ClipServer.pushUpdate(addr!!, token!!, apk)
            ui.post {
                remoteUpdateBusy = false
                remoteUpdateNote = if (err == null) "⬆ Remote camera is installing v${BuildConfig.VERSION_NAME} and will reconnect"
                                   else "⚠ Remote camera update: $err"
                EventLog.log("Update", "remote camera: " + (err ?: "accepted the update"))
                changed()
            }
        }
    }

    /** Main phone: a remote camera is connected, reporting in and its camera works (for the Backup Cam button). */
    val remoteCamReady: Boolean get() {
        if (!settings.isPrimary || link?.connected != true) return false
        val p = peerStatus?.takeIf { SystemClock.elapsedRealtime() - peerStatusAt < 10_000 } ?: return false
        return p.optString("cam") != "down"
    }

    private fun notifyLive() = ui.post { liveListener?.invoke() }

    /** Main phone: got the remote's group details: join it in the background (once per group). */
    private fun onLiveAnswer(m: JSONObject) {
        liveAnswer = m
        if (!m.optBoolean("ok")) { notifyLive(); return }
        val same = liveJoinedFor?.let { it.optString("ssid") == m.optString("ssid") && it.optString("pass") == m.optString("pass") &&
            it.optInt("freq") == m.optInt("freq") } == true
        if (same && (liveAddr != null || liveJoining)) { notifyLive(); return }
        joinLive(m)
    }

    private fun joinLive(m: JSONObject) {
        LiveLink.problem(this)?.let { liveJoinStatus = it; notifyLive(); return }
        liveWifi?.close()
        liveAddr = null; liveJoining = true; liveJoinedFor = m
        liveJoinStatus = "Joining the remote's Wi‑Fi…"
        notifyLive()
        val t0 = now0()
        val w = WifiDirect(this).also { liveWifi = it }
        w.join(m.getString("ssid"), m.getString("pass"), m.optInt("freq"), { addr ->
            if (liveWifi !== w) return@join
            liveJoining = false; liveAddr = addr; liveJoinStatus = ""
            EventLog.log("Live", "joined the remote's Wi‑Fi Direct group in ${now0() - t0} ms ($addr)")
            notifyLive()
        }) { err ->
            if (liveWifi !== w) return@join
            liveJoining = false; liveJoinStatus = "⚠ $err — retrying"
            EventLog.log("Live", "join: $err")
            w.close(); liveWifi = null; liveJoinedFor = null
            notifyLive()
        }
    }

    /** Main phone: the remote's group went away (link lost, app closed). */
    private fun leaveLive() {
        // Stay in the group (system-wide) so the next start of the app finds itself already joined.
        liveWifi?.close(leave = false); liveWifi = null
        liveAddr = null; liveJoining = false; liveJoinedFor = null; liveAnswer = null
        notifyLive()
    }

    /** Remote: make sure the group and video port are up; tells the main phone how to join. */
    private fun ensureLiveGroup() {
        liveCreds?.let { link?.send("live", JSONObject(it.toString())); return }
        if (liveServer != null) return   // group still forming
        if (now0() < liveGroupRetryAt) return
        LiveLink.problem(this)?.let { link?.send("live", JSONObject().put("ok", false).put("err", it)); return }
        val token = LiveLink.randomString(16)
        val srv = try {
            LiveServer(token, { mainCam?.requestLiveKeyFrame() }) { bps -> mainCam?.setLiveBitrate(bps) }
        } catch (e: Exception) {
            link?.send("live", JSONObject().put("ok", false).put("err", "can't open the video port: ${e.message}")); return
        }
        liveServer = srv
        clipServer = try { ClipServer(this, token) } catch (e: Exception) { EventLog.log("Live", "clip server: ${e.message}"); null }
        // Same name and passphrase every time, so a main phone that is still joined needn't join again.
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val ssid = prefs.getString("live_ssid", null) ?: ("DIRECT-dc-DashCam-" + LiveLink.randomString(4))
        val pass = prefs.getString("live_pass", null) ?: LiveLink.randomString(16)
        prefs.edit().putString("live_ssid", ssid).putString("live_pass", pass).apply()
        val w = WifiDirect(this).also { liveWifi = it }
        val want = wantedGroupFreq()
        w.createGroup(ssid, pass, want, { freq ->
            if (liveServer !== srv) return@createGroup
            if (want == 0 && freq in 1..2999) no5Ghz = true
            EventLog.log("Live", "Wi‑Fi Direct group $ssid up on $freq MHz" +
                if (want > 0) (if (freq == want) " (same channel as Wi‑Fi)" else " (wanted $want MHz, the Wi‑Fi channel)") else "")
            liveCreds = JSONObject().put("ok", true).put("ssid", ssid).put("pass", pass).put("token", token).put("freq", freq)
            link?.send("live", JSONObject(liveCreds.toString()))
        }) { err ->
            if (liveServer !== srv) return@createGroup
            EventLog.log("Live", "Wi‑Fi Direct: $err")
            link?.send("live", JSONObject().put("ok", false).put("err", "Wi‑Fi Direct: $err"))
            closeLiveGroup(err)
            liveGroupRetryAt = now0() + 30_000
        }
    }

    // ------------------------------------------------------------------ remote clip downloads (main phone)

    class Download(val clip: RemoteClip) {
        @Volatile var done = 0L
        @Volatile var error: String? = null
        @Volatile var finished = false
        val active: Boolean get() = !finished && error == null
    }
    val downloads = java.util.concurrent.ConcurrentHashMap<String, Download>()
    private val dlExec = Executors.newSingleThreadExecutor()
    val downloadsBusy: Boolean get() = downloads.values.any { it.active }

    /** Main phone: queue full-quality downloads of remote-camera clips into this phone's clip folder. */
    fun downloadRemote(clips: List<RemoteClip>) {
        for (c in clips) {
            if (downloads[c.name]?.let { it.active || it.finished } == true) continue
            val d = Download(c)
            downloads[c.name] = d
            dlExec.execute { runDownload(d) }
        }
        changed()
    }

    private fun runDownload(d: Download) {
        val addr = liveAddr
        val token = liveAnswer?.optString("token")
        if (addr == null || token.isNullOrEmpty()) { d.error = "remote camera not connected"; changed(); return }
        val dirs = Storage.privateDirs(this)
        val dir = dirs[Storage.resolveVolume(this, settings.storageVolume)] ?: dirs.values.firstOrNull()
        if (dir == null) { d.error = "no storage"; changed(); return }
        val t0 = now0()
        try {
            ClipServer.download(addr, token, d.clip, dir) { d.done = it; changed() }
            d.finished = true
            val secs = (now0() - t0) / 1000.0
            EventLog.log("Clips", String.format(java.util.Locale.US, "downloaded %s (%.0f MB in %.0f s, %.1f MB/s)",
                d.clip.name, d.clip.size / 1e6, secs, d.clip.size / 1e6 / secs.coerceAtLeast(0.1)))
        } catch (e: Exception) {
            d.error = e.message ?: e.toString()
            EventLog.log("Clips", "download ${d.clip.name} failed: ${d.error}")
        }
        changed()
        ui.post { if (!bound && !recording && !stopping && !downloadsBusy && !settings.isRemote) stopSelf() }
    }

    /** Remote: (re)connected to the main phone: check the group is still there, then share it. */
    private fun verifyLiveGroup() {
        val c = liveCreds; val w = liveWifi
        if (c == null || w == null) { ensureLiveGroup(); return }
        w.ownsGroup(c.getString("ssid")) { ok ->
            if (ok) link?.send("live", JSONObject(c.toString()))
            else { closeLiveGroup("group gone"); ensureLiveGroup() }
        }
    }

    /** Remote: the main phone wants to watch (sent again every few seconds while it does). */
    private fun liveRequested() {
        liveAskedAt = now0()
        ensureLiveGroup()
        if (liveVideo) return
        val srv = liveServer ?: return
        liveVideo = true
        (liveWifiFast ?: WifiFast(this, "DashCam:live-feed").also { liveWifiFast = it }).acquire()
        EventLog.log("Live", "main phone is watching: starting the live feed")
        exitIdle()
        mainCam?.let { c -> worker.execute { c.startLive(srv) } }
        changed()
    }

    /** Remote: the picture turned while the main phone watches: a new live stream in the new shape. */
    private fun restartLiveVideo() {
        val srv = liveServer ?: return
        mainCam?.let { c -> worker.execute { c.stopLive(); c.startLive(srv) } }
    }

    /** Remote: nobody is watching any more; the group stays up for next time. */
    private fun stopLiveVideo(why: String) {
        if (!liveVideo) return
        liveVideo = false
        liveWifiFast?.release()
        EventLog.log("Live", "live feed off ($why)")
        mainCam?.let { c -> worker.execute { c.stopLive() } }
        if (!bound && !recording && !stopping && settings.isRemote) enterIdle()
        changed()
    }

    /** Main phone's Wi‑Fi channel (MHz, 0 = not on Wi‑Fi), reported over the Bluetooth link. */
    @Volatile private var mainWifiFreq = 0
    private var retuneWanted = 0
    private var retunedAt = 0L

    /**
     * Channel for the group: the Wi‑Fi channel of the main phone (else this phone) if that is a
     * 5 GHz one, so the radio needn't hop; otherwise 0 = any 5 GHz channel. Never 2.4 GHz by
     * choice: it is crowded, slower, and shares the air with the Bluetooth link between the phones.
     */
    private fun wantedGroupFreq(): Int {
        val f = mainWifiFreq.takeIf { it > 0 } ?: wifiStationFreq(this)
        return if (f >= 5000) f else 0
    }
    /** This phone couldn't host on 5 GHz when asked: don't keep rebuilding the group to try again. */
    private var no5Ghz = false

    /**
     * Remote: if either phone joined a Wi‑Fi network on another channel (e.g. arriving home), move the
     * group onto it, but only while nobody is watching or downloading, and not more than once a minute.
     */
    private fun retuneLiveGroup() {
        val have = liveCreds?.optInt("freq") ?: return
        if (have <= 0) return
        var want = wantedGroupFreq()
        // A group left on 2.4 GHz (set up at home on the router's channel, or as a fallback) is
        // moved to 5 GHz as soon as nothing ties it there.
        val leave24 = want == 0 && have < 3000 && !no5Ghz
        if (leave24) want = -1
        if (want == 0 || want == have) { retuneWanted = 0; return }
        if (liveVideo || clipServer?.busy == true || now0() - retunedAt < 60_000) return
        // Ask twice in a row (20 s apart) so a brief Wi‑Fi blip doesn't tear the group down.
        if (retuneWanted != want) { retuneWanted = want; return }
        retuneWanted = 0; retunedAt = now0()
        closeLiveGroup(if (leave24) "moving from 2.4 GHz ($have MHz) to 5 GHz" else "moving to the Wi‑Fi channel ($have → $want MHz)")
        ensureLiveGroup()
    }

    private fun closeLiveGroup(why: String) {
        stopLiveVideo(why)
        val srv = liveServer ?: return
        EventLog.log("Live", "Wi‑Fi Direct group closed ($why)")
        liveServer = null; liveCreds = null
        srv.stop()
        clipServer?.stop(); clipServer = null
        liveWifi?.close(); liveWifi = null
    }

    private fun stopLive(why: String) {
        if (settings.isRemote) closeLiveGroup(why) else leaveLive()
    }

    /** When the main phone's link last dropped, and until when someone using this phone keeps it awake. */
    private var linkLostAt = 0L
    private var awakeUntil = 0L

    /**
     * Remote camera with the app open on screen: still idle (camera, GPS off; the screen may sleep)
     * while the main phone isn't connected and nothing is recording, after a grace period — the
     * car's USB port may stay powered with the car off. The Bluetooth link keeps listening, and the
     * moment the main phone connects the cameras come back.
     */
    private fun idleWanted(): Boolean {
        if (!settings.isRemote || recording || stopping || liveVideo) return false
        if (link?.connected == true) return false
        val now = now0()
        return now >= awakeUntil && now - linkLostAt >= LINK_GRACE_MS
    }

    private val idleCheck = Runnable { if (idleWanted()) { EventLog.log("Link", "main phone away — idling to save power"); enterIdle() } }

    private fun scheduleIdleCheck() {
        ui.removeCallbacks(idleCheck)
        if (!settings.isRemote) return
        val now = now0()
        val at = maxOf(awakeUntil, linkLostAt + LINK_GRACE_MS, now + 1000)
        ui.postDelayed(idleCheck, at - now)
    }

    /** Someone is using this phone (app opened, screen touched): keep the cameras on for a while. */
    fun userActive() {
        if (!settings.isRemote) return
        awakeUntil = now0() + USER_AWAKE_MS
        exitIdle()
        scheduleIdleCheck()
    }

    /** Remote camera resting until the main phone connects (cameras, GPS off). */
    val isIdle: Boolean get() = idle

    private fun enterIdle() {
        if (idle || recording || stopping || liveVideo) return
        idle = true
        ui.removeCallbacks(idleCheck)
        EventLog.log("Link", "remote camera idle: cameras and GPS off, waiting for the main phone")
        stopCameras()
        Telemetry.stop()
        updateNotification()
        changed()
    }

    private fun exitIdle() {
        if (!idle) return
        idle = false
        Telemetry.start(this)
        startCameras()
        updateNotification()
        changed()
    }

    private fun updateNotification() {
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ plumbing

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun goForeground() {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (hasPerm(Manifest.permission.RECORD_AUDIO) && settings.audioEnabled) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), types)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground", e)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(when {
                settings.isRemote && recording -> "DashCam remote camera recording"
                settings.isRemote -> "DashCam remote camera"
                recording -> "DashCam recording"
                else -> "DashCam ready"
            })
            .setContentText(linkStatusText()?.lineSequence()?.first()
                ?: if (recording) "Recording to Movies/DashCam" else "Cameras on, not recording")
            .setOngoing(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (recording) {
            b.addAction(0, "Lock clip", servicePI(ACTION_LOCK, 1))
            b.addAction(0, "Stop", servicePI(ACTION_STOP, 2))
        } else if (settings.isRemote && idle) {
            b.addAction(0, "Turn off", servicePI(ACTION_STOP, 2))
        }
        return b.build()
    }

    private fun servicePI(action: String, code: Int) = PendingIntent.getService(this, code,
        Intent(this, DashCamService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW))
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DashCam:recording").apply { acquire() }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "DashCamService"
        private const val CHANNEL = "recording"
        private const val NOTIF_ID = 1
        /** Remote camera: stay ready this long after the main phone's link drops (brief dropouts, parking). */
        private const val LINK_GRACE_MS = 2 * 60_000L
        /** Remote camera: stay awake this long after the app is opened or the screen touched. */
        private const val USER_AWAKE_MS = 3 * 60_000L
        private const val NOTIF_AUTOSTOP = 2
        const val ACTION_STOP = "com.example.dashcam.STOP"
        const val ACTION_LOCK = "com.example.dashcam.LOCK"
        const val REMOTE_LABEL = "REMOTE"
        private const val TIME_SYNC_EVERY_MS = 60_000L
        private const val LIVE_KEEPALIVE_MS = 25_000L
        private const val PINGS = 12
    }
}
