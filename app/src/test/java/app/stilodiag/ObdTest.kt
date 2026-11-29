package app.stilodiag

import app.stilodiag.data.AppLog
import app.stilodiag.data.LogWriter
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
        val m = Monitor(s, { s.sensors }, { _, _, _ -> samples++ }, { _, _ -> }, { events += it }, {}, { true }, codesEveryMs = 200)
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
        val m = Monitor(s, { s.sensors }, { x, _, _ -> seen.merge(x.key, 1, Int::plus) }, { _, _ -> }, {}, {}, { true }, 500)
        withTimeoutOrNull(6000) { m.run() }
        for (k in listOf("A1.z", "A1.s", "A1.d", "A0", "0C", "0B")) assertTrue("$k $seen", (seen[k] ?: 0) > 3)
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
        val m = Monitor(s, { s.sensors }, { x, _, _ -> counts.merge(x.key, 1, Int::plus) }, { _, _ -> }, {}, {}, { false })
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
        val text = s.scanManufacturer("t")
        assertTrue(text, text.contains("Nađeno blokova: 2; odbijeno: {12=254}"))
        assertTrue(text.contains("[VIN]") && !text.contains("5A4641"))
        assertTrue(text.contains("krug 5"))
        for (c in sent) assertTrue(c, c.isEmpty() || c.startsWith("AT") || c.startsWith("01") || Regex("21[0-9A-F]{2}").matches(c))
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
        assertEquals(sortedSetOf("01", "02", "03", "07", "09"), passed)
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
            s.scanManufacturer("t")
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
            val text = s.scanManufacturer("t")
            assertTrue(text, text.contains("PREKINUTO") && text.contains(reason))
            assertEquals("stopped at the next check", 48, link.sent.count { it.startsWith("21") })
            assertEquals("back on normal OBD", listOf("P0046"), s.readCodes().stored)
        }
    }

    @Test fun manufacturerScanRefusedWhileMoving() = runBlocking {
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1)))
        try {
            s.scanManufacturer("t")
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
