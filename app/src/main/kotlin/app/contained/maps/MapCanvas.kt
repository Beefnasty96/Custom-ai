package app.contained.maps

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import app.contained.core.GeoPoint
import app.contained.core.Route
import java.io.File
import org.mapsforge.core.graphics.Canvas
import org.mapsforge.core.graphics.Style
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.Point
import org.mapsforge.core.model.Rotation
import org.mapsforge.core.util.LatLongUtils
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.android.util.AndroidUtil
import org.mapsforge.map.android.view.MapView
import org.mapsforge.map.datastore.MultiMapDataStore
import org.mapsforge.map.layer.Layer
import org.mapsforge.map.layer.labels.LabelLayer
import org.mapsforge.map.layer.overlay.Polyline
import org.mapsforge.map.layer.renderer.TileRendererLayer
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.rendertheme.internal.MapsforgeThemes
import org.mapsforge.map.view.InputListener

private fun GeoPoint.onMap() = LatLong(lat, lon)

/** The moving map: the downloaded maps, the route, the pin and the phone's own place. */
class MapCanvas(context: Context, onHandled: () -> Unit, private val onLongPress: (GeoPoint) -> Unit, onTap: (GeoPoint) -> Unit = {}, onZoom: (Int) -> Unit = {}) : MapView(context) {
    private val prefs = context.getSharedPreferences("maps", 0)
    private val density = resources.displayMetrics.density
    private var ground: TileRendererLayer? = null
    private var labels: LabelLayer? = null
    private var shown: List<File>? = null
    private val casing = line(Color.rgb(20, 60, 160), 9f)
    private val road = line(Color.rgb(66, 133, 244), 6f)
    private val lots = LotLayer(density, onTap)
    private val marks = Marks(density) { onLongPress(it) }
    private var drawn: Route? = null
    private var turned = 0f

    init {
        setBuiltInZoomControls(false)
        mapScaleBar.isVisible = false
        setZoomLevelMin(4)
        setZoomLevelMax(20)
        addInputListener(object : InputListener {
            override fun onMoveEvent() = onHandled()
            override fun onZoomEvent() {}
        })
        model.mapViewPosition.addObserver { val zoom = model.mapViewPosition.zoomLevel.toInt(); post { onZoom(zoom) } }
        listOf(lots, casing, road, marks).forEach(::addLayer)
    }

    private fun line(color: Int, width: Float) = Polyline(AndroidGraphicFactory.INSTANCE.createPaint().apply {
        setColor(color); strokeWidth = width * density; setStyle(Style.STROKE)
        setStrokeCap(org.mapsforge.core.graphics.Cap.ROUND); setStrokeJoin(org.mapsforge.core.graphics.Join.ROUND)
    }, AndroidGraphicFactory.INSTANCE)

    val middle: GeoPoint get() = model.mapViewPosition.center.let { GeoPoint(it.latitude, it.longitude) }

    fun show(maps: List<File>) {
        if (maps == shown) return
        val first = shown == null
        shown = maps
        labels?.let { layerManager.layers.remove(it); it.onDestroy() }
        ground?.let { layerManager.layers.remove(it); it.onDestroy(); it.tileCache.destroy() }
        ground = null
        labels = null
        if (maps.isEmpty()) return
        val source = MultiMapDataStore(if (maps.size == 1) MultiMapDataStore.DataPolicy.RETURN_FIRST else MultiMapDataStore.DataPolicy.DEDUPLICATE)
        maps.forEach { source.addMapDataStore(MapFile(it), false, false) }
        val cache = AndroidUtil.createTileCache(context, "tiles", model.displayModel.tileSize, 1f, model.frameBufferModel.overdrawFactor)
        val tiles = AndroidUtil.createTileRendererLayer(cache, model.mapViewPosition, source, MapsforgeThemes.DEFAULT, false, false, true)
        layerManager.layers.add(0, tiles)
        // Names are a layer of their own, so they stay readable when the map is turned and lie on top of the route.
        labels = LabelLayer(AndroidGraphicFactory.INSTANCE, tiles.labelStore).also { layerManager.layers.add(4, it) }
        ground = tiles
        val box = source.boundingBox()
        if (first) prefs.getString("view", null)?.split(' ')?.let { (lat, lon, zoom) ->
            setCenter(LatLong(lat.toDouble(), lon.toDouble())); zoom(zoom.toInt().toByte())
        }
        if (!box.contains(model.mapViewPosition.center)) { setCenter(box.centerPoint); zoom(10) }
    }

    fun draw(from: LotView?, picked: Lot?) {
        if (lots.from === from && lots.picked === picked) return
        lots.from = from; lots.picked = picked
        layerManager.redrawLayers()
    }

    fun mark(fix: Fix?, pin: GeoPoint?, onRoad: GeoPoint?, heading: Double?) {
        val at = onRoad ?: fix?.at
        val way = if (onRoad != null) heading else fix?.heading
        if (marks.at == at && marks.pin == pin && marks.heading == way) return
        marks.at = at; marks.pin = pin; marks.heading = way
        marks.accuracy = if (onRoad == null) fix?.accuracy ?: 0.0 else 0.0
        layerManager.redrawLayers()
    }

