package dev.locarc.app

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.locarc.core.ReceiverState
import kotlinx.coroutines.delay
import kotlin.math.max

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleUsb(intent)
        ScanService.start(this)
        setContent {
            LocarcTheme {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsb(intent)
    }

    override fun onResume() {
        super.onResume()
        graph.conditions.push()
        graph.updater.onScreen(this)
    }

    override fun onPause() {
        graph.updater.onScreen(null)
        super.onPause()
    }

    /**
     * The HackRF's attach intent. Access is granted by then whether Android opened Locarc by itself
     * or someone tapped OK on its dialog, so only one that comes too fast for a tap proves
     * "Always open Locarc".
     */
    private fun handleUsb(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val usb = getSystemService(UsbManager::class.java)
        val device = usb.deviceList.values.firstOrNull { it.vendorId == UsbHackRf.VID && it.productId == UsbHackRf.PID } ?: return
        if (usb.hasPermission(device) && graph.usbOpenedUnasked()) graph.conditions.usbAlwaysOpenSeen()
        graph.engine.value?.onAttached()
        ScanService.start(this)
    }
}

@Composable
private fun App() {
    val context = LocalContext.current
    val engine by context.graph.engine.collectAsState()
    val e = engine
    if (e == null) {
        PairingScreen()
        return
    }
    val conditions = context.graph.conditions
    // Once per pairing and until Continue: the first sync, a second in, must not take the screen away.
    var setupDone by remember(e) { mutableStateOf(conditions.setupSeen) }
    val askLocation = rememberLocationAsk { context.graph.conditions.push() }
    LaunchedEffect(Unit) {
        if (!locationAsked) {
            locationAsked = true
            askLocation()
        }
    }
    val state by e.state.collectAsState()
    if (!setupDone && conditions.setupGaps().isNotEmpty()) {
        SetupScreen(
            onDone = {
                conditions.setupSeen = true
                setupDone = true
            },
        )
        return
    }
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(painterResource(R.drawable.ic_sensors), null) },
                    label = { Text("Status") },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(painterResource(R.drawable.ic_map), null) },
                    label = { Text("Map") },
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            if (tab == 0) {
                StatusScreen(state, context.graph.receiverName ?: "Receiver", clock = { e.clock.now() })
            } else {
                MapScreen(state)
            }
        }
    }
}

/** Location is asked for by itself once per app start, as soon as the phone is paired. */
private var locationAsked = false

/**
 * Precise location, then "Allow all the time": a dialog on Android 10, the app's location page after.
 * [onSilentRefusal]: Android answered "denied" for precise location without showing its dialog.
 */
