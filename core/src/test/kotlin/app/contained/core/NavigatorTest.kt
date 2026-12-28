package app.contained.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavigatorTest {
    private val miles = Distances(true)
    /** About 111 m of latitude and 83 m of longitude to a thousandth of a degree. */
    private fun p(north: Int, east: Int) = GeoPoint(41.8 + north / 1000.0, -71.4 + east / 1000.0)

    /** North for 3.3 km, right for 1.6 km, then left at once for 1.1 km. */
    private val route = Route(listOf(p(0, 0), p(10, 0), p(30, 0), p(30, 20), p(31, 20), p(41, 20)), floatArrayOf(0f, 60f, 180f, 280f, 288f, 370f),
        intArrayOf(0, 90, 90, 50, 50, 50), listOf(RouteTurn(TurnKind.RIGHT, 2, street = "Hope Street"), RouteTurn(TurnKind.LEFT, 3, street = "Main Street"), RouteTurn(TurnKind.SLIGHT_RIGHT, 4)))

    private fun drive(nav: Navigator, from: Double, to: Double, off: Double = 0.0, step: Double = 15.0): List<Progress> {
        val seen = mutableListOf<Progress>()
        var at = from
        while (at <= to) {
            val i = route.along.indexOfLast { it <= at }.coerceAtMost(route.points.size - 2)
            val spot = Geo.between(route.points[i], route.points[i + 1], (at - route.along[i]) / (route.along[i + 1] - route.along[i]))
            seen += nav.update(GeoPoint(spot.lat, spot.lon + off), 15.0, 5.0)
            at += step
        }
        return seen
    }

    @Test fun speaksEachTurnInTimeAndArrives() {
        val seen = drive(Navigator(route, miles), 0.0, route.meters)
        assertEquals(listOf(
            "4 miles, about 6 minutes. Continue for 2.1 miles.",
            "In half a mile, turn right onto Hope Street.",
            "In 1000 feet, turn right onto Hope Street.",
            "Turn right onto Hope Street.",
            "Continue for 1 mile.",
            "In half a mile, turn left onto Main Street.",
            "In 1000 feet, turn left onto Main Street, then bear right.",
            "Turn left onto Main Street, then bear right.",
        ), seen.mapNotNull { it.say }.take(8).map { it.replace("a quarter mile", "1000 feet") })
        assertEquals("You have arrived.", seen.mapNotNull { it.say }.last())
        assertTrue(seen.last().arrived)
        assertTrue(seen.zipWithNext().all { (a, b) -> b.metersLeft <= a.metersLeft && b.secondsLeft <= a.secondsLeft })
    }

    @Test fun noticesLeavingTheRouteButNotASingleBadFix() {
        val nav = Navigator(route, miles)
        drive(nav, 0.0, 500.0)
        assertTrue(!nav.update(p(5, 3), 15.0, 5.0).offRoute)
        assertTrue(!drive(nav, 520.0, 700.0).last().offRoute)
        val away = drive(nav, 700.0, 800.0, off = 0.003)
        assertTrue(away.last().offRoute)
        assertNull(away.last().say)
        // Coming back on the road picks the route up again.
        assertTrue(!drive(nav, 900.0, 930.0).last().offRoute)
    }

    @Test fun saysDistancesLikePeopleDo() {
        assertEquals(listOf("150 ft", "0.5 mi", "12 mi"), listOf(46.0, 800.0, 19_500.0).map(miles::short))
        assertEquals(listOf("500 feet", "half a mile", "1.5 miles", "7 miles"), listOf(152.0, 800.0, 2_414.0, 11_265.0).map(miles::spoken))
        assertEquals(listOf("50 m", "3.2 km"), listOf(46.0, 3_200.0).map(Distances(false)::short))
        assertEquals("1 hour and 5 minutes", Distances.spokenTime(3_900.0))
        assertEquals(55, miles.limit(90))
    }
}

