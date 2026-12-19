package uk.iqama.widget

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

/**
 * Reads a mosque's times from its public Mawaqit page (mawaqit.net/en/<mosque>).
 * The page carries the whole year's timetable as data ("confData"):
 *  - calendar: 12 months, each day -> [fajr, shuruq, dhuhr, asr, maghrib, isha] adhan times;
 *  - iqamaCalendar: 12 months, each day -> [fajr, dhuhr, asr, maghrib, isha] iqamah, written
 *    either as minutes after adhan ("+15") or as a time ("13:30");
 *  - jumua (and jumua2): Friday prayer time; name: the mosque's name.
 * No hidden browser is needed: the page is read as plain text.
 */
object Mawaqit {
    const val PREFIX = "mawaqit:"
    private const val MAX_BYTES = 32 * 1024 * 1024

    fun isMawaqit(key: String) = key.startsWith(PREFIX)

    /** "mawaqit:my-mosque" -> "my-mosque". */
    fun slugOf(key: String) = key.removePrefix(PREFIX)

    fun pageUrl(key: String) = "https://mawaqit.net/en/${slugOf(key)}"

    /** The lighter mobile page, tried when the main page doesn't carry the timetable. */
    fun mobileUrl(key: String) = "https://mawaqit.net/en/m/${slugOf(key)}"

    /**
     * Downloads the page (then the mobile page) and returns its confData. On failure the error
     * says what was seen, so the settings screen shows why.
     */
    private fun loadConf(key: String): JSONObject {
        val notes = mutableListOf<String>()
        for (address in listOf(pageUrl(key), mobileUrl(key))) {
            val html = try { download(address) } catch (e: Throwable) {
                notes += "${if (address.contains("/m/")) "mobile" else "page"}: ${e.message}"; continue
            }
            val raw = extractConfData(html) ?: decodePayload(html)
            if (raw != null) {
                try { return JSONObject(raw) } catch (e: Throwable) { notes += "bad data" }
            } else {
                val kb = html.length / 1024
                notes += "${if (address.contains("/m/")) "mobile" else "page"} ${kb}KB" +
                    when {
                        html.contains("screen-payload") -> ", payload unreadable"
                        html.contains("confData") -> ", confData unreadable"
                        else -> ", no confData"
                    }
            }
        }
        error("Times not found on the Mawaqit page (${notes.joinToString("; ")})")
    }

    data class Result(val name: String?, val prayers: List<Prayer>)

    /** One download, two days: [day] (must work) and [next] (null if the timetable lacks it). */
    fun fetchDays(key: String, day: Calendar, next: Calendar): Pair<Result, Result?> {
        val json = try { loadConf(key) } catch (e: Throwable) {
            // Last resort: Mawaqit's search, which gives today's times only.
            fetchFromSearch(key)?.let { return it to null }
            throw e
        }
        val first = parse(json, day)
        val second = try { parse(json, next) } catch (_: Throwable) { null }
        return first to second
    }

    /** Downloads and reads today's times. Blocks: call off the main thread. Throws with a short reason on failure. */
    fun fetch(key: String, today: Calendar = Calendar.getInstance()): Result {
        val json = try { loadConf(key) } catch (e: Throwable) {
            fetchFromSearch(key)?.let { return it }
            throw e
        }
        return parse(json, today)
    }

