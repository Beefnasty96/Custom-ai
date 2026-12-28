package app.contained.maps

import android.content.Context
import app.contained.core.Geo
import app.contained.core.GeoPoint
import app.contained.core.MapRegions
import app.contained.core.Route
import app.contained.core.RouteTurn
import app.contained.core.TurnKind
import app.contained.core.UnreadableDocument
import btools.router.Directions
import java.io.File

enum class Travel(val label: String, val profile: String) { CAR("Drive", "car.brf"), BIKE("Bike", "bike.brf"), FOOT("Walk", "foot.brf") }

/** Plans routes on the phone from the downloaded road files. */
class RoutePlanner(private val context: Context, private val roads: File) {
    private val profiles by lazy {
        File(context.filesDir, "routing").apply {
            mkdirs()
            for (name in context.assets.list("routing").orEmpty()) context.assets.open("routing/$name").use { from -> File(this, name).outputStream().use(from::copyTo) }
        }
    }
    @Volatile private var search: Directions.Search? = null

    fun stop() { search?.stop() }

    /** [heading] is the way the traveler is going, so a new route on the move doesn't begin with a U-turn. */
    @Synchronized fun plan(from: GeoPoint, to: GeoPoint, travel: Travel, names: MapReader, heading: Double? = null): Route {
        for (end in listOf(from, to)) {
            if (!File(roads, MapRegions.roadFile(end)).exists()) throw UnreadableDocument(
                if (end == from) "The roads around your start aren't on this phone. Download the map for that area first."
                else "The roads around that place aren't on this phone. Download the map for that area first.")
        }
        fun search(heading: Int): Directions {
            val s = Directions.Search(roads, File(profiles, travel.profile), doubleArrayOf(from.lat, from.lon, to.lat, to.lon), heading, 128)
            search = s
            return try { s.run(LONGEST_MS) } finally { search = null }
        }
        val found = try {
            // A search that has to leave the way the car points can fail where turning round is the only way on.
            try { search(heading?.toInt() ?: -1) } catch (e: IllegalStateException) { if (heading == null || "terminated" in e.message.orEmpty()) throw e; search(-1) }
        } catch (e: IllegalStateException) {
            val why = e.message.orEmpty()
            throw UnreadableDocument(when {
                "timeout" in why || "memory" in why -> "That's too far to plan on the phone in one go. Pick somewhere along the way first."
                "not mapped" in why || "island" in why -> "There's no road on the map close enough to one end of that trip."
                "lookup version" in why -> "The road files don't match this version of the app. Delete the map and download it again."
                else -> "No way there was found with the roads on this phone."
            })
        }
        val points = found.lat.indices.map { GeoPoint(found.lat[it], found.lon[it]) }
        val turns = found.turns.mapNotNull { (at, command, exit) -> TurnKind.of(command)?.let { RouteTurn(it, at, exit) } }
        return Namer(Route(points, found.time, found.limit, emptyList()), found.road, names).run { Route(points, found.time, found.limit, highway(turns.mapNotNull(::named))) }
    }

    /** Gives turns the names on the map, and adds what BRouter leaves out on highways. */
    private class Namer(private val route: Route, private val road: IntArray, private val names: MapReader) {
        private val last = route.points.lastIndex

        /** The road's name so many meters along the route. */
        private fun road(along: Double): String {
            val (a, b, share) = spot(along)
            return names.road(Geo.between(a, b, share), Geo.bearing(a, b))
        }

        private fun spot(along: Double): Triple<GeoPoint, GeoPoint, Double> {
            val i = route.along.binarySearch(along).let { if (it < 0) -it - 1 else it }.coerceIn(1, last)
            val share = ((along - route.along[i - 1]) / (route.along[i] - route.along[i - 1]).coerceAtLeast(0.1)).coerceIn(0.0, 1.0)
            return Triple(route.points[i - 1], route.points[i], share)
        }

