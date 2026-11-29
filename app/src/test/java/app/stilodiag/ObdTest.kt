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
            assertEquals(setOf(0x01, 0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x1C, 0x21), s.supported)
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

    @Test fun clearRefusedWithEngineRunning() = runBlocking {
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1)))
        assertTrue(s.clearCodes(0) is ClearResult.Refused)
        assertEquals(listOf("P0046"), s.readCodes().stored)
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
        val s = ObdSession.open(Elm(DemoLink(replyMs = 1, glitch = { if (slow && it == "0105") 3500 else 0 })))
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
        assertEquals(6, lines.count { it.first.contains("> 0100") && it.first.contains("UNABLE TO CONNECT") && !it.second })
        assertTrue(lines.any { it.first.contains("> ATZ") && it.second })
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
