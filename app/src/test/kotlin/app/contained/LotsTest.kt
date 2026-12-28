package app.contained

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import app.contained.core.GeoPoint
import app.contained.core.LotShape
import app.contained.maps.LotArea
import app.contained.maps.LotBook
import app.contained.maps.LotFetcher
import app.contained.maps.LotServer
import app.contained.maps.LotView
import app.contained.maps.LotsModel
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNetworkInfo

/** A county server with a row of square lots. */
private class FakeCounty(private val lots: Int, private val largest: Int = 1_000) : LotServer() {
    val asked = mutableListOf<Long>()
    var failures = 0
    override fun ask(url: String): JSONObject {
        if ("/query?" !in url) return JSONObject("""{"maxRecordCount": 1000, "editingInfo": {"dataLastEditDate": 1767225600000}}""")
        val query = url.substringAfter('?').split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val after = query["where"]!!.substringAfterLast("> ").toLong()
        val page = query["resultRecordCount"]!!.toInt()
        if (failures > 0) { failures--; throw IOException("busy") }
        if (page > largest) throw IOException("too large")
        asked += after
        val features = JSONArray()
        for (i in after + 1..minOf(after + page, lots.toLong())) {
            val west = -84.0 + i * 0.001
            if (i < 1) continue
            features.put(JSONObject().put("attributes", JSONObject().put("FID", i).put("O1", if (i == 7L) JSONObject.NULL else "OWNER  $i ").put("O2", "WIFE").put("A", "$i MAIN ST").put("T", "ALPENA").put("N", "04-$i"))
                .put("geometry", JSONObject("""{"rings": [[[$west,45.0],[$west,45.001],[${west + 0.001},45.001],[${west + 0.001},45.0],[$west,45.0]]]}""")))
        }
        return JSONObject().put("features", features)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LotsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val area = LotArea(JSONObject("""{"area":"Test County","lots":2500,"owners":true,"by":"Test County","box":[44,-85,46,-83],
        "parts":[{"url":"https://example.org/0","id":"FID","owner":["O1","O2"],"address":["A"],"town":["T"],"number":["N"]}]}"""))

    @Test fun goesOnWhereItStoppedAndFindsTheOwner() {
        val server = FakeCounty(2_500)
        val fetcher = LotFetcher(context, server)
        assertFalse(fetcher.fetch(area) { it < 1_000 })
        assertFalse(fetcher.file(area).exists())
        server.asked.clear()
        assertTrue(fetcher.fetch(area) { true })
        // Nothing that was here already is asked for again.
        assertTrue(server.asked.min() >= 998)
        LotView(listOf(area to LotBook(fetcher.file(area)))).use { view ->
            val found = view.at(GeoPoint(45.0005, -84.0 + 1.2345))!!
            assertEquals("OWNER 1234, WIFE", found.lot.owner)
            assertEquals("1234 MAIN ST, ALPENA", found.lot.address)
            assertEquals("04-1234", found.lot.number)
            assertEquals("updated January 2026", found.date)
            assertEquals(2.16, found.lot.acres, 0.02)
            assertEquals("WIFE", view.at(GeoPoint(45.0005, -84.0 + 0.0075))!!.lot.owner)
            assertNull(view.at(GeoPoint(45.0015, -84.0 + 0.0075)))
            assertEquals(2_500, view.within(44.9, -84.1, 45.1, -81.0).size)
        }
        fetcher.delete(area)
        assertFalse(fetcher.file(area).exists())
    }

    @Test fun asksForSmallerPagesWhenTheServerStruggles() {
        val fetcher = LotFetcher(context, FakeCounty(600, 250).apply { failures = 1 })
        assertTrue(fetcher.fetch(area) { true })
        LotBook(fetcher.file(area)).use { assertEquals("600", it.note("count")) }
        val broken = LotFetcher(context, FakeCounty(600).apply { failures = 100 })
        fetcher.delete(area)
        assertTrue(runCatching { broken.fetch(area) { true } }.exceptionOrNull() is IOException)
    }

    @Test fun waitsForWifiAndThenBringsTheCountyToTheMap() {
        val network = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        fun on(type: Int) = network.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED))
        on(ConnectivityManager.TYPE_MOBILE)
        val lots = LotsModel(context, CoroutineScope(Dispatchers.Default), object : LotServer() {
            override fun ask(url: String) = if ("/query?" !in url) JSONObject("{}") else JSONObject("""{"features": []}""")
        })
        val antrim = lots.areas.first { it.name == "Antrim County" }
        val benzie = lots.areas.first { it.name == "Benzie County" }
        lots.get(antrim)
        lots.get(benzie)
        until { lots.waiting }
        assertEquals(setOf(antrim.name, benzie.name), lots.wanted)
        lots.delete(benzie)
        on(ConnectivityManager.TYPE_WIFI)
        until { ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS); antrim.name in lots.here && !lots.busy }
        assertTrue(lots.wanted.isEmpty())
        assertNotNull(lots.view)
        lots.delete(antrim)
        until { lots.here.isEmpty() && lots.view == null }
    }

    @Test fun knowsEverySource() {
        val areas = LotArea.all(context)
        assertEquals(areas.size, areas.map { it.file }.toSet().size)
        assertTrue(areas.all { area -> area.parts.isNotEmpty() && area.by.isNotEmpty() && area.parts.all { it.url.startsWith("https://") } })
        assertTrue(areas.first { it.name == "Ingham County" }.near(GeoPoint(42.73, -84.55)))
        assertFalse(areas.first { it.name == "Kent County" }.near(GeoPoint(42.73, -84.55)))
    }

    @Test fun holesAndSizes() {
        fun square(at: Double, side: Double, clockwise: Boolean) = listOf(at to at, at to at + side, at + side to at + side, at + side to at, at to at).let { if (clockwise) it else it.reversed() }.flatMap { listOf(it.first, it.second) }.toDoubleArray()
        val rings = listOf(square(0.0, 0.03, true), square(0.01, 0.01, false))
        assertTrue(LotShape.inside(rings, GeoPoint(0.005, 0.005)))
        assertFalse(LotShape.inside(rings, GeoPoint(0.015, 0.015)))
        val back = LotShape.unpack(LotShape.pack(rings))
        rings.zip(back).forEach { (a, b) -> a.zip(b).forEach { (x, y) -> assertEquals(x, y, 1e-6) } }
        assertEquals(LotShape.acres(rings.take(1)) * 8 / 9, LotShape.acres(rings), 1.0)
        assertNotNull(LotShape.cells(listOf(doubleArrayOf(-0.001, -0.001, 0.001, 0.001, 0.0, 0.001))).takeIf { it.size == 4 })
    }

    private fun until(ready: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000L
        while (!ready()) { check(System.nanoTime() < end) { "Timed out" }; ShadowLooper.idleMainLooper(); Thread.sleep(20) }
    }
}
