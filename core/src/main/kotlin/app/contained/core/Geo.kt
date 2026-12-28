package app.contained.core

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoPoint(val lat: Double, val lon: Double)

object Geo {
    private const val EARTH = 6_371_008.8
    private fun rad(degrees: Double) = degrees * PI / 180

    fun meters(a: GeoPoint, b: GeoPoint): Double {
        val x = sin(rad(b.lat - a.lat) / 2)
        val y = sin(rad(b.lon - a.lon) / 2)
        return 2 * EARTH * asin(sqrt((x * x + cos(rad(a.lat)) * cos(rad(b.lat)) * y * y).coerceAtMost(1.0)))
    }

    /** Degrees clockwise from north, 0 up to 360. */
    fun bearing(a: GeoPoint, b: GeoPoint): Double {
        val turn = rad(b.lon - a.lon)
        val y = sin(turn) * cos(rad(b.lat))
        val x = cos(rad(a.lat)) * sin(rad(b.lat)) - sin(rad(a.lat)) * cos(rad(b.lat)) * cos(turn)
        return (atan2(y, x) * 180 / PI + 360) % 360
    }

    /** How far apart two headings are, 0 to 180. */
    fun apart(a: Double, b: Double): Double = ((a - b) % 360 + 360).rem(360).let { if (it > 180) 360 - it else it }

    /** The spot on the line from [a] to [b] nearest to [p], as a share of the way from 0 to 1, and how far off [p] is. */
    fun nearest(p: GeoPoint, a: GeoPoint, b: GeoPoint): Pair<Double, Double> {
        val wide = cos(rad(p.lat))
        val bx = (b.lon - a.lon) * wide
        val by = b.lat - a.lat
        val px = (p.lon - a.lon) * wide
        val py = p.lat - a.lat
        val long = bx * bx + by * by
        val t = if (long == 0.0) 0.0 else ((px * bx + py * by) / long).coerceIn(0.0, 1.0)
        return t to meters(p, between(a, b, t))
    }

    fun between(a: GeoPoint, b: GeoPoint, t: Double) = GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)

    /** Reads "40.7128, -74.0060". */
    fun parse(text: String): GeoPoint? {
        val (lat, lon) = Regex("""^\s*(-?\d{1,2}(?:\.\d+)?)\s*[, ]\s*(-?\d{1,3}(?:\.\d+)?)\s*$""").find(text)?.destructured ?: return null
        return GeoPoint(lat.toDouble(), lon.toDouble()).takeIf { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }
    }
}
