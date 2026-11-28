package dev.locarc.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.locarc.core.Clock
import dev.locarc.core.ConvexCallException
import dev.locarc.core.ConvexHttp
import dev.locarc.core.Engine
import dev.locarc.core.ErrorReport
import dev.locarc.core.Paired
import dev.locarc.core.ReceiverAuth
import dev.locarc.core.StateFile
import dev.locarc.core.UrlConnectionTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class LocarcApp : Application() {
    lateinit var graph: AppGraph

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        CrashReporter.install(this)
    }
}

val Context.graph: AppGraph get() = (applicationContext as LocarcApp).graph

/** The Receiver secret, AES-GCM encrypted with an Android Keystore key, in one small file. */
class SecretStore(
    private val file: File,
) {
    private fun stored(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as? SecretKey

    private fun key(): SecretKey {
        stored()?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    fun write(secret: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        file.writeBytes(byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(secret.toByteArray()))
    }

    fun exists(): Boolean = file.exists()

    /**
     * Null only when there is no secret to read: no file, no key, or a file this key can't open.
     * Any other failure (a Keystore hiccup, an I/O error) throws: the caller retries, where a null
     * would be taken for a removed Receiver and wipe the pairing.
     */
    fun read(): String? {
        if (!file.exists()) return null
        val b = file.readBytes()
        val ivLen = b.firstOrNull()?.toInt() ?: return null
        if (ivLen <= 0 || b.size <= 1 + ivLen) return null
        val key = stored() ?: return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 1, ivLen))
            String(c.doFinal(b, 1 + ivLen, b.size - 1 - ivLen))
        } catch (_: AEADBadTagException) {
            null
        } catch (_: InvalidAlgorithmParameterException) {
            null
        }
    }

    fun wipe() {
        file.delete()
    }

    private companion object {
        const val ALIAS = "locarc-receiver-secret"
    }
}

/** A pairing attempt, as its screen shows it. */
data class PairingProgress(
    val busy: Boolean = false,
    val error: String? = null,
)

