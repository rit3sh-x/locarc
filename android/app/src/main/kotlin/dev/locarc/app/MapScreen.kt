package dev.locarc.app

import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.locarc.core.BoardCodec
import dev.locarc.core.BoardItem
import dev.locarc.core.FleetMember
import dev.locarc.core.PositionFix
import dev.locarc.core.ReceiverState
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val STYLE_LIGHT = "https://tiles.openfreemap.org/styles/liberty"
private const val STYLE_DARK = "https://tiles.openfreemap.org/styles/dark"
private const val EMITTER = "#d9480f"
private const val RECEIVER = "#0b7a75"
private const val ME = "#1971c2"
private const val FIT_PADDING_PX = 96
private const val MAX_FIT_ZOOM = 16.0

/** This phone, the other Receivers and the latest located Emitters, with a list that mirrors it. */
@Composable
fun MapScreen(s: ReceiverState) {
    val raster = s.board?.rasterHz ?: s.rasterHz
    val items =
        remember(s.board) {
            s.board
                ?.let { runCatching { BoardCodec.decode(it.items) }.getOrNull() }
                .orEmpty()
                .filter { it.position != null && (it.missed ?: 3) < 3 }
                .sortedBy { it.position!!.radiusM }
        }
    val map = remember { mutableStateOf<MapLibreMap?>(null) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(0.6f)) {
            // Previews and screenshot tests have no native map.
            if (LocalInspectionMode.current) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHigh))
            } else {
                MapLibreView(map, s.fleet, s.position, items, raster, Modifier.fillMaxSize())
            }
            FilledTonalButton(
                onClick = { map.value?.let { fit(it, points(s.fleet, s.position, items), animate = true) } },
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
            ) { Text("Show all") }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(0.4f), contentPadding = PaddingValues(bottom = 16.dp)) {
            item { SectionHeading("Located Emitters (${items.size})", Modifier.padding(horizontal = 16.dp)) }
            if (items.isEmpty()) item { Empty("None located yet. It takes 3 Receivers hearing the same Emitter.") }
            items(items) {
                val p = it.position!!
                MapRow(onClick = { map.value?.let { m -> fit(m, circleCorners(p.lat, p.lng, p.radiusM), animate = true) } }) {
                    Marker(fill = EMITTER, ring = "#ffffff", ringWidth = 2, dim = (it.missed ?: 0) > 0)
                    Column(Modifier.weight(1f)) {
                        Figure("%.4f MHz".format(it.ch * raster / 1e6), align = TextAlign.Start)
                        note(it)?.let { n ->
                            Text(n, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Figure("±${p.radiusM.toInt()} m")
                    Figure("${(it.occupancy * 100).toInt()}%", Modifier.width(56.dp))
                }
            }
            item { SectionHeading("Receivers (${s.fleet.size})", Modifier.padding(horizontal = 16.dp)) }
            if (s.fleet.isEmpty()) item { Empty("None on the map yet.") }
            items(s.fleet) { r ->
                MapRow(onClick = { map.value?.let { m -> fit(m, listOf(LatLng(r.lat, r.lng)), animate = true) } }) {
                    Marker(fill = "#ffffff", ring = RECEIVER, ringWidth = if (r.pinned) 4 else 2)
                    Text(r.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (r.pinned) {
                        Text("pinned", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** What makes a Fix less certain, in the website's words. */
private fun note(e: BoardItem): String? =
    listOfNotNull(
        "${e.used} Receivers",
        "unconfirmed".takeIf { e.unconfirmed },
        "Receivers in a line".takeIf { e.collinear },
        "poor fit".takeIf { e.poorFit },
        e.missed?.takeIf { it > 0 }?.let { "missed $it Scan${if (it > 1) "s" else ""}" },
    ).joinToString(" · ")

/** A tappable list row that flies the map to what it names. */
@Composable
private fun MapRow(
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

/** The map's own symbol for a row, so the list doubles as its legend. */
@Composable
private fun Marker(
    fill: String,
    ring: String,
    ringWidth: Int,
    dim: Boolean = false,
) {
    val alpha = if (dim) 0.45f else 1f
    Box(
        Modifier
            .size(14.dp)
            .background(Color(android.graphics.Color.parseColor(fill)).copy(alpha = alpha), CircleShape)
            .border(ringWidth.dp * 0.75f, Color(android.graphics.Color.parseColor(ring)).copy(alpha = alpha), CircleShape),
    )
    Spacer(Modifier.width(12.dp))
}

@Composable
private fun Empty(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MapLibreView(
    map: MutableState<MapLibreMap?>,
    fleet: List<FleetMember>,
    me: PositionFix?,
    items: List<BoardItem>,
    raster: Long,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dark = isSystemInDarkTheme()
    // State updates arrive many times a minute while scanning; only changed layers are re-sent.
    val sent = remember { HashMap<String, String>() }
    val view =
        remember {
            // MapLibre must be initialised before any MapView exists.
            MapLibre.getInstance(context)
            MapView(context).apply {
                onCreate(Bundle())
                getMapAsync { m ->
                    m.uiSettings.isRotateGesturesEnabled = false
                    m.uiSettings.isTiltGesturesEnabled = false
                    // Drawing waits for the style; setting the state then redraws with the latest data.
                    m.setStyle(Style.Builder().fromUri(if (dark) STYLE_DARK else STYLE_LIGHT)) { map.value = m }
                }
            }
        }
    DisposableEffect(lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> view.onStart()
                    Lifecycle.Event.ON_RESUME -> view.onResume()
                    Lifecycle.Event.ON_PAUSE -> view.onPause()
                    Lifecycle.Event.ON_STOP -> view.onStop()
                    Lifecycle.Event.ON_DESTROY -> view.onDestroy()
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            map.value = null
            view.onDestroy()
        }
    }
    AndroidView(
        factory = { view },
        modifier = modifier,
        update = { map.value?.let { draw(it, fleet, me, items, raster, dark, sent) } },
    )
}

private fun draw(
    map: MapLibreMap,
    fleet: List<FleetMember>,
    position: PositionFix?,
    items: List<BoardItem>,
    raster: Long,
    dark: Boolean,
    sent: HashMap<String, String>,
) {
    val style = map.style ?: return
    val emitters =
        items.map {
            Feature.fromGeometry(Point.fromLngLat(it.position!!.lng, it.position!!.lat)).apply {
                addStringProperty("label", "%.3f".format(it.ch * raster / 1e6))
                addBooleanProperty("dim", (it.missed ?: 0) > 0)
            }
        }
    val regions =
        items.map {
            Feature.fromGeometry(circle(it.position!!.lat, it.position!!.lng, it.position!!.radiusM)).apply {
                addBooleanProperty("dim", (it.missed ?: 0) > 0)
            }
        }
    val receivers =
        fleet.map { r ->
            Feature.fromGeometry(Point.fromLngLat(r.lng, r.lat)).apply {
                addBooleanProperty("pinned", r.pinned)
                addStringProperty("name", r.name)
            }
        }
    val me = listOfNotNull(position?.let { Feature.fromGeometry(Point.fromLngLat(it.lng, it.lat)) })

    fun source(
        id: String,
        features: List<Feature>,
    ) {
        val fc = FeatureCollection.fromFeatures(features)
        val json = fc.toJson()
        val existing = style.getSourceAs<GeoJsonSource>(id)
        if (existing != null && sent[id] == json) return
        sent[id] = json
        if (existing != null) existing.setGeoJson(fc) else style.addSource(GeoJsonSource(id, fc))
    }
    source("regions", regions)
    source("emitters", emitters)
    source("receivers", receivers)
    source("me", me)
    if (style.getLayer("regions") == null) addLayers(style, dark)

    // Auto-zoom: frame everything at first, and again whenever an Emitter or Receiver comes or goes.
    // Sorted: the backend moves a Receiver that moved to the end, and Emitters are listed by a radius that changes.
    val what = "${fleet.map { it.receiver }.sorted()}|${items.map { it.ch }.sorted()}|${position != null}"
    if (sent["framed"] != what) {
        val all = points(fleet, position, items)
        if (all.isNotEmpty()) {
            fit(map, all, animate = sent["framed"] != null)
            sent["framed"] = what
        }
    }
}

private fun addLayers(
    style: Style,
    dark: Boolean,
) {
    val dim = Expression.get("dim")
    val text = if (dark) "#f1f3f5" else "#1c242b"
    val halo = if (dark) "#000000" else "#ffffff"

    fun label(
        id: String,
        source: String,
        field: String,
        color: String,
    ) = SymbolLayer(id, source).withProperties(
        PropertyFactory.textField(Expression.get(field)),
        PropertyFactory.textFont(arrayOf("Noto Sans Regular")),
        PropertyFactory.textSize(12f),
        PropertyFactory.textAnchor(Property.TEXT_ANCHOR_TOP),
        PropertyFactory.textOffset(arrayOf(0f, 0.9f)),
        PropertyFactory.textColor(color),
        PropertyFactory.textHaloColor(halo),
        PropertyFactory.textHaloWidth(1.5f),
        PropertyFactory.textOptional(true),
    )
    style.addLayer(
        FillLayer("regions", "regions").withProperties(
            PropertyFactory.fillColor(EMITTER),
            PropertyFactory.fillOpacity(Expression.switchCase(dim, Expression.literal(0.05f), Expression.literal(0.14f))),
        ),
    )
    style.addLayer(
        LineLayer("regions-line", "regions").withProperties(
            PropertyFactory.lineColor(EMITTER),
            PropertyFactory.lineWidth(1.5f),
            PropertyFactory.lineOpacity(Expression.switchCase(dim, Expression.literal(0.35f), Expression.literal(0.9f))),
        ),
    )
    style.addLayer(
        CircleLayer("receivers", "receivers").withProperties(
            PropertyFactory.circleRadius(7f),
            PropertyFactory.circleColor("#ffffff"),
            PropertyFactory.circleStrokeColor(RECEIVER),
            PropertyFactory.circleStrokeWidth(
                Expression.switchCase(Expression.get("pinned"), Expression.literal(4f), Expression.literal(2f)),
            ),
        ),
    )
    style.addLayer(
        CircleLayer("emitters", "emitters").withProperties(
            PropertyFactory.circleRadius(6f),
            PropertyFactory.circleColor(EMITTER),
            PropertyFactory.circleStrokeColor("#ffffff"),
            PropertyFactory.circleStrokeWidth(2f),
            PropertyFactory.circleOpacity(Expression.switchCase(dim, Expression.literal(0.45f), Expression.literal(1f))),
        ),
    )
    style.addLayer(
        CircleLayer("me", "me").withProperties(
            PropertyFactory.circleRadius(5f),
            PropertyFactory.circleColor(ME),
            PropertyFactory.circleStrokeColor("#ffffff"),
            PropertyFactory.circleStrokeWidth(2f),
        ),
    )
    style.addLayer(label("receiver-labels", "receivers", "name", RECEIVER.takeUnless { dark } ?: text))
    style.addLayer(label("emitter-labels", "emitters", "label", text))
}

/** Every Receiver, this phone and each Emitter's whole uncertainty circle. */
private fun points(
    fleet: List<FleetMember>,
    me: PositionFix?,
    items: List<BoardItem>,
): List<LatLng> =
    buildList {
        fleet.forEach { add(LatLng(it.lat, it.lng)) }
        me?.let { add(LatLng(it.lat, it.lng)) }
        items.forEach { addAll(circleCorners(it.position!!.lat, it.position!!.lng, it.position!!.radiusM)) }
    }

private fun circleCorners(
    lat: Double,
    lng: Double,
    radiusM: Double,
): List<LatLng> {
    val dLat = radiusM / 111_320
    val dLng = dLat / maxOf(0.01, cos(lat * PI / 180))
    return listOf(LatLng(lat - dLat, lng - dLng), LatLng(lat + dLat, lng + dLng))
}

/** Frames the points, never closer than street level. */
private fun fit(
    map: MapLibreMap,
    points: List<LatLng>,
    animate: Boolean,
) {
    val target =
        if (points.distinct().size < 2) {
            val p = points.firstOrNull() ?: return
            CameraPosition
                .Builder()
                .target(p)
                .zoom(MAX_FIT_ZOOM)
                .build()
        } else {
            val padding = IntArray(4) { FIT_PADDING_PX }
            val camera = map.getCameraForLatLngBounds(LatLngBounds.Builder().includes(points).build(), padding) ?: return
            CameraPosition
                .Builder()
                .target(camera.target)
                .zoom(minOf(camera.zoom, MAX_FIT_ZOOM))
                .build()
        }
    val update = CameraUpdateFactory.newCameraPosition(target)
    if (animate) map.animateCamera(update, 600) else map.moveCamera(update)
}

/** An uncertainty circle as a polygon. */
private fun circle(
    lat: Double,
    lng: Double,
    radiusM: Double,
    points: Int = 40,
): Polygon {
    val dLat = radiusM / 111_320
    val dLng = dLat / maxOf(0.01, cos(lat * PI / 180))
    val ring = (0..points).map { i -> Point.fromLngLat(lng + dLng * cos(2 * PI * i / points), lat + dLat * sin(2 * PI * i / points)) }
    return Polygon.fromLngLats(listOf(ring))
}
