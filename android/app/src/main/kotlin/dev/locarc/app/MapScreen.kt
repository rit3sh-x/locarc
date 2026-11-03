package dev.locarc.app

import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import dev.locarc.core.ReceiverState
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val STYLE = "https://tiles.openfreemap.org/styles/liberty"
private const val EMITTER = "#d9480f"
private const val RECEIVER = "#0b7a75"
private const val ME = "#1971c2"

/** This phone, the other Receivers and the latest located Emitters, with a list that mirrors it. */
@Composable
fun MapScreen(s: ReceiverState) {
    val raster = s.board?.rasterHz ?: s.rasterHz
    val items =
        remember(s.board) {
            s.board?.let { runCatching { BoardCodec.decode(it.items) }.getOrNull() }.orEmpty().filter {
                it.position != null &&
                    (it.missed ?: 3) < 3
            }
        }
    Column(Modifier.fillMaxSize()) {
        // Previews and screenshot tests have no native map.
        if (LocalInspectionMode.current) {
            Box(Modifier.fillMaxWidth().height(360.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh))
        } else {
            MapLibreView(s, items, Modifier.fillMaxWidth().height(360.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            item { SectionHeading("Located Emitters (${items.size})") }
            if (items.isEmpty()) item { Empty("None located yet.") }
            items(items.sortedBy { it.position!!.radiusM }) {
                val p = it.position!!
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Marker(fill = EMITTER, ring = "#ffffff", ringWidth = 2)
                    Figure("%.4f MHz".format(it.ch * raster / 1e6), Modifier.weight(1f), TextAlign.Start)
                    Figure("±${p.radiusM.toInt()} m")
                    Figure("${(it.occupancy * 100).toInt()}%", Modifier.width(64.dp))
                }
            }
            item { SectionHeading("Receivers (${s.fleet.size})") }
            if (s.fleet.isEmpty()) item { Empty("None on the map yet.") }
            items(s.fleet) { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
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

/** The map's own symbol for a row, so the list doubles as its legend. */
@Composable
private fun Marker(
    fill: String,
    ring: String,
    ringWidth: Int,
) {
    Box(
        Modifier
            .size(14.dp)
            .background(Color(android.graphics.Color.parseColor(fill)), CircleShape)
            .border(ringWidth.dp * 0.75f, Color(android.graphics.Color.parseColor(ring)), CircleShape),
    )
    Spacer(Modifier.width(12.dp))
}

@Composable
private fun Empty(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun MapLibreView(
    s: ReceiverState,
    items: List<BoardItem>,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view =
        remember {
            // MapLibre must be initialised before any MapView exists.
            MapLibre.getInstance(context)
            MapView(context).apply {
                onCreate(Bundle())
                getMapAsync { map -> map.setStyle(Style.Builder().fromUri(STYLE)) }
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
            view.onDestroy()
        }
    }
    AndroidView(factory = { view }, modifier = modifier, update = { v -> v.getMapAsync { map -> draw(map, s, items) } })
}

private fun draw(
    map: MapLibreMap,
    s: ReceiverState,
    items: List<BoardItem>,
) {
    val style = map.style ?: return
    val emitters = items.map { Feature.fromGeometry(Point.fromLngLat(it.position!!.lng, it.position!!.lat)) }
    val regions = items.map { Feature.fromGeometry(circle(it.position!!.lat, it.position!!.lng, it.position!!.radiusM)) }
    val receivers =
        s.fleet.map { r ->
            Feature.fromGeometry(Point.fromLngLat(r.lng, r.lat)).apply { addBooleanProperty("pinned", r.pinned) }
        }
    val me = listOfNotNull(s.position?.let { Feature.fromGeometry(Point.fromLngLat(it.lng, it.lat)) })

    fun source(
        id: String,
        features: List<Feature>,
    ) {
        val fc = FeatureCollection.fromFeatures(features)
        val existing = style.getSourceAs<GeoJsonSource>(id)
        if (existing != null) existing.setGeoJson(fc) else style.addSource(GeoJsonSource(id, fc))
    }
    source("regions", regions)
    source("emitters", emitters)
    source("receivers", receivers)
    source("me", me)
    if (style.getLayer("regions") == null) {
        style.addLayer(
            FillLayer("regions", "regions").withProperties(PropertyFactory.fillColor(EMITTER), PropertyFactory.fillOpacity(0.15f)),
        )
        style.addLayer(
            CircleLayer("emitters", "emitters").withProperties(
                PropertyFactory.circleRadius(6f),
                PropertyFactory.circleColor(EMITTER),
                PropertyFactory.circleStrokeColor("#ffffff"),
                PropertyFactory.circleStrokeWidth(2f),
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
        style.addLayer(CircleLayer("me", "me").withProperties(PropertyFactory.circleRadius(5f), PropertyFactory.circleColor(ME)))
    }
    val center = s.position?.let { LatLng(it.lat, it.lng) } ?: s.fleet.firstOrNull()?.let { LatLng(it.lat, it.lng) }
    if (center != null && map.cameraPosition.zoom < 3) {
        map.cameraPosition =
            CameraPosition
                .Builder()
                .target(center)
                .zoom(13.0)
                .build()
    }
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
