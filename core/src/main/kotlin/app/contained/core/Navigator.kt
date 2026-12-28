package app.contained.core

import kotlin.math.max
import kotlin.math.roundToInt

enum class TurnKind(val words: String, val arrow: String) {
    STRAIGHT("continue straight", "\u2191"),
    LEFT("turn left", "\u2190"), SLIGHT_LEFT("bear left", "\u2196"), SHARP_LEFT("make a sharp left", "\u2199"), KEEP_LEFT("keep left", "\u2196"),
    RIGHT("turn right", "\u2192"), SLIGHT_RIGHT("bear right", "\u2197"), SHARP_RIGHT("make a sharp right", "\u2198"), KEEP_RIGHT("keep right", "\u2197"),
    U_TURN("make a U-turn", "\u21B6"), ROUNDABOUT("enter the roundabout", "\u21BB"),
    EXIT_LEFT("take the exit on the left", "\u2196"), EXIT_RIGHT("take the exit on the right", "\u2197"), EXIT("take the exit", "\u2197"),
    RAMP_LEFT("take the ramp on the left", "\u2196"), RAMP_RIGHT("take the ramp on the right", "\u2197"), RAMP("take the ramp", "\u2191"),
    ARRIVE("you will arrive", "\u2691");

    companion object {
        /** From BRouter's numbers. Null for the ones that aren't turns. */
        fun of(command: Int) = when (command) {
            1 -> STRAIGHT
            2 -> LEFT; 3 -> SLIGHT_LEFT; 4 -> SHARP_LEFT
            5 -> RIGHT; 6 -> SLIGHT_RIGHT; 7 -> SHARP_RIGHT
            8 -> KEEP_LEFT; 9 -> KEEP_RIGHT
            10, 11, 15 -> U_TURN
            13, 14 -> ROUNDABOUT
            17 -> EXIT_LEFT; 18 -> EXIT_RIGHT
            else -> null
        }
    }
}

/** [at] is the index of the route's point where the turn is, [street] the road it leads onto, or the one to [stay] on. */
data class RouteTurn(val kind: TurnKind, val at: Int, val exit: Int = 0, val street: String = "", val stay: Boolean = false) {
    val words: String get() {
        val what = if (kind == TurnKind.ROUNDABOUT && exit > 0) "take exit $exit at the roundabout" else kind.words
        return if (street.isEmpty() || kind == TurnKind.ARRIVE) what else "$what ${if (stay) "to stay on" else if (kind == TurnKind.STRAIGHT) "on" else "onto"} $street"
    }
}

/** [seconds] and [limits] go with [points]: the time to each point, and the speed limit on the way there in km/h or 0. */
class Route(val points: List<GeoPoint>, val seconds: FloatArray, val limits: IntArray, turns: List<RouteTurn>) {
    /** Always ends with the arrival. */
    val turns = turns.filter { it.at in 1 until points.lastIndex } + RouteTurn(TurnKind.ARRIVE, points.lastIndex)
    val along = DoubleArray(points.size).also { for (i in 1 until points.size) it[i] = it[i - 1] + Geo.meters(points[i - 1], points[i]) }
    val meters: Double get() = along.last()
}

/** Distances the way people say them. */
class Distances(val miles: Boolean) {
    fun short(meters: Double): String = if (miles) {
        val feet = meters * FEET
        if (feet < 950) "${step(feet)} ft" else tenths(meters / MILE) + " mi"
    } else if (meters < 950) "${step(meters)} m" else tenths(meters / 1000) + " km"

    fun spoken(meters: Double): String = if (miles) {
        val feet = meters * FEET
        val far = meters / MILE
        when {
            feet < 950 -> "${step(feet)} feet"
            far < 0.38 -> "a quarter mile"
            far < 0.63 -> "half a mile"
            far < 0.88 -> "three quarters of a mile"
            else -> whole(far, "mile")
        }
    } else if (meters < 950) "${step(meters)} meters" else whole(meters / 1000, "kilometer")

    fun speed(metersPerSecond: Double) = (metersPerSecond * if (miles) 3600 / MILE else 3.6).roundToInt()

    /** A limit as BRouter files it. In miles its groups stand for round numbers of miles per hour. */
    fun limit(kmh: Int): Int = if (miles) MPH[kmh] ?: 0 else kmh

    val speedUnit get() = if (miles) "mph" else "km/h"

    private fun step(n: Double) = if (n < 100) max(10, (n / 10).roundToInt() * 10) else (n / 50).roundToInt() * 50
    private fun tenths(n: Double) = if (n < 10) "%.1f".format(java.util.Locale.ROOT, n) else "${n.roundToInt()}"
    private fun whole(n: Double, unit: String): String {
        val tenth = (n * 10).roundToInt()
        return if (tenth == 10) "1 $unit" else if (n < 3 && tenth % 10 != 0) "${tenth / 10}.${tenth % 10} ${unit}s" else "${n.roundToInt()} ${unit}s"
    }

    companion object {
        const val MILE = 1609.344
        private const val FEET = 3.28084
        private val MPH = mapOf(10 to 5, 20 to 10, 25 to 15, 30 to 20, 40 to 25, 50 to 30, 60 to 35, 65 to 40, 70 to 45, 80 to 50, 90 to 55,
            100 to 60, 105 to 65, 110 to 70, 120 to 75, 130 to 80)

        fun time(seconds: Double): String {
            val minutes = max(1, (seconds / 60).roundToInt())
            return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${minutes % 60} min"
        }

        fun spokenTime(seconds: Double): String {
            val minutes = max(1, (seconds / 60).roundToInt())
            fun count(n: Int, unit: String) = if (n == 1) "1 $unit" else "$n ${unit}s"
            return if (minutes < 60) count(minutes, "minute") else count(minutes / 60, "hour") + if (minutes % 60 == 0) "" else " and " + count(minutes % 60, "minute")
        }
    }
}