    fun draw(route: Route?) {
        if (route === drawn) return
        drawn = route
        val points = route?.points.orEmpty().map { it.onMap() }
        for (line in listOf(casing, road)) { line.clear(); if (points.isNotEmpty()) line.addPoints(points) }
        layerManager.redrawLayers()
    }

    /** Shows all of [points] at once. */
    fun fit(points: List<GeoPoint>) {
        if (points.isEmpty() || width == 0) return
        turn(0f)
        val box = BoundingBox(points.map { it.onMap() })
        setCenter(box.centerPoint)
        zoom(minOf(16, LatLongUtils.zoomForBounds(org.mapsforge.core.model.Dimension((width * 0.85).toInt(), (height * 0.4).toInt()), box, model.displayModel.tileSize).toInt()).toByte())
    }

    fun go(to: GeoPoint, atLeast: Int = 0) {
        setCenter(to.onMap())
        if (model.mapViewPosition.zoomLevel < atLeast) zoom(atLeast.toByte())
    }

    /** Keeps the traveler low on the screen with the road ahead pointing up. */
    fun follow(at: GeoPoint, heading: Double, speed: Double) {
        // Any lower and the turned map would no longer reach the top corners.
        setMapViewCenterY(0.6f)
        turn(-heading.toFloat())
        setCenter(at.onMap())
        val zoom = (if (speed > 24) 15 else if (speed > 13) 16 else 17).toByte()
        if (model.mapViewPosition.zoomLevel != zoom) zoom(zoom)
    }

    /** [card] is whether something covers the lower part of the map. */
    fun northUp(card: Boolean) { setMapViewCenterY(if (card) 0.38f else 0.5f); turn(0f) }

    /** At once: the map library's own way glides there and draws nothing new until it has arrived. */
    private fun zoom(level: Number) = model.mapViewPosition.setZoomLevel(level.toByte(), false)

    private fun turn(degrees: Float) {
        if (degrees == turned) return
        turned = degrees
        rotate(if (degrees == 0f) Rotation.NULL_ROTATION else Rotation(degrees, width * 0.5f, height * 0.5f))
        layerManager.redrawLayers()
    }

    fun close() {
        if (shown?.isNotEmpty() == true) model.mapViewPosition.let { prefs.edit().putString("view", "${it.center.latitude} ${it.center.longitude} ${it.zoomLevel}").apply() }
        destroyAll()
    }
}

/** The pin and the traveler's own place. */
private class Marks(private val density: Float, private val onHold: (GeoPoint) -> Unit) : Layer() {
    @Volatile var at: GeoPoint? = null
    @Volatile var pin: GeoPoint? = null
    @Volatile var heading: Double? = null
    @Volatile var accuracy = 0.0
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(box: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation?) {
        val size = MercatorProjection.getMapSize(zoom, displayModel.tileSize)
        val c = AndroidGraphicFactory.getCanvas(canvas)
        fun place(p: GeoPoint) = (MercatorProjection.longitudeToPixelX(p.lon, size) - topLeft.x).toFloat() to (MercatorProjection.latitudeToPixelY(p.lat, size) - topLeft.y).toFloat()
        pin?.let { p ->
            val (x, y) = place(p)
            c.save()
            // The map may be turned, the pin stays upright.
            c.rotate(-(rotation?.degrees ?: 0f), x, y)
            val r = 10 * density
            fill.color = Color.rgb(200, 40, 40)
            c.drawPath(Path().apply { moveTo(x, y); lineTo(x - r * 0.85f, y - r * 1.8f); lineTo(x + r * 0.85f, y - r * 1.8f); close() }, fill)
            c.drawCircle(x, y - r * 2.2f, r, fill)
            fill.color = Color.WHITE
            c.drawCircle(x, y - r * 2.2f, r * 0.4f, fill)
            c.restore()
        }
        at?.let { p ->
            val (x, y) = place(p)
            val around = (accuracy / MercatorProjection.calculateGroundResolution(p.lat, size)).toFloat()
            if (around > 12 * density) { fill.color = Color.argb(40, 66, 133, 244); c.drawCircle(x, y, around, fill) }
            fill.color = Color.WHITE
            c.drawCircle(x, y, 12 * density, fill)
            fill.color = Color.rgb(30, 100, 230)
            val way = heading
            if (way == null) c.drawCircle(x, y, 8 * density, fill) else {
                c.save()
                c.rotate(way.toFloat(), x, y)
                val r = 9 * density
                c.drawPath(Path().apply { moveTo(x, y - r); lineTo(x + r * 0.75f, y + r * 0.7f); lineTo(x, y + r * 0.3f); lineTo(x - r * 0.75f, y + r * 0.7f); close() }, fill)
                c.restore()
            }
        }
    }

    override fun onLongPress(tapLatLong: LatLong, layerXY: Point?, tapXY: Point?): Boolean {
        onHold(GeoPoint(tapLatLong.latitude, tapLatLong.longitude))
        return true
    }
}
