package app.stilodiag

import app.stilodiag.data.AppLog
import app.stilodiag.data.LogWriter
import app.stilodiag.data.Vehicle
import app.stilodiag.data.VehicleStore
import app.stilodiag.obd.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class ObdTest {
    private fun hex(vararg v: Int) = v.toList()

    @Test fun parserHandlesSearchingAndBusInit() {
        assertEquals(hex(0x41, 0x0C, 0x0C, 0x80), ElmParser.parse("SEARCHING...\r41 0C 0C 80\r\r").single().toList())
        assertEquals(hex(0x41, 0x00, 1, 2, 3, 4), ElmParser.parse("BUS INIT: ...OK\r410001020304\r").single().toList())
        assertTrue(ElmParser.parse("NO DATA\r").isEmpty())
        assertTrue(ElmParser.parse("UNABLE TO CONNECT").isEmpty())
        assertTrue(ElmParser.parse("BUS INIT: ...ERROR").isEmpty())
    }

    @Test fun parserJoinsCanMultiFrame() {
        val m = ElmParser.parse("008\r0:430300460101\r1:0235AAAAAAAAAA\r").single()
        assertEquals(hex(0x43, 3, 0, 0x46, 1, 1, 2, 0x35), m.toList())
        assertEquals(listOf("P0046", "P0101", "P0235"), Dtc.decodeList(m.copyOfRange(1, m.size), true))
    }

    @Test fun dtcDecoding() {
        assertEquals("P0046", Dtc.decode(0x00, 0x46))
        assertEquals("C1234", Dtc.decode(0x52, 0x34))
        assertEquals("U0100", Dtc.decode(0xC1, 0x00))
        assertEquals(listOf("P0046"), Dtc.decodeList(intArrayOf(0, 0x46, 0, 0, 0, 0), false))
        assertEquals(emptyList<String>(), Dtc.decodeList(intArrayOf(0), true))
    }

    @Test fun onlyReadCommandsPass() = runBlocking {
        val elm = Elm(DemoLink(replyMs = 1))
        for (c in listOf("04", "0401", "08", "0800", "2101", "3101", "10C0", "ATSH8110F1", "ATPP", "0100\r04"))
            try {
                elm.send(c)
                fail("Passed: $c")
            } catch (_: IllegalArgumentException) {
            }
        elm.send("0100")
        Unit
    }

    @Test fun opensAndReadsOnBothBuses() = runBlocking {
        for (can in listOf(false, true)) {
            val s = ObdSession.open(Elm(DemoLink(replyMs = 1, can = can)))
            assertEquals(can, s.isCan)
            assertEquals(setOf(0x01, 0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x1C, 0x21, 0x33, 0x49, 0x70, 0x71), s.supported)
            assertEquals(listOf("P0046"), s.readCodes().stored)
            assertEquals(emptyList<String>(), s.readCodes().pending)
            val ff = s.readFreezeFrame()
            assertEquals("P0046", ff.code)
            assertTrue(ff.values.toString(), ff.values.contains("Obrtaji" to "2000 o/min"))
            val report = s.buildReport("t")
            assertTrue(report.contains("Brzina:") && report.contains("P0046"))
            if (can) assertTrue(report.contains("CALID): F00SIM-TEST-01"))
            assertTrue(s.sensors.any { it.key == "ATRV" })
        }
    }

    @Test fun clearWithEngineRunningNeedsConfirmation() = runBlocking {
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1)))
        val r = s.clearCodes(0)
        assertTrue((r as ClearResult.NeedsConfirm).situation.contains("kreće"))
        assertEquals(listOf("P0046"), s.readCodes().stored)
        val done = s.clearCodes(0, confirmed = true)
        assertEquals(emptyList<String>(), (done as ClearResult.Done).after.stored)
    }

    @Test fun clearWorksWithEngineOff() = runBlocking {
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1, engineRunning = { false })))
        val r = s.clearCodes(0)
        assertEquals(emptyList<String>(), (r as ClearResult.Done).after.stored)
    }

    @Test fun clearNotConfirmedIsNotSuccess() = runBlocking {
        val inner = DemoLink(replyMs = 1, engineRunning = { false })
        var negative = false
        val link = object : Link by inner {
            override fun write(bytes: ByteArray) {
                if (String(bytes) == "04\r") negative = true else inner.write(bytes)
            }
            override fun read(timeoutMs: Int) =
                if (negative) "7F0422\r\r>".toByteArray().also { negative = false } else inner.read(timeoutMs)
        }
        assertTrue(ObdSession.open(Elm(link)).clearCodes(0) is ClearResult.Refused)
    }

    @Test fun confirmedClearRefusedByEcuIsNotSuccess() = runBlocking {
        val link = Override(DemoLink(replyMs = 1), "04", "7F0422") { true }
        val s = ObdSession.open(Elm(link))
        assertTrue(s.clearCodes(0, confirmed = true) is ClearResult.Refused)
        assertEquals(listOf("P0046"), s.readCodes().stored)
    }

    @Test fun noAnswerIsNotNoCodes() = runBlocking {
        val inner = DemoLink(replyMs = 1)
        var fake = false
        val link = object : Link by inner {
            override fun write(bytes: ByteArray) {
                if (String(bytes) == "03\r") fake = true else inner.write(bytes)
            }
            override fun read(timeoutMs: Int) =
                if (fake) "NO DATA\r\r>".toByteArray().also { fake = false } else inner.read(timeoutMs)
        }
        assertNull(ObdSession.open(Elm(link)).readCodes().stored)
    }

    @Test fun lateReplyIsNotMistakenForNextAnswer() = runBlocking {
        var slow = false
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1, glitch = { if (slow && it.startsWith("0105")) 3500 else 0 })))
        slow = true
        val late = s.read(Sensors.of(0x05)!!)
        assertNull(late.value)
        assertEquals("TIMEOUT", late.raw)
        slow = false
        assertEquals(22.0, s.read(Sensors.of(0x0F)!!).value!!, 0.0)
        assertEquals(80.0, s.read(Sensors.of(0x05)!!).value!!, 0.0)
    }

    @Test fun deadAndDroppedAdapterThrow() = runBlocking {
        for (g in listOf(-1L, -2L)) {
            var on = false
            val s = ObdSession.open(Elm(DemoLink(replyMs = 1, glitch = { if (on) g else 0 })))
            on = true
            try {
                s.read(Sensors.of(0x05)!!)
                fail()
            } catch (_: IOException) {
            }
        }
    }

    @Test fun monitorLogsFaultThatComesBack() = runBlocking {
        val events = mutableListOf<String>()
        var samples = 0
        val stopped = DemoLink(replyMs = 1, faultReturnsMs = 0, engineRunning = { false })
        val s = ObdSession.open(Elm(stopped))
        assertTrue(s.clearCodes(0) is ClearResult.Done)
        val m = Monitor(s, { s.sensors }, { _, _, _ -> samples++ }, { _, _ -> }, { _, e -> events += e }, {}, { true }, codesEveryMs = 200)
        withTimeoutOrNull(20_000) {
            val j = launch(Dispatchers.IO) { m.run() }
            while (events.none { it.startsWith("Freeze frame: P0046") }) delay(50)
            j.cancelAndJoin()
        }
        assertTrue(events.toString(), events[0].contains("sačuvane: nema"))
        assertTrue(events.toString(), events.any { it == "NOVA GREŠKA (sačuvana): P0046" })
        assertTrue(events.toString(), events.any { it.startsWith("Freeze frame: P0046") })
        assertTrue(samples > 50)
    }

    @Test fun failedConnectionLeavesItsExchangeInTheDiary() = runBlocking {
        val lines = mutableListOf<Pair<String, Boolean>>()
        val dead = object : Link {
            var reply: String? = null
            override fun read(timeoutMs: Int) = reply?.toByteArray().also { reply = null }
            override fun write(bytes: ByteArray) {
                reply = (if (String(bytes) == "0100\r") "UNABLE TO CONNECT" else "ELM327 v1.5") + "\r\r>"
            }
            override fun close() {}
        }
        try {
            ObdSession.open(Elm(dead, { t, ok -> lines += t to ok }))
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("UNABLE TO CONNECT"))
        }
        assertEquals(ObdSession.SEARCH_ALL.length, lines.count { it.first.contains("> 0100") && it.first.contains("UNABLE TO CONNECT") && !it.second })
        assertTrue(lines.any { it.first.contains("> ATZ") && it.second })
    }

    private fun value(key: String, vararg d: Int) = Sensors.all.single { it.key == key }.value(d)

    @Test fun commandedAndActualDecode() {
        // 0x1400 * 0.03125 = 160 kPa commanded, 0x1380 = 156 kPa actual
        val p70 = intArrayOf(0x03, 0x14, 0x00, 0x13, 0x80, 0, 0, 0, 0, 0)
        assertEquals(160.0, value("70.z", *p70)!!, 0.0)
        assertEquals(156.0, value("70.s", *p70)!!, 0.0)
        assertNull("B side is not there", value("70.zb", *p70))
        val onlyActual = p70.copyOf().also { it[0] = 0x02 }
        assertNull(value("70.z", *onlyActual))
        assertEquals(156.0, value("70.s", *onlyActual)!!, 0.0)
        assertEquals(40.0, value("71.z", 0x03, 102, 51, 0, 0, 0)!!, 0.01)
        assertEquals(20.0, value("71.s", 0x03, 102, 51, 0, 0, 0)!!, 0.01)
        assertNull("too short", value("70.s", 0x03, 0x14))
        assertEquals("70.z", Sensors.all.single { it.key == "70.s" }.pairKey)
    }

    /** Bytes read from the real car at idle, 851 rpm, MAP 97-98 kPa, coolant 36 °C, intake 9-10 °C. */
    @Test fun fiatBlockOfTheRealCar() {
        val a1 = "0BA4101A0064040303D11D4C03FA0B0F0C170B16".chunked(2).map { it.toInt(16) }.toIntArray()
        fun v(k: String) = Sensors.fiat.single { it.key == k }.value(a1)!!
        assertEquals(102.7, v("A1.z"), 0.001)
        assertEquals(97.7, v("A1.s"), 0.001)
        assertEquals(75.0, v("A1.d"), 0.001)
        assertEquals(36.35, v("A1.c"), 0.01)
        assertEquals(9.95, v("A1.i"), 0.01)
        assertTrue(Sensors.fiatBlockFits(a1, 97.0, 36.0))
        assertFalse("other pressure", Sensors.fiatBlockFits(a1, 140.0, 36.0))
        assertFalse("other temperature", Sensors.fiatBlockFits(a1, 97.0, 80.0))
        assertFalse("too short", Sensors.fiatBlockFits(a1.copyOf(10), 97.0, 36.0))
        assertNull(Sensors.fiat.single { it.key == "A1.s" }.value(a1.copyOf(18)))
    }

    @Test fun fiatBlocksOnlyOnTheKnownEcu() = runBlocking {
        fun spy(inner: Link) = object : Link by inner {
            val sent = mutableListOf<String>()
            override fun write(bytes: ByteArray) {
                sent += String(bytes).trim()
                inner.write(bytes)
            }
        }
        val other = spy(DemoLink(replyMs = 1))
        assertFalse(ObdSession.open(Elm(other)).fiatBlocks)
        assertTrue("unknown ECU is not asked", other.sent.none { it.startsWith("21") })
        val off = spy(DemoLink(replyMs = 1, fiat = true, engineRunning = { false }))
        assertFalse(ObdSession.open(Elm(off), useFiatBlocks = false).fiatBlocks)
        assertTrue(off.sent.none { it.startsWith("21") })
        // 010B in the demo moves with the load, so compare over a few tries
        var s: ObdSession? = null
        for (i in 1..5) {
            s = ObdSession.open(Elm(DemoLink(replyMs = 1, fiat = true)))
            if (s.fiatBlocks) break
        }
        assertTrue(s!!.fiatBlocks)
        val seen = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val m = Monitor(s, { s.sensors }, { x, _, _ -> seen.merge(x.key, 1, Int::plus) }, { _, _ -> }, { _, _ -> }, {}, { true }, 500)
        withTimeoutOrNull(6000) { m.run() }
        for (k in listOf("A1.z", "A1.s", "A1.d", "0C", "0B")) assertTrue("$k $seen", (seen[k] ?: 0) > 3)
        assertEquals("codes still read between blocks", listOf("P0046"), s.readCodes().stored)
    }

    @Test fun retriesWhenTheEcuStillHoldsTheOldSession() = runBlocking {
        ObdSession.sessionTimeoutMs = 10
        var refuse = 1
        val link = Override(DemoLink(replyMs = 1), "0100", "BUS INIT: ERROR") { refuse-- > 0 }
        val s = ObdSession.open(Elm(link))
        assertEquals("the same protocol again, no searching", listOf("ATSP5"), link.sent.filter { it.startsWith("ATSP") })
        assertTrue(link.sent.indexOf("ATPC") in 0 until link.sent.indexOf("ATZ"))
        assertTrue(0x0C in s.supported)
    }

    /** What the real adapter did: the end of a reply came only after something else was sent. */
    @Test fun stuckReplyIsRecoveredWithoutLosingTheLink() = runBlocking {
        val inner = DemoLink(replyMs = 1)
        var stuck = false
        var arm = false
        val link = object : Link by inner {
            override fun write(bytes: ByteArray) {
                val c = String(bytes).trim()
                if (arm && c == "0105") {
                    arm = false
                    stuck = true
                } else if (!stuck || c == "ATI") {
                    stuck = false
                    inner.write(bytes)
                }
            }
        }
        val elm = Elm(link)
        val s = ObdSession.open(elm)
        arm = true
        assertTrue(elm.send("0105", 300).timedOut)
        assertEquals(80.0, s.read(Sensors.of(0x05)!!).value!!, 0.0)
    }

    /** The other thing the real adapter does: a long reply stops halfway and only a new connection helps. */
    private class Stalling(val inner: Link, val reset: Boolean = false, val stallOn: (String) -> Boolean) : Link {
        val sent = mutableListOf<String>()
        var reopened = 0
        private var stalled = false
        private var partial: ByteArray? = null
        override val reopens get() = true
        override fun reopen(): Boolean {
            reopened++
            stalled = false
            if (reset) inner.write("ATZ\rATE1\r".toByteArray())
            return true
        }
        override fun write(bytes: ByteArray) {
            val c = String(bytes).trim()
            sent += c
            if (!stalled && stallOn(c)) {
                stalled = true
                partial = "61A1189C11460064042403D21D4C03FC0AC30B53".toByteArray()
            }
            if (!stalled) inner.write(bytes)
        }
        override fun read(timeoutMs: Int): ByteArray? {
            partial?.let { partial = null; return it }
            if (!stalled) return inner.read(timeoutMs)
            Thread.sleep(timeoutMs.toLong())
            return null
        }
        override fun close() = inner.close()
    }

    @Test fun stalledAdapterGetsANewConnectionButNoReset() = runBlocking {
        var arm = false
        val link = Stalling(DemoLink(replyMs = 1, fiat = true, engineRunning = { false })) { c -> (arm && c == "21A1").also { if (it) arm = false } }
        val lines = mutableListOf<String>()
        val elm = Elm(link, { t, _ -> lines += t })
        val s = ObdSession.open(elm)
        val block = s.sensors.filter { it.pid == Sensors.BLOCK + 0xA1 }
        assertEquals(5, block.size)
        link.sent.clear()
        arm = true
        val start = System.nanoTime()
        assertTrue("half a block is not used", s.read(block[0].pid, block).all { it.second.value == null })
        val took = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $took ms", took < 4500)
        assertEquals(1, link.reopened)
        assertTrue("no reset, no new session, nothing repeated ${link.sent}", link.sent.none { it in listOf("ATZ", "ATPC", "0100") || it.startsWith("ATSP") } && link.sent.count { it == "21A1" } == 1)
        assertEquals("ends with the OBD header", "ATSHC233F1", link.sent.last())
        assertTrue(lines.any { "TIMEOUT, delovi: 40B@" in it } && lines.any { "nova veza" in it })
        assertEquals(80.0, s.read(Sensors.of(0x05)!!).value!!, 0.0)
        assertTrue(s.read(block[0].pid, block).all { it.second.value != null })
    }

    @Test fun adapterThatWasResetMeanwhileIsSetUpAgain() = runBlocking {
        var arm = false
        val link = Stalling(DemoLink(replyMs = 1, fiat = true, engineRunning = { false }), reset = true) { c -> (arm && c == "21A1").also { if (it) arm = false } }
        val s = ObdSession.open(Elm(link))
        arm = true
        try {
            s.read(Sensors.BLOCK + 0xA1, s.sensors.filter { it.pid == Sensors.BLOCK + 0xA1 })
            fail()
        } catch (_: IOException) {
        }
    }

    @Test fun clearingIsNeverSentTwice() = runBlocking {
        val link = Stalling(DemoLink(replyMs = 1, engineRunning = { false })) { it == "04" }
        val s = ObdSession.open(Elm(link))
        assertTrue(s.clearCodes(0) is ClearResult.Refused)
        assertEquals(1, link.sent.count { it == "04" })
    }

    @Test fun readEverythingGoesOnAfterAStall() = runBlocking {
        val once = mutableSetOf<String>()
        val link = Stalling(DemoLink(replyMs = 1, fiat = true, engineRunning = { false })) { once.remove(it) }
        val s = ObdSession.open(Elm(link))
        once += listOf("1A91", "21A1", "2110")
        val text = s.readEverything("t")
        assertTrue(text, text.contains("1A91: 3535313930383538") && text.contains("krug 5") && text.contains("2110 ") && !text.contains("PREKINUTO"))
        assertEquals(3, link.reopened)
    }

    @Test fun pressureInBarKpaOrBoth() {
        assertEquals("97.8 kPa (0.98 bar)", PressureUnit.Both.full(97.8, "kPa"))
        assertEquals("97.8 kPa", PressureUnit.Kpa.full(97.8, "kPa"))
        assertEquals("1.93 bar", PressureUnit.Bar.full(192.7, "kPa"))
        assertEquals("-0.95 bar", PressureUnit.Bar.full(-94.9, "kPa"))
        assertEquals("300 bar", PressureUnit.Bar.full(30000.0, "kPa"))
        for (u in PressureUnit.entries) assertEquals("850 o/min", u.full(850.0, "o/min"))
        assertNull(PressureUnit.Both.extra(1.0, "%"))
        assertEquals("kPa/bar", PressureUnit.Both.units("kPa"))
        assertEquals(PressureUnit.Both, PressureUnit.of(null))
        assertEquals(PressureUnit.Bar, PressureUnit.of("Bar"))
    }

    private fun spied(inner: Link) = Override(inner, "none", "") { false }

    @Test fun rememberedVehicleIsNotReadAgain() = runBlocking {
        val first = spied(DemoLink(replyMs = 1))
        val a = ObdSession.open(Elm(first))
        assertFalse(a.fromMemory)
        val second = spied(DemoLink(replyMs = 1))
        val b = ObdSession.open(Elm(second), "5", remembered = a.known)
        assertTrue(b.fromMemory)
        assertEquals(a.sensors.map { it.key }, b.sensors.map { it.key })
        assertEquals(a.supported, b.supported)
        assertTrue("${first.sent.size} then ${second.sent.size}", second.sent.size < first.sent.size - 12)
        assertTrue(second.sent.none { it == "0120" || it == "0170" || it == "010C1" })
        assertEquals(listOf("P0046"), b.readCodes().stored)
        assertEquals("the learned address still works", true, b.readEverythingWorks())
    }

    private suspend fun ObdSession.readEverythingWorks() = read(Sensors.of(0x0C)!!).value != null

    @Test fun anotherCarIsNoticed() = runBlocking {
        val known = ObdSession.open(Elm(DemoLink(replyMs = 1))).known
        val otherPids = Override(DemoLink(replyMs = 1), "0100", "4100BE3EB811") { true }
        try {
            ObdSession.open(Elm(otherPids), "5", remembered = known)
            fail()
        } catch (_: VehicleMismatchException) {
        }
        val fiat = ObdSession.open(Elm(DemoLink(replyMs = 1, fiat = true, engineRunning = { false })))
        assertEquals("1037371889000000", fiat.known.calibration)
        val otherSoftware = Override(DemoLink(replyMs = 1, fiat = true), "0904", "49040131303337\r49040233373138\r49040339393030\r49040430303030") { true }
        try {
            ObdSession.open(Elm(otherSoftware), "5", remembered = fiat.known)
            fail()
        } catch (_: VehicleMismatchException) {
        }
        // No answer about the software is not a different car, and a reconnect does not even ask.
        val silent = Override(DemoLink(replyMs = 1, fiat = true), "0904", "NO DATA") { true }
        assertTrue(ObdSession.open(Elm(silent), "5", remembered = fiat.known).fromMemory)
        val re = spied(DemoLink(replyMs = 1, fiat = true))
        ObdSession.open(Elm(re), "5", remembered = fiat.known, reconnecting = true)
        assertTrue("0904" !in re.sent)
    }

    @Test fun vehiclesSurviveSavingAndLoading() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("vehicles").toFile()
        val store = VehicleStore(dir)
        assertEquals("v1", store.nextId())
        val known = ObdSession.open(Elm(DemoLink(replyMs = 1))).known
        val v = Vehicle(
            "v1", "Stilo šđčćž = # : 1.9", '5', known, "29.11.2026 18:00", "ZFA19200000123456", setOf("10", "70.z"), setOf("P0046", "P0235"),
            "29.11.2026 18:30", "Stilo-ecu-sve.txt",
        )
        store.save(v)
        store.save(Vehicle("v2", "Drugi"))
        assertEquals("v3", store.nextId())
        val (a, b) = VehicleStore(dir).all()
        assertEquals(v.copy(known = null), a.copy(known = null))
        assertEquals(known.supported, a.known!!.supported)
        assertEquals(known.samples.mapValues { it.value.toList() }, a.known!!.samples.mapValues { it.value.toList() })
        assertEquals(listOf(known.blocks, known.suffix, known.calibration, known.header, known.adapter), a.known!!.run { listOf(blocks, suffix, calibration, header, adapter) })
        assertEquals("Drugi", b.name)
        assertNull(b.known)
        assertEquals("Stilo-sdccz-1-9", v.slug)
        assertEquals("v2", Vehicle("v2", "  ").slug)
        store.delete("v1")
        assertEquals(listOf("v2"), store.all().map { it.id })
        java.io.File(dir, "v9.properties").writeText("name=x\nk.supported=ZZ")
        assertEquals("a broken file does not hide the others", listOf("v2"), store.all().map { it.id })
    }

    @Test fun vinIsGivenToTheUserButNotToTranscripts() = runBlocking {
        val vin = "ZFA19200000123456"
        val hex = vin.map { "%02X".format(it.code) }.joinToString("")
        val link = Override(DemoLink(replyMs = 1, engineRunning = { false }), "1A90", "5A90$hex") { true }
        val lines = mutableListOf<String>()
        var got = ""
        val s = ObdSession.open(Elm(link, { t, _ -> lines += t }))
        val text = s.readEverything("t", onVin = { got = it })
        assertEquals(vin, got)
        assertTrue(text.contains("1A90 VIN: $vin"))
        assertTrue(lines.any { it.contains("1A90") && it.contains("[VIN]") })
        assertTrue(lines.none { it.contains(hex) || it.contains(vin) })
        assertTrue(text.substringAfter("=====").let { !it.contains(hex) && !it.contains(vin) })
    }

    @Test fun memoryIsOnlyTriedWhenAskedAndWithTheEngineOff() = runBlocking {
        val off = spied(DemoLink(replyMs = 1, engineRunning = { false }))
        val text = ObdSession.open(Elm(off)).readEverything("t", memory = true)
        assertEquals(listOf("2308000010", "230C000010"), off.sent.filter { it.startsWith("23") })
        assertTrue(text.contains("bez otključavanja"))
        assertTrue("nothing is unlocked", off.sent.none { it.startsWith("27") || it.startsWith("10") })
        val running = Override(DemoLink(replyMs = 1, engineRunning = { false }), "010C", "410C0D48") { true }
        ObdSession.open(Elm(running)).readEverything("t", memory = true)
        assertTrue(running.sent.none { it.startsWith("23") })
        val elm = Elm(DemoLink(replyMs = 1))
        for ((a, n) in listOf(0x000000 to 16, 0x07FFFF to 1, 0x100000 to 16, 0x080000 to 17, 0x080000 to 0)) try {
            elm.readMemory(a, n)
            fail("$a $n")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun codesEncodeBack() {
        for (c in listOf("P0046", "P0235", "C1234", "U0100", "B2FFF")) Dtc.encode(c)!!.let { assertEquals(c, Dtc.decode(it.first, it.second)) }
        for (c in listOf("", "X0046", "P004", "P4046", "P00460")) assertNull(Dtc.encode(c))
    }

    /** Every text in the code must have an English one with the same placeholders. */
    @Test fun englishIsComplete() {
        fun unescape(s: String) = s.replace("\\n", "\n").replace("\\\"", "\"")
        val call = Regex("""\btr\("((?:[^"\\]|\\.)*)"""")
        val keys = java.io.File("src/main/java").walk().filter { it.extension == "kt" }
            .flatMap { f -> call.findAll(f.readText()).map { unescape(it.groupValues[1]) } }.toMutableSet()
        assertTrue("found ${keys.size}", keys.size > 250)
        keys += Sensors.all.map { it.label } + Sensors.fiat.map { it.label } + Sensors.boost.label + Sensors.adapterVoltage.label
        keys += Dtc.texts.values
        assertEquals(emptyList<String>(), keys.filter { it !in english })
        val holes = Regex("%[0-9.]*[a-zA-Z]")
        for ((sr, en) in english) assertEquals(sr, holes.findAll(sr).map { it.value }.toList(), holes.findAll(en).map { it.value }.toList())
        for ((sr, en) in english) assertEquals("spaces: $sr", sr.length - sr.trimEnd(' ').length to sr.startsWith(" "), en.length - en.trimEnd(' ').length to en.startsWith(" "))
        assertEquals("no leftovers in English", emptyList<String>(), english.values.filter { it.any { c -> c in "čćšžđČĆŠŽĐ" } })
    }

    @Test fun languageSwitches() {
        try {
            Lang.set("en")
            assertEquals("RPM", Sensors.of(0x0C)!!.name)
            assertEquals("Boost pressure, commanded", Sensors.all.single { it.key == "70.z" }.name)
            assertEquals("The car is moving (5 km/h).", tr("Auto se kreće (%s km/h).", 5))
        } finally {
            Lang.set("sr")
        }
        assertEquals("Pritisak turbine, stvarno", Sensors.all.single { it.key == "70.s" }.name)
    }

    @Test fun otherDecodes() {
        assertEquals(-40.0, value("05", 0)!!, 0.0)
        assertEquals(0.0, value("2D", 128)!!, 0.0)
        assertEquals(0.0, value("5D", 0x69, 0x00)!!, 0.0)
        assertEquals(0.0, value("61", 125)!!, 0.0)
        assertEquals(250000.0, value("6D.s", 3, 0, 0, 0x61, 0xA8)!!, 0.0)
        assertEquals(1.0, value("44", 0x80, 0)!!, 0.0)
        assertEquals("keys must be unique", Sensors.all.size, Sensors.all.map { it.key }.toSet().size)
    }

    @Test fun everythingTheEcuOffersIsFollowed() {
        val s = Sensors.available(setOf(0x01, 0x0B, 0x0C, 0x1C, 0x33, 0x70, 0xA6), mapOf(0x70 to intArrayOf(2, 0, 0, 0x13, 0x80, 0, 0, 0, 0, 0)), true)
        assertEquals(setOf("BOOST", "70.s", "0B", "0C", "33", "ATRV", "A6"), s.map { it.key }.toSet())
        assertEquals(0x010203.toDouble(), s.single { it.key == "A6" }.value(intArrayOf(1, 2, 3))!!, 0.0)
    }

    @Test fun monitorCoversEverySensorAndKeepsImportantOnesFast() = runBlocking {
        val counts = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val s = ObdSession.open(Elm(DemoLink(replyMs = 2)))
        val m = Monitor(s, { s.sensors }, { x, _, _ -> counts.merge(x.key, 1, Int::plus) }, { _, _ -> }, { _, _ -> }, {}, { false })
        withTimeoutOrNull(9_000) { m.run() }
        assertEquals(s.sensors.map { it.key }.toSet(), counts.keys.toSet())
        assertTrue(counts.toString(), counts["70.s"]!! > counts["10"]!! && counts["10"]!! > counts["05"]!!)
        assertEquals(counts["70.s"], counts["70.z"])
    }

    @Test fun manufacturerScanReadsOnlyAndHidesVin() = runBlocking {
        val sent = mutableListOf<String>()
        val inner = DemoLink(replyMs = 1, engineRunning = { false })
        val link = object : Link by inner {
            override fun write(bytes: ByteArray) {
                sent += String(bytes).trim()
                inner.write(bytes)
            }
        }
        val s = ObdSession.open(Elm(link))
        sent.clear()
        val text = s.readEverything("t")
        assertTrue(text, text.contains("Nađeno blokova: 2; odbijeno: {12=254}"))
        assertTrue(text.contains("[VIN]") && !text.contains("5A4641"))
        assertTrue(text.contains("krug 5"))
        val allowed = Regex("AT.*|01[0-9A-F]{2}1?|02[0-9A-F]{2,4}|03|050000|06[0-9A-F]{2}|07|09[0-9A-F]{2}|1A[89][0-9A-F]|180[02]FF00|17[0-9A-F]{4}|21[0-9A-F]{2}")
        for (c in sent) assertTrue(c, c.isEmpty() || allowed.matches(c))
        assertTrue("no memory unless asked for", sent.none { it.startsWith("23") })
        for (part in listOf("Svi PID-ovi", "0C Obrtaji", "1A91: 3535313930383538", "\"55190858\"", "P0046 status E0", "170046 (P0046): 57010046E0"))
            assertTrue(part, text.contains(part))
        assertTrue("all PIDs tried", (0..0xFF).all { "01%02X".format(it) in sent })
        assertEquals("back on normal OBD", listOf("P0046"), s.readCodes().stored)
    }

    /** Answers [command] with [answer] instead of the demo, once [on] says so. */
    private class Override(val inner: Link, val command: String, val answer: String, val on: () -> Boolean) : Link {
        val sent = mutableListOf<String>()
        private var pending = false
        override fun write(bytes: ByteArray) {
            val c = String(bytes).trim()
            sent += c
            if (c.startsWith(command) && on()) pending = true else inner.write(bytes)
        }
        override fun read(timeoutMs: Int) =
            if (pending) "$answer\r\r>".toByteArray().also { pending = false } else inner.read(timeoutMs)
        override fun close() = inner.close()
    }

    @Test fun nothingButReadingServicesPassesTheGate() = runBlocking {
        val passed = sortedSetOf<String>()
        val elm = Elm(object : Link {
            var q: String? = null
            override fun read(timeoutMs: Int) = q?.toByteArray().also { q = null }
            override fun write(bytes: ByteArray) { q = "OK\r\r>" }
            override fun close() {}
        })
        suspend fun attempt(c: String) = try {
            elm.send(c)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
        for (a in 0..0xFF) for (tail in listOf("", "0", "00", "000", "0000", "00000", "0000000000")) {
            val s = "%02X".format(a)
            if (attempt(s + tail) || attempt(s.lowercase() + tail)) passed += s
        }
        assertEquals(sortedSetOf("01", "02", "03", "05", "06", "07", "09"), passed)
        for (c in listOf(
            "ATPP00SV00", "ATPPFFON", "ATBRD23", "ATSH000000", "ATSH7E0", "ATMA", "ATCRA", "ATFI", "ATSI", "ATWM", "ATSW00",
            "ATIIA10", "ATCAF0", "ATZ\r04", "0100\n04", "14FF00", "2E0000", "3B00", "300000", "310000", "2F0000", "2701", "1101", "1085", "340000",
        )) assertFalse(c, attempt(c))
    }

    @Test fun reconnectUsesOnlyTheKnownProtocolAndKLineComesFirst() = runBlocking {
        fun dead() = object : Link {
            val protocols = mutableListOf<String>()
            var q: String? = null
            override fun read(timeoutMs: Int) = q?.toByteArray().also { q = null }
            override fun write(bytes: ByteArray) {
                val c = String(bytes).trim()
                if (c.startsWith("ATSP")) protocols += c.drop(4)
                q = (if (c == "0100") "UNABLE TO CONNECT" else "ELM327 v1.5") + "\r\r>"
            }
            override fun close() {}
        }
        val first = dead()
        runCatching { ObdSession.open(Elm(first)) }
        assertEquals(listOf("5", "4", "3", "0"), first.protocols)
        val again = dead()
        runCatching { ObdSession.open(Elm(again), "5") }
        assertEquals(listOf("5"), again.protocols)
        assertEquals('5', ObdSession.open(Elm(DemoLink(replyMs = 1))).protocolDigit)
    }

    @Test fun clearNeedsConfirmationWhenEngineStateIsUnknown() = runBlocking {
        var on = false
        val link = Override(DemoLink(replyMs = 1, engineRunning = { false }), "010C", "NO DATA") { on }
        val s = ObdSession.open(Elm(link))
        on = true
        assertTrue(s.clearCodes(0) is ClearResult.NeedsConfirm)
        assertFalse("04" in link.sent)
    }

    @Test fun manufacturerScanRefusedWhenSpeedIsUnknown() = runBlocking {
        var on = false
        val link = Override(DemoLink(replyMs = 1, engineRunning = { false }), "010D", "NO DATA") { on }
        val s = ObdSession.open(Elm(link))
        on = true
        try {
            s.readEverything("t")
            fail()
        } catch (_: RefusedException) {
        }
        assertTrue(link.sent.none { it.startsWith("21") })
    }

    @Test fun manufacturerScanStopsWhenTheCarMovesOrSpeedIsLost() = runBlocking {
        for ((answer, reason) in listOf("410D05" to "auto se pokrenuo", "NO DATA" to "više ne javlja brzinu")) {
            lateinit var link: Override
            link = Override(DemoLink(replyMs = 1, engineRunning = { false }), "010D", answer) { link.sent.count { it.startsWith("21") } >= 40 }
            val s = ObdSession.open(Elm(link))
            val text = s.readEverything("t")
            assertTrue(text, text.contains("PREKINUTO") && text.contains(reason))
            assertEquals("stopped at the next check", 48, link.sent.count { it.startsWith("21") })
            assertEquals("back on normal OBD", listOf("P0046"), s.readCodes().stored)
        }
    }

    @Test fun readEverythingKeepsWhatItHasWhenTheAdapterDies() = runBlocking {
        val inner = DemoLink(replyMs = 1, engineRunning = { false })
        var dead = false
        val link = object : Link {
            override fun write(bytes: ByteArray) {
                if (String(bytes).trim() == "2140") dead = true
                inner.write(bytes)
            }
            override fun read(timeoutMs: Int): ByteArray? {
                if (dead) throw IOException("Adapter je prekinuo vezu.")
                return inner.read(timeoutMs)
            }
            override fun close() = inner.close()
        }
        val text = ObdSession.open(Elm(link)).readEverything("t")
        assertTrue(text.contains("PREKINUTO: Adapter je prekinuo vezu.") && text.contains("2101 (6 B)") && text.contains("0C Obrtaji"))
    }

    @Test fun readEverythingOnCanStaysWithObd() = runBlocking {
        val link = Override(DemoLink(replyMs = 1, can = true, engineRunning = { false }), "xx", "") { false }
        val text = ObdSession.open(Elm(link)).readEverything("t")
        assertTrue(text.contains("0C Obrtaji") && text.contains("CAN"))
        assertTrue(link.sent.none { it.startsWith("21") || it.startsWith("1A") || it.startsWith("18") || it.startsWith("ATSH") })
    }

    @Test fun manufacturerScanRefusedWhileMoving() = runBlocking {
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1)))
        try {
            s.readEverything("t")
            fail()
        } catch (_: RefusedException) {
        }
    }

    @Test fun searchStaysOnTheWifiSubnet() {
        val home = listOf("192.168.0.11" to 24)
        assertEquals(
            listOf("192.168.0.5", "192.168.0.1", "192.168.0.10"),
            AdapterSearch.candidates("192.168.0.5", listOf("192.168.0.1", "8.8.8.8"), home),
        )
        // a last address from another network is not contacted, nor is the phone itself
        assertEquals(listOf("192.168.4.1"), AdapterSearch.candidates("192.168.0.10", listOf("192.168.4.1"), listOf("192.168.4.2" to 24)))
        assertEquals(emptyList<String>(), AdapterSearch.candidates(null, emptyList(), listOf("192.168.0.10" to 24)))
        assertEquals(emptyList<String>(), AdapterSearch.candidates("192.168.0.10", emptyList(), emptyList()))
        assertTrue(AdapterSearch.inSubnet("10.0.2.2", "10.0.2.16", 24))
        assertFalse(AdapterSearch.inSubnet("10.0.3.2", "10.0.2.16", 24))
        assertFalse(AdapterSearch.inSubnet("nije adresa", "10.0.2.16", 24))
    }

    @Test fun onlyAnElmIsAccepted() {
        fun device(answer: String?) = object : Link {
            var pending: String? = null
            override fun read(timeoutMs: Int): ByteArray? {
                if (pending == null) Thread.sleep(timeoutMs.toLong())
                return pending?.toByteArray().also { pending = null }
            }
            override fun write(bytes: ByteArray) {
                pending = answer
            }
            override fun close() {}
        }
        assertTrue(AdapterSearch.answersLikeElm(DemoLink(replyMs = 1)))
        assertTrue(AdapterSearch.answersLikeElm(device("ATI\r\rELM327 v2.1\r\r>")))
        assertFalse(AdapterSearch.answersLikeElm(device("login: >")))
        assertFalse(AdapterSearch.answersLikeElm(device("HTTP/1.1 400 Bad Request\r\n")))
        assertFalse(AdapterSearch.answersLikeElm(device(null)))
    }

    @Test fun replyKnowsWhetherItWentWell() {
        assertTrue(ElmReply("ATRV", "12.3V", 1, false).ok)
        assertTrue(ElmReply("010C", "410C0D48", 1, false).ok)
        assertFalse(ElmReply("010C", "NO DATA", 1, false).ok)
        assertFalse(ElmReply("010C", "410C0D48", 1, true).ok)
        assertFalse(ElmReply("04", "7F0422", 1, false).ok)
        assertFalse(ElmReply("ATXX", "?", 1, false).ok)
    }

    @Test fun diaryRotatesAndNeverThrows() {
        val dir = java.nio.file.Files.createTempDirectory("diary").toFile()
        val log = AppLog(dir, maxBytes = 500)
        repeat(50) { log.line("red $it") }
        log.error("proba", IllegalStateException("razlog"))
        val out = File(dir, "izvoz.txt")
        log.exportTo(out)
        val text = out.readText()
        log.error("mreža", IOException("kratko"))
        log.exportTo(out)
        assertTrue(out.readText().trimEnd().endsWith("GREŠKA mreža: IOException: kratko"))
        assertTrue(text.contains("razlog") && text.contains("ObdTest"))
        assertTrue(text.indexOf("red 48") < text.indexOf("red 49"))
        assertFalse(text.contains("red 0\n"))
        val blocked = File(dir, "fajl").apply { writeText("x") }
        AppLog(blocked).line("folder ne može da se napravi")
    }

    @Test fun logFormat() {
        val f = File.createTempFile("log", ".csv")
        val w = LogWriter(f, listOf("app" to "x\ny"))
        w.sample(Sensors.of(0x0C)!!, 850.0, "0D48")
        w.event("a, \"b\"")
        w.miss(Sensors.of(0x0B)!!, "NO DATA")
        w.close()
        w.event("after close is ignored")
        val lines = f.readLines()
        assertEquals("# app: x y", lines[0])
        assertTrue(lines[2], lines[2].endsWith(",data,0C,Obrtaji,850.000,o/min,0D48"))
        assertTrue(lines[3], lines[3].endsWith(",event,,\"a, \"\"b\"\"\",,,"))
        assertTrue(lines[4], lines[4].endsWith(",miss,0B,Pritisak usisa (MAP),,kPa,NO DATA"))
        assertEquals(5, lines.size)
    }
}