/** Where the traveler is on the route. [say] is something to speak now. */
class Progress(
    val at: GeoPoint, val heading: Double, val metersLeft: Double, val secondsLeft: Double,
    val turn: RouteTurn, val toTurn: Double, val after: RouteTurn?, val limit: Int,
    val offRoute: Boolean, val arrived: Boolean, val say: String?,
)

/** Follows a route from one position to the next, and decides what to say when. */
class Navigator(val route: Route, private val distances: Distances, private val walking: Boolean = false) {
    private var segment = 0
    private var done = 0.0
    private var strays = 0
    private var started = false
    /** How many of the warnings for each turn have been given: 1 far, 2 near, 3 now. */
    private val given = IntArray(route.turns.size)
    private var arrived = false
    private var lastTurn = 0
    private var lastDistance = ""

    fun update(p: GeoPoint, speed: Double, accuracy: Double): Progress {
        // Near the last known spot first, so a road that is used twice doesn't make the position jump.
        var spot = search(p, max(0.0, done - 60), done + max(400.0, speed * 20))
        val reach = max(35.0, accuracy * 1.5).coerceAtMost(100.0)
        if (!started || spot.off > reach) search(p, 0.0, route.meters).let { if (it.off < spot.off - 15 || !started) spot = it }
        if (spot.off <= reach) { strays = 0; segment = spot.segment; done = spot.along } else strays++
        val offRoute = strays >= STRAYS

        val i = route.turns.indexOfFirst { route.along[it.at] > done + PASSED }.let { if (it < 0) route.turns.lastIndex else it }
        val turn = route.turns[i]
        val toTurn = max(0.0, route.along[turn.at] - done)
        val after = route.turns.getOrNull(i + 1)
        val left = max(0.0, route.meters - done)
        val end = Geo.meters(p, route.points.last())
        val from = route.points[segment]
        val to = route.points[segment + 1]
        val share = ((done - route.along[segment]) / (route.along[segment + 1] - route.along[segment]).coerceAtLeast(0.01)).coerceIn(0.0, 1.0)
        val now = route.seconds[segment] + (route.seconds[segment + 1] - route.seconds[segment]) * share

        val say = when {
            arrived -> null
            offRoute -> null
            left < ARRIVED || (left < 60 && end < ARRIVED) -> { arrived = true; "You have arrived." }
            else -> words(i, turn, toTurn, after, speed)
        }
        started = true
        lastTurn = i
        return Progress(if (offRoute || strays > 0) p else Geo.between(from, to, share), Geo.bearing(from, to), left, max(0.0, route.seconds.last() - now),
            turn, toTurn, after, route.limits[segment + 1], offRoute, arrived, say)
    }

    private fun words(i: Int, turn: RouteTurn, toTurn: Double, after: RouteTurn?, speed: Double): String? {
        val near = if (walking) 60.0 else max(180.0, speed * 22)
        val now = if (walking) 15.0 else max(35.0, speed * 5.5)
        val far = if (walking) 0.0 else if (speed > 22) 1800.0 else 800.0
        val stage = when { toTurn <= now -> 3; toTurn <= near -> 2; toTurn <= far -> 1; else -> 0 }
        val fresh = !started || i != lastTurn
        if (stage <= given[i] && !(fresh && stage == 0)) return null
        given[i] = max(given[i], stage)
        val distance = distances.spoken(toTurn)
        if (stage == 2 && i == lastTurn && distance == lastDistance) return null
        lastDistance = distance
        // Said together when there is no time to say it later.
        val then = after?.takeIf { stage >= 2 && it.kind != TurnKind.ARRIVE && route.along[it.at] - route.along[turn.at] < if (walking) 25.0 else 140.0 }
            ?.let { ", then ${it.words}" }.orEmpty()
        val opening = if (!started) "${distances.spoken(route.meters)}, about ${Distances.spokenTime(route.seconds.last().toDouble())}. ".replaceFirstChar(Char::uppercase) else ""
        return opening + when (stage) {
            3 -> if (turn.kind == TurnKind.ARRIVE) "Your destination is just ahead." else (turn.words + then).replaceFirstChar(Char::uppercase) + "."
            0 -> if (toTurn < far * 2 && started) return null else "Continue for ${distances.spoken(toTurn)}."
            else -> "In $distance, ${turn.words}$then."
        }
    }

    private class Spot(val segment: Int, val along: Double, val off: Double)

    private fun search(p: GeoPoint, from: Double, to: Double): Spot {
        var best = Spot(segment, done, Double.MAX_VALUE)
        var i = if (from <= 0) 0 else (route.along.binarySearch(from).let { if (it < 0) -it - 2 else it }).coerceIn(0, route.points.size - 2)
        while (i < route.points.size - 1 && route.along[i] <= to) {
            val (t, off) = Geo.nearest(p, route.points[i], route.points[i + 1])
            if (off < best.off) best = Spot(i, route.along[i] + (route.along[i + 1] - route.along[i]) * t, off)
            i++
        }
        return best
    }

    private companion object {
        const val STRAYS = 4
        const val PASSED = 8.0
        const val ARRIVED = 25.0
    }
}