    fun download(address: String, json: Boolean = false): String {
        var url = URL(address)
        var conn: HttpURLConnection
        var redirects = 0
        while (true) {
            conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) IqamaTimesWidget")
            conn.setRequestProperty("Accept-Language", "en-GB,en;q=0.9")
            if (json) {
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Referer", "https://mawaqit.net/en/")
                conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            }
            val code = conn.responseCode
            if (code in 300..399 && redirects < 5) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                url = URL(url, loc)
                redirects++
                continue
            }
            if (code == 404) { conn.disconnect(); error("Mosque page not found on Mawaqit") }
            if (code != 200) { conn.disconnect(); error("Mawaqit replied $code") }
            break
        }
        val out = ByteArrayOutputStream()
        val input = conn.inputStream
        try {
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_BYTES) break
            }
        } finally {
            input.close()
            conn.disconnect()
        }
        return out.toString("UTF-8")
    }

    /**
     * Finds the confData object in the page, however it's written: `var/let/const confData = {...}`,
     * `window.confData = {...}`, `confData = {...}`, or `confData = JSON.parse("...")`.
     * Braces are matched so that braces inside text (e.g. announcements) don't cut it short.
     */
    fun extractConfData(html: String): String? {
        val re = Regex("""confData["']?\s*[=:]\s*""")
        for (m in re.findAll(html)) {
            var i = m.range.last + 1
            if (i >= html.length) continue
            if (html.startsWith("JSON.parse(", i)) {
                i += "JSON.parse(".length
                while (i < html.length && html[i].isWhitespace()) i++
                val literal = readJsString(html, i) ?: continue
                if (literal.trimStart().startsWith("{")) return literal
                continue
            }
            if (html[i] != '{') continue
            matchBraces(html, i)?.let { return it }
        }
        return null
    }

    private fun matchBraces(html: String, start: Int): String? {
        var depth = 0
        var quote = 0.toChar()
        var escaped = false
        var i = start
        while (i < html.length) {
            val ch = html[i]
            if (quote != 0.toChar()) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == quote -> quote = 0.toChar()
                }
            } else {
                when (ch) {
                    '"' -> quote = '"'
                    '{' -> depth++
                    '}' -> { depth--; if (depth == 0) return html.substring(start, i + 1) }
                }
            }
            i++
        }
        return null
    }

    /** The key Mawaqit's site uses to scramble the timetable (from its screen-payload script, Dec 2026). */
    private const val PAYLOAD_KEY = "k3Yq9vT2mW8xR4pL7nB1cZ6hJ0sD5fGa"
    @Volatile private var learnedKey: String? = null

    /**
     * Since Dec 2026 the page carries the timetable scrambled in
     * `<script id="screen-payload">`: base64, then from byte 16 on, each byte XOR the
     * first 16 bytes (repeating) XOR a 32-character key. If the key has changed, it's read
     * from the site's own scripts.
     */
    fun decodePayload(html: String): String? {
        val m = Regex("""<script[^>]*id=["']screen-payload["'][^>]*>([\s\S]*?)</script>""").find(html) ?: return null
        val bytes = try {
            java.util.Base64.getMimeDecoder().decode(m.groupValues[1].trim())
        } catch (_: Throwable) { return null }
        val keys = listOfNotNull(learnedKey, PAYLOAD_KEY).distinct()
        for (k in keys) unscramble(bytes, k)?.let { return it }
        for (k in keysFromScripts(html)) {
            unscramble(bytes, k)?.let { learnedKey = k; return it }
        }
        return null
    }

    fun unscramble(b: ByteArray, key: String): String? {
        if (b.size <= 16 || key.length != 32) return null
        val out = ByteArray(b.size - 16)
        for (s in 16 until b.size) {
            val o = s - 16
            out[o] = (b[s].toInt() xor b[o % 16].toInt() xor key[o % 32].code).toByte()
        }
        val text = String(out, Charsets.UTF_8).trim()
        return text.takeIf { it.startsWith("{") && it.contains("calendar") }
    }

    /** 32-character strings in whichever of the page's scripts reads screen-payload. */
    private fun keysFromScripts(html: String): List<String> {
        val found = mutableListOf<String>()
        for (src in Regex("""<script[^>]*src=["']([^"']+\.js[^"']*)["']""").findAll(html).map { it.groupValues[1] }) {
            val url = when {
                src.startsWith("http") -> src
                src.startsWith("//") -> "https:$src"
                else -> "https://mawaqit.net" + (if (src.startsWith("/")) src else "/$src")
            }
            if (!url.contains("mawaqit")) continue
            val js = try { download(url) } catch (_: Throwable) { continue }
            if (!js.contains("screen-payload")) continue
            found += Regex(""""([A-Za-z0-9]{32})"""").findAll(js).map { it.groupValues[1] }
            break
        }
        return found.distinct()
    }

    /** Reads a JavaScript string literal ('...' or "...") starting at [start] and unescapes it. */
    private fun readJsString(html: String, start: Int): String? {
        val q = html.getOrNull(start) ?: return null
        if (q != '"' && q != '\'') return null
        val sb = StringBuilder()
        var i = start + 1
        while (i < html.length) {
            val ch = html[i]
            if (ch == q) return sb.toString()
            if (ch == '\\' && i + 1 < html.length) {
                val n = html[i + 1]
                when (n) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                    'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); '/' -> sb.append('/')
                    'u' -> {
                        val hex = html.substring(i + 2, minOf(i + 6, html.length))
                        hex.toIntOrNull(16)?.let { sb.append(Char(it)) }
                        i += 4
                    }
                    else -> sb.append(n)
                }
                i += 2
                continue
            }
            sb.append(ch)
            i++
        }
        return null
    }

    /**
     * Today's times from Mawaqit's public search (the one its website uses), matching the slug.
     * Null if the search doesn't have the mosque or its times.
     */
    fun fetchFromSearch(key: String): Result? = try {
        val slug = slugOf(key)
        val word = slug.split('-', '_').filter { it.length >= 3 }.joinToString(" ").ifBlank { slug }
        val body = download(
            "https://mawaqit.net/api/2.0/mosque/search?word=" + java.net.URLEncoder.encode(word, "UTF-8"),
            json = true
        ).trim()
        val list = if (body.startsWith("[")) JSONArray(body) else JSONObject(body).let {
            it.optJSONArray("data") ?: it.optJSONArray("mosques") ?: it.optJSONArray("results") ?: JSONArray()
        }
        var found: JSONObject? = null
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("slug").equals(slug, ignoreCase = true)) { found = o; break }
        }
        found?.let { parseSearchItem(it) }?.takeIf { PrayerTimes.isUsable(it.prayers) }
    } catch (_: Throwable) { null }

    /** A search result: times = 5 (or 6, with shuruq second) adhan times; iqama = 5 entries. */
    fun parseSearchItem(o: JSONObject): Result? {
        val t = o.optJSONArray("times") ?: return null
        val adhan = (0 until t.length()).map { toMinutes(t.optString(it)) }
        val six = adhan.size >= 6
        if (adhan.size < 5) return null
        val fajr = adhan[0]
        val shuruq = if (six) adhan[1] else toMinutes(o.optString("shuruq"))
        val rest = if (six) adhan.subList(2, 6) else adhan.subList(1, 5)
        val iqama = o.optJSONArray("iqama")
        fun iq(i: Int, athan: Int?): Int? {
            val raw = iqama?.optString(i)?.trim().orEmpty()
            if (raw.isEmpty() || raw == "null" || athan == null) return null
            if (raw.startsWith("+")) return raw.drop(1).toIntOrNull()?.let { athan + it }
            return toMinutes(raw)
        }
        val prayers = mutableListOf(
            Prayer("FAJR", fajr, iq(0, fajr)),
            Prayer("SHURUQ", shuruq, null),
            Prayer("DHUHR", rest[0], iq(1, rest[0])),
            Prayer("ASR", rest[1], iq(2, rest[1])),
            Prayer("MAGHRIB", rest[2], iq(3, rest[2])),
            Prayer("ISHA", rest[3], iq(4, rest[3])),
        )
        toMinutes(o.optString("jumua"))?.let { prayers.add(Prayer("JUMUAH1", rest[0], it)) }
        toMinutes(o.optString("jumua2"))?.let { prayers.add(Prayer("JUMUAH2", rest[0], it)) }
        val name = listOf(o.optString("label"), o.optString("name")).firstOrNull { it.isNotBlank() && it != "null" }
        return Result(name, prayers)
    }

    /** Turns confData into today's prayers (the same shape the Masjidbox reader produces). */
    fun parse(conf: JSONObject, today: Calendar): Result {
        val month = today.get(Calendar.MONTH)            // 0-11
        val day = today.get(Calendar.DAY_OF_MONTH).toString()

        val adhan = dayEntry(conf.optJSONArray("calendar"), month, day)
            ?: error("No timetable for today on Mawaqit")
        if (adhan.length() < 6) error("Incomplete timetable on Mawaqit")
        fun a(i: Int) = toMinutes(adhan.optString(i))

        val iqamaOn = conf.optBoolean("iqamaEnabled", true)
        val iqama = if (iqamaOn) dayEntry(conf.optJSONArray("iqamaCalendar"), month, day) else null
        fun iq(i: Int, athan: Int?): Int? {
            val raw = iqama?.optString(i)?.trim().orEmpty()
            if (raw.isEmpty() || athan == null) return null
            if (raw.startsWith("+")) return raw.drop(1).toIntOrNull()?.let { athan + it }
            return toMinutes(raw)
        }

        val fajr = a(0); val shuruq = a(1); val dhuhr = a(2); val asr = a(3); val maghrib = a(4); val isha = a(5)
        val prayers = mutableListOf(
            Prayer("FAJR", fajr, iq(0, fajr)),
            Prayer("SHURUQ", shuruq, null),
            Prayer("DHUHR", dhuhr, iq(1, dhuhr)),
            Prayer("ASR", asr, iq(2, asr)),
            Prayer("MAGHRIB", maghrib, iq(3, maghrib)),
            Prayer("ISHA", isha, iq(4, isha)),
        )
        // Friday: Mawaqit gives the Jumu'ah prayer time; shown with Dhuhr's adhan.
        toMinutes(conf.optString("jumua"))?.let { prayers.add(Prayer("JUMUAH1", dhuhr, it)) }
        toMinutes(conf.optString("jumua2"))?.let { prayers.add(Prayer("JUMUAH2", dhuhr, it)) }

        val name = conf.optString("name").takeIf { it.isNotBlank() && it != "null" }
        return Result(name, prayers)
    }

    private fun dayEntry(calendar: JSONArray?, month: Int, day: String): JSONArray? {
        if (calendar == null || month >= calendar.length()) return null
        val m = calendar.optJSONObject(month) ?: return null
        return m.optJSONArray(day)
    }

    private fun toMinutes(s: String?): Int? {
        val t = s?.trim() ?: return null
        val m = Regex("""^(\d{1,2}):(\d{2})""").find(t) ?: return null
        val h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
        return if (h < 24 && min < 60) h * 60 + min else null
    }
}
