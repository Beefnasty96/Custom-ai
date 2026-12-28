package app.contained.maps

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.Log
import app.contained.core.GeoPoint
import org.mapsforge.core.graphics.Canvas
import org.mapsforge.core.model.BoundingBox
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.Point
import org.mapsforge.core.model.Rotation
import org.mapsforge.core.util.MercatorProjection
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.layer.Layer

/** Property lines, with the owner's name where there is room for it. */
class LotLayer(private val density: Float, private val onTap: (GeoPoint) -> Unit) : Layer() {
    @Volatile var from: LotView? = null
    @Volatile var picked: Lot? = null
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * density; color = Color.rgb(170, 60, 20) }
    private val chosen = Paint(line).apply { strokeWidth = 3f * density }
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 255, 160, 0) }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10 * density; textAlign = Paint.Align.CENTER; color = Color.rgb(120, 35, 5) }
    private val halo = Paint(name).apply { style = Paint.Style.STROKE; strokeWidth = 3 * density; color = Color.WHITE }

    override fun draw(box: BoundingBox, zoom: Byte, canvas: Canvas, topLeft: Point, rotation: Rotation?) {
        val from = from ?: return
        if (zoom < FROM_ZOOM) return
        val lots = try { from.within(box.minLatitude, box.minLongitude, box.maxLatitude, box.maxLongitude) } catch (e: RuntimeException) { Log.w("Contained", "lots", e); return }
        val size = MercatorProjection.getMapSize(zoom, displayModel.tileSize)
        val c = AndroidGraphicFactory.getCanvas(canvas)
        fun x(lon: Double) = (MercatorProjection.longitudeToPixelX(lon, size) - topLeft.x).toFloat()
        fun y(lat: Double) = (MercatorProjection.latitudeToPixelY(lat, size) - topLeft.y).toFloat()
        fun path(lot: Lot) = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            for (r in lot.rings) { for (i in r.indices step 2) if (i == 0) moveTo(x(r[1]), y(r[0])) else lineTo(x(r[i + 1]), y(r[i])); close() }
        }
        for (lot in lots) c.drawPath(path(lot), line)
        picked?.let { path(it).let { shape -> c.drawPath(shape, tint); c.drawPath(shape, chosen) } }
        if (zoom < NAMES_FROM_ZOOM) return
        val turned = rotation?.degrees ?: 0f
        // Condos share one outline: one name is enough for each place.
        val taken = HashSet<Long>()
        for (lot in lots) {
            if (lot.owner.isEmpty()) continue
            val ring = lot.rings.maxBy { it.size }
            var west = 180.0; var east = -180.0; var south = 90.0; var north = -90.0
            for (i in ring.indices step 2) { south = minOf(south, ring[i]); north = maxOf(north, ring[i]); west = minOf(west, ring[i + 1]); east = maxOf(east, ring[i + 1]) }
            val middle = GeoPoint((south + north) / 2, (west + east) / 2)
            val room = x(east) - x(west)
            if (y(south) - y(north) < 14 * density || room < 40 * density || !app.contained.core.LotShape.inside(lot.rings, middle)) continue
            var words = lot.owner
            val fits = name.breakText(words, true, room * 0.94f, null)
            if (fits < words.length) { if (fits < 8) continue; words = words.take(fits - 1).trimEnd() + "\u2026" }
            val at = x(middle.lon); val up = y(middle.lat)
            if (!taken.add((at / (20 * density)).toLong() * 100_000 + (up / (12 * density)).toLong())) continue
            c.save()
            c.rotate(-turned, at, up)
            c.drawText(words, at, up + 4 * density, halo)
            c.drawText(words, at, up + 4 * density, name)
            c.restore()
        }
    }

    override fun onTap(tapLatLong: LatLong, layerXY: Point?, tapXY: Point?): Boolean {
        if (from == null || displayModel == null) return false
        onTap(GeoPoint(tapLatLong.latitude, tapLatLong.longitude))
        return true
    }

    companion object { const val FROM_ZOOM = 15; const val NAMES_FROM_ZOOM = 17 }
}
