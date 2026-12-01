package app.stilodiag.obd

/** Where to look for the adapter. Deliberately a short list, never a scan of someone's network. */
object AdapterSearch {
    const val PORT = 35000

    /** Addresses these adapters commonly use. */
    private val common = listOf("192.168.0.10", "192.168.1.10", "192.168.4.1")

    /**
     * Most likely first. Only addresses on the WiFi's own subnet are kept, so nothing
     * is ever sent to a device outside it.
     */
    fun candidates(last: String?, routers: List<String>, subnets: List<Pair<String, Int>>): List<String> =
        (listOfNotNull(last) + routers + common).distinct().filter { host ->
            subnets.any { (address, prefix) -> inSubnet(host, address, prefix) } && subnets.none { it.first == host }
        }

    fun inSubnet(host: String, address: String, prefix: Int): Boolean {
        val a = ipv4(host) ?: return false
        val b = ipv4(address) ?: return false
        if (prefix !in 1..32) return false
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return a and mask == b and mask
    }

    private fun ipv4(s: String): Long? {
        val parts = s.split('.').map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
        return if (parts.size == 4) parts.fold(0L) { acc, n -> acc * 256 + n } else null
    }

    /** Asks the device to identify itself; only something that answers like an ELM327 is accepted. */
    fun answersLikeElm(link: Link): Boolean {
        repeat(2) {
            link.write("ATI\r".toByteArray())
            val text = StringBuilder()
            val start = System.nanoTime()
            while ((System.nanoTime() - start) / 1_000_000 < 1500) {
                val chunk = link.read(500) ?: continue
                text.append(String(chunk, Charsets.US_ASCII))
                if (text.contains('>')) return looksLikeElm(text.toString())
            }
        }
        return false
    }

    fun looksLikeElm(answer: String) = answer.uppercase().let { "ELM" in it || "OBD" in it || "V1." in it || "V2." in it }
}
