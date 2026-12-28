package app.contained

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import app.contained.core.*
import app.contained.maps.*
import java.io.File
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSystemClock

/** A real map of Andorra from 2012, small enough to keep here. (c) OpenStreetMap contributors, ODbL. */
private fun resource(name: String) = File(MapsTest::class.java.getResource("/maps/$name")!!.toURI())
private const val ANDORRA = "europe/andorra"
private val town = GeoPoint(42.5063, 1.5218)

/** Puts the map where a finished download would. */
private fun install(context: Context) {
    val dir = File(context.getExternalFilesDir(null), "maps")
    resource("andorra.map").copyTo(File(dir, "europe_andorra.map"), true)
    resource("E0_N40.rd5").copyTo(File(dir, "roads/E0_N40.rd5"), true)
    context.getSharedPreferences("maps", 0).edit().putString("regions", JSONObject().put(ANDORRA, JSONObject().put("roads", JSONArray(listOf("E0_N40.rd5")))).toString()).commit()
}

private class FakeServer(private val pages: Map<String, String>, private val sizes: Map<String, Long>) : MapServer() {
    override fun text(url: String) = pages.entries.firstOrNull { url.endsWith(it.key) }?.value ?: throw IOException("no $url")
    override fun size(url: String) = sizes.entries.firstOrNull { url.endsWith(it.key) }?.value
    override fun start(url: String, bytes: Int) = resource("andorra.map").inputStream().use { it.readNBytes(bytes) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MapsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) { ShadowLooper.idleMainLooper(); Thread.sleep(10); if (System.nanoTime() > end) fail("Still waiting for $what") }
    }

    @Test fun findsPlacesByName() {
        val file = File(context.filesDir, "andorra.names")
        assertTrue(PlaceIndex.build(resource("andorra.map"), file, { false }) {})
        PlaceIndex(file).use { names ->
            fun find(text: String) = names.find(PlaceWords.search(text), town, 10)
            assertEquals("Canillo" to "town", find("canillo").first().let { it.name to it.kind })
            assertEquals("Avinguda Meritxell" to "Andorra la Vella", find("avinguda meritxell").first().let { it.name to it.near })
            assertEquals("Avinguda Meritxell", find("avinguda meri").first().name)
            assertTrue(find("gas station").all { it.kind == "fuel" } && find("gas station").isNotEmpty())
            assertTrue(find("hotel").take(3).all { it.kind == "hotel" })
            assertTrue(find("zzzz").isEmpty())
        }
        assertFalse(PlaceIndex.build(resource("andorra.map"), File(context.filesDir, "half.names"), { true }) {})
        assertFalse(File(context.filesDir, "half.names").exists())
    }

    @Test fun findsHouseNumbersInTheAddressRecords() = AddressBook(resource("rhode-island.addr")).use { book ->
        val providence = GeoPoint(41.8236, -71.4222)
        val newport = GeoPoint(41.4901, -71.3128)
        fun find(text: String) = book.find(PlaceWords.search(text), providence, 5) { if (it == listOf("newport")) listOf(newport to 15_000.0) else emptyList() }
        // The nearest one comes first, unless a town or ZIP code says which.
        assertTrue(find("100 bellevue ave").first().let { it.kind == "address" && it.meters!! < 3_000 })
        for (text in listOf("100 bellevue ave newport", "100 Bellevue Avenue, Newport, RI", "100 bellevue ave, 02840")) {
            val place = find(text).first()
            assertEquals("100 Bellevue Avenue" to "address", place.name to place.kind)
            assertTrue(text, Geo.meters(place.at, newport) < 1_500)
        }
        // A direction can be left out, and a letter doesn't have to be in the records.
        assertEquals("834B West Beach Road" to "address", find("834b beach rd").first().let { it.name to it.kind })
        assertEquals("50 4th Street" to "about here, by number 51", find("50 fourth st").first().let { it.name to it.kind })
        assertTrue(find("50 4th st").any { it.kind == "about here, by the numbers on this block" })
        assertEquals("12 Saint Marys Road", find("12 st mary's").first().name)
        assertTrue(find("99999 bellevue ave").isEmpty() && find("5 zzzz st").isEmpty() && find("bellevue ave").isEmpty())
        assertTrue(AddressBook.sound(resource("rhode-island.addr")) && !AddressBook.sound(resource("andorra.map")))
    }

    @Test fun addsAddressesToAMapFromBefore() {
        val path = "north-america/us/rhode-island"
        File(context.getExternalFilesDir(null), "maps").let { dir -> resource("andorra.map").copyTo(File(dir, "north-america_us_rhode-island.map"), true) }
        context.getSharedPreferences("maps", 0).edit().putString("regions", JSONObject().put(path, JSONObject().put("roads", JSONArray())).toString()).commit()
        val store = MapStore(context, FakeServer(emptyMap(), mapOf("us/rhode-island.map" to 1L, "us/rhode-island.addr" to 2_400_000L)))
        val region = store.regions().single()
        assertTrue(store.lacksAddresses(region))
        assertEquals(listOf("addresses/rhode-island.addr"), store.plan(region).files.map { it.name })
        val file = resource("rhode-island.addr").copyTo(File(context.getExternalFilesDir(null), "maps/addresses/rhode-island.addr"), true)
        assertFalse(store.lacksAddresses(region))
        assertEquals(file, store.addresses(region))
        store.delete(region)
        assertFalse(file.exists())
    }

    @Test fun plansRoutesForEachWayOfTraveling() {
        val roads = resource("andorra.map").parentFile!!
        MapReader(listOf(resource("andorra.map"))).use { reader ->
            val planner = RoutePlanner(context, roads)
            val encamp = GeoPoint(42.5363, 1.5828)
            val car = planner.plan(town, encamp, Travel.CAR, reader)
            assertEquals(6_800.0, car.meters, 1_500.0)
            assertTrue(car.turns.any { it.street == "CG-2" })
            assertEquals(TurnKind.ARRIVE, car.turns.last().kind)
            val bike = planner.plan(town, encamp, Travel.BIKE, reader)
            val foot = planner.plan(town, encamp, Travel.FOOT, reader)
            assertTrue(foot.seconds.last() > bike.seconds.last() && bike.seconds.last() > car.seconds.last())
            val far = assertThrows(UnreadableDocument::class.java) { planner.plan(town, GeoPoint(48.85, 2.35), Travel.CAR, reader) }
            assertTrue("aren't on this phone" in far.message!!)
        }
    }

    @Test fun asksForTheMapAndTheRoadsUnderIt() {
        val store = MapStore(context, FakeServer(
            mapOf("v5/europe/" to """<a href="andorra.map">andorra.map</a></td><td>2026-09-25 14:21</td><td> 2.0M</td>"""),
            mapOf("andorra.map" to 2_000_000L, "E0_N40.rd5" to 50_000_000L)))
        val region = store.list("europe").single()
        assertEquals("Andorra", region.name)
        // No outline on the server, so the map file's own corners decide.
        val plan = store.plan(region)
        assertEquals(listOf("europe_andorra.map", "roads/E0_N40.rd5"), plan.files.map { it.name })
        assertEquals(52_000_000L, plan.bytes)
        store.start(plan)
        assertFalse(store.ready(region))
        assertTrue(store.broken().isEmpty())
        store.delete(region)
        assertTrue(store.regions().isEmpty())
        assertThrows(IOException::class.java) { store.list("asia") }
    }

    @Test fun guidesADriveAndFindsANewWayAfterAWrongTurn() {
        install(context)
        val scope = CoroutineScope(Dispatchers.Default)
        val maps = MapsModel(context, scope)
        val said = mutableListOf<String>()
        maps.speaker = { said += it }
        scope.launch(Dispatchers.Main) { maps.refresh() }
        until("the names") { maps.maps.size == 1 && File(context.filesDir, "map-names/europe_andorra.names").exists() && maps.indexing == null }
        maps.moved(Fix(town, null, 0.0, 5.0))
        maps.search("canillo")
        until("the search") { maps.results?.isNotEmpty() == true }
        maps.choose(maps.results!!.first())
        maps.directions(Travel.CAR)
        until("the route") { maps.route != null }
        val first = maps.route!!
        maps.begin()
        fun drive(route: Route, from: Double, to: Double) {
            var at = from
            while (at < to) {
                val i = route.along.indexOfLast { it <= at }.coerceAtMost(route.points.size - 2)
                val a = route.points[i]; val b = route.points[i + 1]
                val share = (at - route.along[i]) / (route.along[i + 1] - route.along[i]).coerceAtLeast(0.01)
                maps.moved(Fix(Geo.between(a, b, share), Geo.bearing(a, b), 14.0, 6.0))
                at += 14
            }
        }
        drive(first, 0.0, 2_000.0)
        assertTrue(said.first().contains("miles, about"))
        assertFalse(maps.progress!!.offRoute)
        // Another road entirely: north toward La Massana.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        val wrong = GeoPoint(42.5300, 1.5180)
        repeat(6) { maps.moved(Fix(GeoPoint(wrong.lat + it * 0.0001, wrong.lon), 0.0, 14.0, 6.0)) }
        until("a new route") { maps.route !== first && !maps.planning }
        assertTrue("New route." in said)
        val second = maps.route!!
        assertTrue(Geo.meters(second.points.first(), wrong) < 400)
        drive(second, 0.0, second.meters)
        assertEquals("You have arrived.", said.last())
        assertEquals(said.count { it == "You have arrived." }, 1)
        maps.end()
        assertFalse(maps.navigating)
        maps.delete(maps.regions.single())
        until("the map to go") { maps.regions.isEmpty() }
        assertFalse(File(context.getExternalFilesDir(null), "maps/roads/E0_N40.rd5").exists())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w384dp-h824dp-xhdpi")
class MapsScreenTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private fun until(done: () -> Boolean) = rule.waitUntil(20_000) { ShadowLooper.idleMainLooper(); done() }

    @Test fun offersMapsThenSearchesTheOneOnThePhone() {
        val app = rule.activity.application as ContainedApp
        rule.onNodeWithText("Maps").performClick()
        rule.onNodeWithText("Maps on this phone").assertIsDisplayed()
        install(app)
        until { app.maps.maps.isNotEmpty() && app.maps.indexing == null && File(app.filesDir, "map-names/europe_andorra.names").exists() }
        app.maps.moved(Fix(town, null, 0.0, 5.0))
        rule.onNode(hasText("Search a place or address")).performTextInput("encamp")
        until { app.maps.results?.isNotEmpty() == true }
        rule.onNode(hasText("Encamp") and hasText("Town", substring = true)).performClick()
        rule.onNodeWithText("Drive").performClick()
        until { app.maps.route != null }
        rule.onNodeWithText("Start").performClick()
        rule.onNodeWithText("Stop").assertIsDisplayed().performClick()
        assertFalse(app.maps.navigating)
    }
}
