package app.contained.core

import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToLong

/** The outlines of a piece of land. A ring has latitude and longitude taking turns. */
object LotShape {
    private const val UNIT = 1e6

    /** Each point as its difference from the one before, which takes a few bytes instead of sixteen. */
    fun pack(rings: List<DoubleArray>): ByteArray {
        val out = ByteArrayOutputStream()
        fun plain(value: Long) { var v = value; while (v > 127) { out.write((v and 127 or 128).toInt()); v = v ushr 7 }; out.write(v.toInt()) }
        fun signed(value: Long) = plain((value shl 1) xor (value shr 63))
        val last = LongArray(2)
        plain(rings.size.toLong())
        for (ring in rings) {
            plain(ring.size / 2L)
            for (i in ring.indices) { val v = (ring[i] * UNIT).roundToLong(); signed(v - last[i % 2]); last[i % 2] = v }
        }
        return out.toByteArray()
    }

    fun unpack(data: ByteArray): List<DoubleArray> {
        var at = 0
        fun plain(): Long { var v = 0L; var shift = 0; while (true) { val b = data[at++].toLong(); v = v or ((b and 127) shl shift); if (b >= 0) return v; shift += 7 } }
        fun signed() = plain().let { (it ushr 1) xor -(it and 1) }
        val last = LongArray(2)
        return List(plain().toInt()) { DoubleArray(plain().toInt() * 2) { i -> last[i % 2] += signed(); last[i % 2] / UNIT } }
    }

    fun cells(south: Double, west: Double, north: Double, east: Double): List<Long> =
        (row(south)..row(north)).flatMap { y -> (row(west)..row(east)).map { x -> y * 100_000 + x } }

    fun cells(rings: List<DoubleArray>): List<Long> {
        val lats = rings.flatMap { r -> r.filterIndexed { i, _ -> i % 2 == 0 } }
        val lons = rings.flatMap { r -> r.filterIndexed { i, _ -> i % 2 == 1 } }
        return if (lats.isEmpty()) emptyList() else cells(lats.min(), lons.min(), lats.max(), lons.max())
    }

    private fun row(degrees: Double) = floor(degrees * 100).toLong()

    /** Whether [p] is inside. A ring inside another one is a hole. */
    fun inside(rings: List<DoubleArray>, p: GeoPoint): Boolean {
        var within = false
        for (r in rings) {
            var j = r.size - 2
            for (i in r.indices step 2) {
                if ((r[i] > p.lat) != (r[j] > p.lat) && p.lon < (r[j + 1] - r[i + 1]) * (p.lat - r[i]) / (r[j] - r[i]) + r[i + 1]) within = !within
                j = i
            }
        }
        return within
    }

    fun acres(rings: List<DoubleArray>): Double {
        val lat = rings.firstOrNull()?.firstOrNull() ?: return 0.0
        val high = 111_132.0
        val wide = 111_320.0 * cos(Math.toRadians(lat))
        // Outer rings and holes turn opposite ways, so their areas cancel out.
        return abs(rings.sumOf { r ->
            var sum = 0.0
            var j = r.size - 2
            for (i in r.indices step 2) { sum += (r[j + 1] - r[1]) * (r[i] - r[0]) - (r[i + 1] - r[1]) * (r[j] - r[0]); j = i }
            sum / 2
        }) * high * wide / 4_046.856
    }
}