class MapRegionsTest {
    @Test fun readsBothServersFolderListings() {
        val html = """
            <tr><td valign="top"><img src="/icons/back.gif" alt="[PARENTDIR]"></td><td><a href="/pub/maps/v5/">Parent Directory</a></td><td>&nbsp;</td></tr>
            <tr><th><a href="?C=N;O=D">Name</a></th></tr>
            <tr><td valign="top"><img src="/icons/folder.gif" alt="[DIR]"></td><td><a href="canada/">canada/</a></td><td align="right">2026-12-15 04:28  </td><td align="right">  - </td></tr>
            <tr><td><img alt="[   ]"></td><td><a href="district-of-columbia.map">district-of-columbia..&gt;</a></td><td align="right">2026-09-13 22:27  </td><td align="right"> 12M</td></tr>
            <tr><td><img alt="[   ]"></td><td><a href="us-virgin-islands.map">us-virgin-islands.map</a>  </td><td align="right">2026-09-26 09:34  </td><td align="right">3.0M</td></tr>
        """.trimIndent()
        val found = MapRegions.parseListing(html, "north-america/us")
        assertEquals(listOf("Canada", "District of Columbia", "US Virgin Islands"), found.map { it.name })
        assertEquals(listOf(true, false, false), found.map { it.isFolder })
        assertEquals(12L shl 20, found[1].bytes)
        assertEquals("2026-09-13", found[1].date)
        assertEquals("north-america/us/district-of-columbia", found[1].path)
    }

    @Test fun picksTheRoadFilesUnderAnOutline() {
        val rhodeIsland = MapRegions.parseOutline("none\n1\n   -7.183236E+01   4.137133E+01\n   -7.112E+01   4.15E+01\n   -7.13E+01   4.202E+01\n   -7.18E+01   4.202E+01\nEND\nEND\n")
        assertEquals(listOf("W75_N40.rd5"), MapRegions.roadFiles(rhodeIsland))
        // Big enough to hold whole blocks, and across the equator and the prime meridian.
        val square = listOf(GeoPoint(-6.0, -6.0), GeoPoint(-6.0, 6.0), GeoPoint(6.0, 6.0), GeoPoint(6.0, -6.0))
        assertEquals(16, MapRegions.roadFiles(listOf(square)).size)
        assertTrue("W5_S5.rd5" in MapRegions.roadFiles(listOf(square)))
        assertEquals("E0_N40.rd5", MapRegions.roadFile(GeoPoint(42.5, 1.5)))
    }

    @Test fun understandsHowPeopleTypeAddresses() {
        assertEquals(listOf("north", "main", "street"), PlaceWords.of("N. Main St"))
        assertEquals(listOf("saint", "marys", "street"), PlaceWords.of("St Mary's St"))
        assertEquals(PlaceWords.Search("100", listOf("bellevue", "avenue", "newport"), 2840), PlaceWords.search("100 Bellevue Ave, Newport, RI 02840"))
        assertEquals(listOf("bellevue", "avenue") to listOf("newport"), PlaceWords.search("100 Bellevue Ave, Newport").withTown.first())
        assertEquals(PlaceWords.Search("147-20", listOf("jamaica", "avenue")), PlaceWords.search("147-20 Jamaica Ave"))
        assertEquals("w243n2387", PlaceWords.search("W243N2387 Deer Park Dr").house)
        assertEquals(listOf(14720, 147), StreetWords.numbers("147-20"))
        assertEquals(listOf(2432387), StreetWords.numbers("w243n2387"))
        assertEquals(listOf(12), StreetWords.numbers("12b"))
        assertEquals("5 avenue", StreetWords.key(PlaceWords.of("Fifth Ave")))
        assertEquals(StreetWords.key(PlaceWords.of("N Saint Marys St")), StreetWords.key(PlaceWords.of("North St. Mary's Street")))
        assertEquals(listOf("5th Avenue", "West 111th Street", "Saint Marys Street", "State Route 138", "22nd Street North"),
            listOf("5 avenue", "west 111 street", "street marys street", "state route 138", "22 street north").map(StreetWords::show))
        assertEquals("alaska.addr", MapRegion("north-america/us/alaska-1", false).addresses)
        assertEquals(null, MapRegion("europe/andorra", false).addresses)
        assertEquals(GeoPoint(41.8, -71.4), Geo.parse("41.8, -71.4"))
    }
}
