package dev.locarc.app

import android.Manifest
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
import androidx.compose.runtime.rememberCoroutineScope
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
import dev.locarc.core.ConvexCallException
import dev.locarc.core.ReceiverState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    }

    /** A HackRF attach that arrives with access already granted proves "Always open Locarc". */
    private fun handleUsb(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val usb = getSystemService(UsbManager::class.java)
        val device = usb.deviceList.values.firstOrNull { it.vendorId == UsbHackRf.VID && it.productId == UsbHackRf.PID } ?: return
        if (usb.hasPermission(device)) graph.conditions.usbAlwaysOpenSeen()
        graph.engine.value?.onAttached()
        ScanService.start(this)
    }
}

@Composable
private fun App() {
    val context = LocalContext.current
    val engine by context.graph.engine.collectAsState()
    var setupDone by remember { mutableStateOf(false) }
    val e = engine
    if (e == null) {
        PairingScreen()
        return
    }
    val askLocation = rememberLocationAsk { context.graph.conditions.push() }
    LaunchedEffect(Unit) {
        if (!locationAsked) {
            locationAsked = true
            askLocation()
        }
    }
    val state by e.state.collectAsState()
    if (!setupDone &&
        context.graph.conditions
            .setupGaps()
            .isNotEmpty() &&
        state.lastSyncAt == null
    ) {
        SetupScreen(onDone = { setupDone = true })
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
            if (tab == 0) StatusScreen(state, context.graph.receiverName ?: "Receiver") else MapScreen(state)
        }
    }
}

/** Location is asked for by itself once per app start, as soon as the phone is paired. */
private var locationAsked = false

/** Precise location, then "Allow all the time": a dialog on Android 10, the app's location page after. */
@Composable
private fun rememberLocationAsk(onResult: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onResult() }
    val foreground =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onResult()
            if (it[Manifest.permission.ACCESS_FINE_LOCATION] == true) background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    return {
        if (!context.granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            foreground.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        } else if (!context.granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }
}

private fun Context.granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

// Pairing

@Composable
internal fun PairingScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var deployment by remember { mutableStateOf(BuildConfig.DEPLOYMENT_URL) }
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun pair(
        url: String,
        c: String,
    ) {
        busy = true
        error = null
        scope.launch {
            try {
                context.graph.pair(url, c)
                ScanService.start(context)
            } catch (e: ConvexCallException) {
                error =
                    if (e.code == "CODE_INVALID") "That code is wrong, used or expired. Generate a new one on the website." else e.message
            } catch (e: Exception) {
                error = "Couldn't reach Locarc: ${e.message}"
            } finally {
                busy = false
            }
        }
    }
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
                GmsBarcodeScanning.getClient(context, options).startScan().addOnSuccessListener { b ->
                    val uri = Uri.parse(b.rawValue ?: "")
                    val url = uri.getQueryParameter("deployment")
                    val c = uri.getQueryParameter("code")
                    if (uri.scheme == "locarc" && url != null && c != null) pair(url, c) else error = "That isn't a Locarc pairing QR."
                }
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
            keyboardActions = KeyboardActions(onGo = { if (canPair) pair(deployment, code) }),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = canPair,
            onClick = { pair(deployment, code) },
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
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            gaps =
                context.graph.conditions.setupGaps()
        }
    val askLocation = rememberLocationAsk { gaps = context.graph.conditions.setupGaps() }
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
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                    )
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
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                        ).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                    )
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
            "Plug the HackRF in and tick \"Always open Locarc\": replugs then need no one.",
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

@Composable
internal fun StatusScreen(
    s: ReceiverState,
    name: String,
    setup: @Composable () -> Unit = { SetupGaps(onlyMissing = true) },
) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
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
        s.nextBoundary?.let { Fact("Scan", "${(s.scanK ?: 0) + 1} · next in ${countdown(max(0, it + (run?.periodMs ?: 0) - now))}") }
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