@Composable
private fun rememberLocationAsk(
    onSilentRefusal: () -> Unit = {},
    onResult: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val fine = Manifest.permission.ACCESS_FINE_LOCATION
    var explained by rememberSaveable { mutableStateOf(false) }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onResult() }
    val foreground =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onResult()
            if (it[fine] == true) {
                background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            } else if (!explained && !context.explains(fine)) {
                onSilentRefusal()
            }
        }
    return {
        if (!context.granted(fine)) {
            explained = context.explains(fine)
            foreground.launch(arrayOf(fine, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else if (!context.granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }
}

private fun Context.granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

/**
 * Whether Android would explain [p] before asking again: only between a first refusal and a second.
 * After two it stops showing its dialog and answers "denied" itself, with this false before and after.
 */
private fun Context.explains(p: String) = (this as? Activity)?.shouldShowRequestPermissionRationale(p) == true

private fun Context.openAppSettings() =
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

private fun Context.openNotificationSettings() =
    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))

// Pairing

@Composable
internal fun PairingScreen() {
    val context = LocalContext.current
    // Pairing runs in the graph and is only watched here: a rotation recreates this screen mid-request.
    val graph = context.graph
    val progress by graph.pairingProgress.collectAsState()
    var deployment by remember { mutableStateOf(BuildConfig.DEPLOYMENT_URL) }
    var code by remember { mutableStateOf("") }
    val busy = progress.busy
    val error = progress.error
    val canPair = !busy && code.length >= 8 && deployment.isNotEmpty()

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Pair this Receiver", style = MaterialTheme.typography.headlineSmall)
        Text(
            "On the website: Receivers → Pair Receiver. Scan its QR, or type its code.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            enabled = !busy,
            onClick = {
                val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
                GmsBarcodeScanning
                    .getClient(context, options)
                    .startScan()
                    .addOnSuccessListener { b ->
                        val uri = Uri.parse(b.rawValue ?: "")
                        // Any QR can be held up to it: a Wi-Fi or mailto: code is an opaque URI, and asking
                        // one for a query parameter throws.
                        val ours = uri.isHierarchical && uri.scheme == "locarc"
                        val url = if (ours) uri.getQueryParameter("deployment") else null
                        val c = if (ours) uri.getQueryParameter("code") else null
                        if (url != null && c != null) graph.startPairing(url, c) else graph.pairingFailed("That isn't a Locarc pairing QR.")
                    }.addOnFailureListener { graph.pairingFailed("Couldn't open the QR scanner: ${it.message}") }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Icon(painterResource(R.drawable.ic_qr_code_scanner), null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text("Scan QR")
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        if (BuildConfig.DEPLOYMENT_URL.isEmpty()) {
            OutlinedTextField(
                deployment,
                { deployment = it.trim() },
                label = { Text("Deployment URL") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        OutlinedTextField(
            code,
            { code = it.uppercase().filter { ch -> ch.isLetterOrDigit() || ch == '-' }.take(9) },
            label = { Text("Code (XXXX-XXXX)") },
            singleLine = true,
            textStyle = Tabular,
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Go,
                ),
            keyboardActions = KeyboardActions(onGo = { if (canPair) graph.startPairing(deployment, code) }),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = canPair,
            onClick = { graph.startPairing(deployment, code) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text(if (busy) "Pairing…" else "Pair")
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

// Setup checklist: warns, never blocks

@Composable
internal fun SetupScreen(
    onDone: () -> Unit,
    checklist: @Composable () -> Unit = { SetupGaps() },
) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Set up this phone", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Scanning already runs. These keep it running unattended; fix what you can.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        checklist()
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Continue") }
    }
}

/** The checklist, re-read every 2 s; Fix opens the system screen that grants each item. */
@Composable
private fun SetupGaps(onlyMissing: Boolean = false) {
    val context = LocalContext.current
    var gaps by remember { mutableStateOf(context.graph.conditions.setupGaps()) }
    var explained by rememberSaveable { mutableStateOf(false) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            gaps = context.graph.conditions.setupGaps()
            // Refused without Android showing its dialog: only the settings page grants it now.
            if (!allowed && !explained && !context.explains(Manifest.permission.POST_NOTIFICATIONS)) context.openNotificationSettings()
        }
    val askLocation = rememberLocationAsk(onSilentRefusal = { context.openAppSettings() }) { gaps = context.graph.conditions.setupGaps() }
    LaunchedEffect(Unit) {
        while (true) {
            delay(2_000)
            gaps = context.graph.conditions.setupGaps()
            context.graph.conditions.push()
        }
    }
    SetupChecklist(gaps, onlyMissing) { id ->
        when (id) {
            "backgroundLocation" ->
                if (!context.granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    askLocation()
                } else {
                    context.openAppSettings()
                }
            "batteryRestrictions" ->
                context.startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            "notifications" ->
                if (Build.VERSION.SDK_INT >= 33) {
                    explained = context.explains(Manifest.permission.POST_NOTIFICATIONS)
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    context.openNotificationSettings()
                }
            "autostart" -> {
                runCatching {
                    context.startActivity(
                        Intent().setComponent(
                            ComponentName(
                                "com.miui.securitycenter",
                                "com.miui.permcenter.autostart.AutoStartManagementActivity",
                            ),
                        ),
                    )
                }
                context.graph.conditions.confirmAutostart()
            }
        }
    }
}

private val SETUP_ITEMS =
    listOf(
        Triple(
            "backgroundLocation",
            "Location: precise, \"Allow all the time\"",
            "GPS places this Receiver on the map, and comes back after a reboot.",
        ),
        Triple("batteryRestrictions", "No battery restrictions", "Android won't stop the scanner overnight."),
        Triple(
            "usbAlwaysOpen",
            "\"Always open Locarc\" for the HackRF",
            "Plug the HackRF in, tick \"Always open Locarc\", then replug it once: it must open with no one there.",
        ),
        Triple("notifications", "Notifications", "The ongoing notification shows state and problems."),
        Triple("autostart", "Autostart (Xiaomi)", "MIUI blocks restarts unless Autostart is on for Locarc."),
    )

@Composable
internal fun SetupChecklist(
    gaps: List<String>,
    onlyMissing: Boolean,
    onFix: (String) -> Unit,
) {
    Column {
        for ((id, title, why) in SETUP_ITEMS) {
            val missing = id in gaps
            if (onlyMissing && !missing) continue
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(if (missing) R.drawable.ic_error else R.drawable.ic_check_circle),
                    contentDescription = if (missing) "Missing" else "Done",
                    tint = (if (missing) Tone.Warn else Tone.Ok).color(),
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    if (missing) Text(why, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (missing && id != "usbAlwaysOpen") TextButton(onClick = { onFix(id) }) { Text("Fix") }
            }
        }
    }
}

// Status: is this Receiver healthy, and if not, why

private fun ReceiverState.tone() =
    when (status) {
        "Scanning" -> Tone.Ok
        "Idle", "Starting" -> Tone.Off
        // An Operator's pause is routine; a self-pause (heat) is a warning, as on the website.
        "Paused" -> if (reason == "paused by an Operator") Tone.Off else Tone.Warn
        else -> Tone.Crit
    }

/** [clock] is the engine's corrected clock: Scan boundaries are on it, not on the phone's own. */
@Composable
internal fun StatusScreen(
    s: ReceiverState,
    name: String,
    clock: () -> Long = System::currentTimeMillis,
    setup: @Composable () -> Unit = { SetupGaps(onlyMissing = true) },
) {
    var now by remember { mutableStateOf(clock()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = clock()
        }
    }
    val tone = s.tone()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 24.dp)) {
        Text(name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(tone.color(), CircleShape))
            Spacer(Modifier.width(12.dp))
            Text(
                s.status,
                style = MaterialTheme.typography.headlineMedium,
                color = if (tone == Tone.Off) MaterialTheme.colorScheme.onSurface else tone.color(),
            )
        }
        s.reason?.let { Text(it, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 24.dp)) }
        s.lastError?.let {
            Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Last error", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (s.conditions.setupGaps.isNotEmpty()) {
            SectionHeading("Setup incomplete")
            setup()
        }
        Spacer(Modifier.height(16.dp))
        val run = s.run
        Fact("Run", run?.let { "Run ${it.number} · every ${it.periodMs / 1000} s" } ?: "not scanning")
        val boundary = s.nextBoundary
        if (run != null && boundary != null) {
            // Until its boundary the engine waits for Scan k, inside the one before; from then on it is in Scan k.
            val waiting = boundary > now
            val number = ((s.scanK ?: 0) + if (waiting) 0 else 1).coerceAtLeast(1)
            val next = if (waiting) boundary else boundary + run.periodMs
            Fact("Scan", "$number · next in ${countdown(max(0, next - now))}")
        }
        Fact("Window", if (s.window.mode == "full") "full" else "short · ${s.window.reason}")
        Spacer(Modifier.height(16.dp))
        Fact("HackRF", s.hackrf + (s.device?.let { " · firmware ${it.firmware}" } ?: ""))
        Fact("GPS", if (s.pinned) "pinned" else s.position?.let { "±${it.accuracyM.toInt()} m" } ?: "no fix")
        Fact("Battery", "${(s.conditions.battery * 100).toInt()}%" + if (s.conditions.charging) " · charging" else "")
        Fact("Thermal", s.conditions.thermal)
        Spacer(Modifier.height(16.dp))
        Fact("Uploads waiting", s.outboxDepth.toString())
        Fact("Clock", if (s.clockUncertaintyMs >= 3_600_000) "not synced yet" else "±${s.clockUncertaintyMs.toInt()} ms")
        Fact("App", BuildConfig.VERSION_NAME)
        if (s.lastEmitters.isNotEmpty()) {
            SectionHeading("Strongest Emitters heard (${s.lastPasses} passes)")
            for (e in s.lastEmitters) {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Figure("%.4f MHz".format(e.strongestCh * s.rasterHz / 1e6), Modifier.weight(1f), TextAlign.Start)
                    Figure(e.fixPowerDbm?.let { dbm(it) } ?: "later")
                    Figure("${if (s.lastPasses > 0) 100 * e.passesOn / s.lastPasses else 0}%", Modifier.width(64.dp))
                }
            }
        }
    }
}

@Composable
internal fun SectionHeading(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = modifier.padding(top = 24.dp, bottom = 4.dp))
}

@Composable
private fun Fact(
    label: String,
    value: String,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Figure(value, Modifier.weight(1.4f))
    }
}

/** A value in a column of values: tabular figures, end-aligned unless told otherwise. */
@Composable
internal fun Figure(
    text: String,
    modifier: Modifier = Modifier,
    align: TextAlign = TextAlign.End,
) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium.merge(Tabular), textAlign = align)
}

/** A typographic minus, so negative figures line up with their column. */
private fun dbm(v: Double) = "%.1f dBm".format(v).replace('-', '\u2212')

private fun countdown(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