/** Manual wiring: one object builds the driver, clock, engine and the Android adapters. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppGraph(
    private val app: Application,
) {
    val secrets = SecretStore(File(app.filesDir, "secret.bin"))
    val pairing = StateFile(File(app.filesDir, "pairing.json"))
    val driver = UsbHackRf(app.getSystemService(UsbManager::class.java))

    /** One thread owns every engine state change; DSP runs on its own. */
    val engineDispatcher = Executors.newSingleThreadExecutor { Thread(it, "engine") }.asCoroutineDispatcher()
    private val dspDispatcher =
        Executors
            .newSingleThreadExecutor {
                Thread(it, "dsp").apply { priority = Thread.MAX_PRIORITY - 1 }
            }.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + engineDispatcher)

    private val _engine = MutableStateFlow<Engine?>(null)
    val engine: StateFlow<Engine?> = _engine.asStateFlow()

    private val pairingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _pairingProgress = MutableStateFlow(PairingProgress())
    val pairingProgress: StateFlow<PairingProgress> = _pairingProgress.asStateFlow()

    val conditions = PhoneConditions(app)
    val location = LocationFeed(app)
    val control = ControlFeed(app)
    val updater = Updater(app)
    private var usbReceiver: BroadcastReceiver? = null
    private var usbAttachedAt = 0L

    val deploymentUrl: String? get() = pairing.getString("deploymentUrl")
    val receiverName: String? get() = pairing.getString("name")
    val paired: Boolean get() = deploymentUrl != null && secrets.exists()

    init {
        if (paired) startEngine()
    }

    /**
     * Pairs in a scope of the app's own, not the screen's: the backend uses the code up and issues
     * the secret, so a rotation mid-request must not cancel the call that stores it.
     */
    fun startPairing(
        deploymentUrl: String,
        code: String,
    ) {
        if (_pairingProgress.value.busy) return
        _pairingProgress.value = PairingProgress(busy = true)
        pairingScope.launch {
            val error =
                try {
                    pair(deploymentUrl, code)
                    runCatching { ScanService.start(app) }
                    null
                } catch (e: ConvexCallException) {
                    if (e.code == "CODE_INVALID") "That code is wrong, used or expired. Generate a new one on the website." else e.message
                } catch (e: Exception) {
                    "Couldn't reach Locarc: ${e.message}"
                }
            _pairingProgress.value = PairingProgress(error = error)
        }
    }

    /** A pairing attempt that ended before any request: a QR that isn't ours, no scanner. */
    fun pairingFailed(message: String) {
        if (!_pairingProgress.value.busy) _pairingProgress.value = PairingProgress(error = message)
    }

    /** Redeems a pairing code; the secret goes to the Keystore, the rest to a small file. */
    private suspend fun pair(
        deploymentUrl: String,
        code: String,
    ): Paired {
        val http = ConvexHttp(deploymentUrl, UrlConnectionTransport())
        val paired = ReceiverAuth(http, Clock { System.currentTimeMillis() }) { null }.pair(code.trim().uppercase())
        secrets.write(paired.secret)
        pairing.put(mapOf("deploymentUrl" to deploymentUrl, "receiverId" to paired.receiverId, "name" to paired.name))
        conditions.setupSeen = false
        startEngine()
        return paired
    }

    @Synchronized
    fun startEngine(): Engine {
        _engine.value?.let { return it }
        val url = deploymentUrl ?: error("not paired")
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val e =
            Engine(
                driver = driver,
                localClock = Clock { System.currentTimeMillis() },
                dir = File(app.filesDir, "engine"),
                deploymentUrl = url,
                transport = UrlConnectionTransport(),
                secret = { secrets.read() },
                appVersion = info.versionName ?: "dev",
                appVersionCode = info.longVersionCode.toInt(),
                scope = scope,
                radio = dspDispatcher,
                onRemoved = { forget() },
                onRelease = { updater.offer(it) },
            )
        _engine.value = e
        e.start()
        // Location is granted after pairing, on the setup screen, so every conditions push starts the feed
        // until it runs.
        conditions.start {
            e.onConditions(it)
            location.start { fix -> e.onLocation(fix) }
        }
        control.start(url, e)
        watchUsb(e)
        CrashReporter.flush(app) { e.reportError(it) }
        return e
    }

    /**
     * Whether the HackRF's attach intent reached the activity too soon after the plug-in for
     * anyone to have answered Android's "Open Locarc?" dialog: "Always open Locarc" is set.
     */
    fun usbOpenedUnasked(): Boolean = SystemClock.elapsedRealtime() - usbAttachedAt < USB_UNASKED_MS

    /** Plug and unplug, between Scans too, whichever app Android hands the HackRF to. */
    private fun watchUsb(e: Engine) {
        val usb = app.getSystemService(UsbManager::class.java)
        val r =
            object : BroadcastReceiver() {
                override fun onReceive(
                    c: Context,
                    i: Intent,
                ) {
                    val d = IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
                    if (d.vendorId != UsbHackRf.VID || d.productId != UsbHackRf.PID) return
                    if (i.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                        e.onDetached()
                        return
                    }
                    usbAttachedAt = SystemClock.elapsedRealtime()
                    if (usb.hasPermission(d)) {
                        // Access before any dialog could be answered: only "Always open Locarc" grants that.
                        conditions.usbAlwaysOpenSeen()
                        e.onAttached()
                    } else {
                        // Android asks "Open Locarc?" only after this broadcast. Opening now would report
                        // USB permission denied (a critical alert) while someone is still reading the
                        // dialog; the activity reports the grant itself, so this only covers no answer.
                        // A Scan boundary opens the HackRF too: the driver is told to wait as long.
                        driver.grantPendingUntil = SystemClock.elapsedRealtime() + USB_GRANT_WAIT_MS
                        scope.launch {
                            delay(USB_GRANT_WAIT_MS)
                            e.onAttached()
                        }
                    }
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
        ContextCompat.registerReceiver(app, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        usbReceiver = r
    }

    /** Removed on the website: stop, wipe the secret and go back to pairing. */
    fun forget() {
        control.stop()
        usbReceiver?.let { runCatching { app.unregisterReceiver(it) } }
        usbReceiver = null
        conditions.stop()
        location.stop()
        _engine.value?.shutdown()
        _engine.value = null
        secrets.wipe()
        pairing.clear()
        ScanService.stop(app)
    }

    fun report(e: ErrorReport) {
        _engine.value?.reportError(e)
    }

    private companion object {
        const val USB_UNASKED_MS = 1_000L
        const val USB_GRANT_WAIT_MS = 30_000L
    }
}