        /** Null for a bend that only looks like a turn, because the road goes on under the same name. */
        fun named(turn: RouteTurn): RouteTurn? {
            if (turn.at !in 1 until last) return null
            val at = route.along[turn.at]
            val before = road(at - minOf(10.0, (at - route.along[turn.at - 1]) / 2))
            // Past a roundabout's own circle, or just past a corner, the road is the one being turned onto.
            val after = if (road[turn.at + 1] == Directions.RAMP) beyondRamp(turn.at + 1) else road(at + if (turn.kind == TurnKind.ROUNDABOUT) 60 else 20)
            val same = after.isNotEmpty() && after == before
            if (same && turn.kind in setOf(TurnKind.STRAIGHT, TurnKind.SLIGHT_LEFT, TurnKind.SLIGHT_RIGHT)) return null
            return turn.copy(street = after, stay = same)
        }

        private fun rampEnd(from: Int): Int { var i = from; while (i < last && road[i + 1] == Directions.RAMP) i++; return i }
        private fun beyondRamp(from: Int) = rampEnd(from).let { if (it >= last) "" else road(route.along[it] + 40).ifEmpty { road(route.along[it] + 150) } }

        /** Which side to keep to when the road called [left] goes its own way at this point. */
        private fun side(at: Double, left: String): Int {
            val (a, b, share) = spot(at + 150)
            return if (left.isEmpty()) 0 else -names.side(Geo.between(a, b, share), Geo.bearing(a, b), left)
        }

        fun highway(turns: List<RouteTurn>): List<RouteTurn> {
            val added = mutableListOf<RouteTurn>()
            for (i in 1 until last) {
                if (road[i + 1] != Directions.RAMP || road[i] == Directions.RAMP) continue
                val leaving = road[i] == Directions.MOTORWAY || road[i] == Directions.TRUNK
                // A slip lane at a crossing is part of the turn there.
                if (route.along[rampEnd(i + 1)] - route.along[i] < 120) continue
                val side = side(route.along[i], road(route.along[i] - 15))
                val kind = when {
                    leaving -> if (side < 0) TurnKind.EXIT_LEFT else if (side > 0) TurnKind.EXIT_RIGHT else TurnKind.EXIT
                    else -> if (side < 0) TurnKind.RAMP_LEFT else if (side > 0) TurnKind.RAMP_RIGHT else TurnKind.RAMP
                }
                added += RouteTurn(kind, i, street = beyondRamp(i + 1))
            }
            added += forks()
            val real = setOf(TurnKind.LEFT, TurnKind.RIGHT, TurnKind.SHARP_LEFT, TurnKind.SHARP_RIGHT, TurnKind.U_TURN, TurnKind.ROUNDABOUT)
            fun near(a: RouteTurn, b: RouteTurn) = Math.abs(route.along[a.at] - route.along[b.at]) < 60
            val fresh = added.filter { mine -> turns.none { it.kind in real && near(it, mine) } }
            return (turns.filter { theirs -> theirs.kind in real || fresh.none { near(it, theirs) } } + fresh).sortedBy { it.at }
        }

        /** Places where a highway splits and the route follows the part with another number. */
        private fun forks(): List<RouteTurn> {
            val found = mutableListOf<RouteTurn>()
            var before = ""
            var beforeAt = 0.0
            var at = 100.0
            while (at < route.meters) {
                val i = route.along.binarySearch(at).let { if (it < 0) -it - 1 else it }.coerceIn(1, last)
                if (road[i] != Directions.MOTORWAY) { before = ""; at = maxOf(at + STEP, route.along[i]); continue }
                val now = road(at)
                if (now.isNotEmpty()) {
                    if (before.isNotEmpty() && now != before && road(at + 150) == now) {
                        var low = beforeAt
                        var high = at
                        while (high - low > 20) { val half = (low + high) / 2; if (road(half) == before) low = half else high = half }
                        val side = side(high, before)
                        val node = route.along.binarySearch(high).let { if (it < 0) -it - 1 else it }.coerceIn(1, last - 1)
                        if (side != 0) found += RouteTurn(if (side < 0) TurnKind.KEEP_LEFT else TurnKind.KEEP_RIGHT, node, street = now)
                    }
                    before = now
                    beforeAt = at
                }
                at += STEP
            }
            return found
        }

        private companion object { const val STEP = 300.0 }
    }

    private companion object { const val LONGEST_MS = 120_000L }
}
