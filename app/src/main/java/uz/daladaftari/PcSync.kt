package uz.daladaftari

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Kompyuterdagi «Ish jadvali» (2.6+) ga Wi‑Fi orqali yuborish.
 * Har bir ish navbatga yoziladi (filesDir/pcq/<id>.json) va kompyuter topilganda yuboriladi:
 * begin (fayllar ro'yxati) → faqat o'zgargan fayllar → done.
 */
object PcSync {
    const val PORT = 47820
    private const val PREF = "pc"
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile var busy = false
    @Volatile private var retryPlanned = false
    @Volatile private var netRegistered = false
    @Volatile private var lastRescan = 0L
    var onChange: (() -> Unit)? = null

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREF, 0)
    private fun qdir(ctx: Context) = File(ctx.filesDir, "pcq").apply { mkdirs() }
    private fun host(ctx: Context) = p(ctx).getString("host", "") ?: ""
    private fun token(ctx: Context) = p(ctx).getString("token", "") ?: ""
    private fun changed() { try { onChange?.invoke() } catch (_: Exception) {} }
    private fun setErr(ctx: Context, e: String) { p(ctx).edit().putString("err", e).apply(); changed() }

    fun state(ctx: Context): String {
        val pr = p(ctx)
        return JSONObject()
            .put("host", host(ctx)).put("pc", pr.getString("pc", ""))
            .put("paired", token(ctx).isNotEmpty())
            .put("queue", qdir(ctx).list()?.count { it.endsWith(".json") } ?: 0)
            .put("busy", busy).put("auto", autoPhase).put("last", pr.getLong("last", 0L)).put("err", pr.getString("err", ""))
            .put("res", try { JSONObject(pr.getString("res", "{}") ?: "{}") } catch (_: Exception) { JSONObject() })
            .toString()
    }

    fun unpair(ctx: Context) {
        p(ctx).edit().clear().putBoolean("noauto", true).apply()   // qo'lda uzilgan: o'zi qayta ulanmaydi
        qdir(ctx).listFiles()?.forEach { it.delete() }
        changed()
    }

    // ---------------- Tarmoq ----------------
    private fun wifi(ctx: Context): Pair<Network, String>? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val nets = ArrayList<Network>()
        cm.activeNetwork?.let { nets += it }
        @Suppress("DEPRECATION") cm.allNetworks.forEach { if (it !in nets) nets += it }
        for (n in nets) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue   // VPN yoqilgan bo'lsa ham haqiqiy Wi‑Fi tarmog'i kerak
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val ip = cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress ?: continue
            return n to ip
        }
        return null
    }

    private fun http(net: Network?, method: String, url: String, body: ByteArray?, tok: String?, ct: Int = 2500, rd: Int = 30000): Pair<Int, String> {
        val u = URL(url)
        val c = (net?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = ct
            c.readTimeout = rd
            c.useCaches = false
            if (!tok.isNullOrEmpty()) c.setRequestProperty("X-Token", tok)
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val txt = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return code to txt
        } finally { c.disconnect() }
    }

    private fun errOf(t: String, code: Int) = try { JSONObject(t).optString("err") } catch (_: Exception) { "" }.ifBlank { "Xato $code" }

    /** Wi‑Fi tarmog'ida Ish jadvalini qidirish → [{ip, pc, v}] */
    fun find(ctx: Context): JSONArray {
        val res = JSONArray()
        val w = wifi(ctx) ?: return res.also { setErr(ctx, "Telefon Wi‑Fi'ga ulanmagan") }
        val (net, ip) = w
        val cands = LinkedHashSet<String>()
        host(ctx).takeIf { it.isNotEmpty() }?.let { cands += it }
        val pre = ip.substringBeforeLast('.')
        for (i in 1..254) cands += "$pre.$i"
        cands.remove(ip)
        val pool = Executors.newFixedThreadPool(48)
        val fs = cands.map { h ->
            pool.submit<JSONObject?> {
                try {
                    val (c, t) = http(net, "GET", "http://$h:$PORT/dala/ping", null, null, 600, 1500)
                    if (c == 200) JSONObject(t).takeIf { it.optString("app") == "IshJadvali" }?.put("ip", h) else null
                } catch (_: Exception) { null }
            }
        }
        val until = System.currentTimeMillis() + 9000
        fs.forEach { f ->
            try { f.get(maxOf(1L, until - System.currentTimeMillis()), TimeUnit.MILLISECONDS)?.let { res.put(it) } } catch (_: Exception) {}
        }
        pool.shutdownNow()
        return res
    }

    private fun deviceName(ctx: Context): String =
        (try { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) } catch (_: Exception) { null })
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    /** Kompyuterda «Ruxsat berasizmi?» oynasi chiqadi; «Ha» bosilsa token keladi. */
    fun pair(ctx: Context, ip: String): JSONObject {
        return try {
            val net = wifi(ctx)?.first
            val (c, t) = http(net, "POST", "http://$ip:$PORT/dala/pair",
                JSONObject().put("device", deviceName(ctx)).toString().toByteArray(), null, 3000, 125000)
            if (c == 200) {
                val j = JSONObject(t)
                p(ctx).edit().putString("host", ip).putString("token", j.getString("token"))
                    .putString("pc", j.optString("pc")).putString("err", "").remove("noauto").remove("declined").apply()
                changed()
                JSONObject().put("ok", true).put("pc", j.optString("pc"))
            } else JSONObject().put("ok", false).put("err", errOf(t, c))
        } catch (e: Exception) { JSONObject().put("ok", false).put("err", "Kompyuterga ulanib bo'lmadi: " + (e.message ?: "")) }
    }

    /** Papka biriktirilgan ishlar (Ish jadvali) */
    fun tasks(ctx: Context): String {
        val tok = token(ctx)
        if (tok.isEmpty()) throw Exception("Kompyuter ulanmagan")
        val net = wifi(ctx)?.first
        val (c, t) = try { http(net, "GET", "http://${host(ctx)}:$PORT/dala/tasks", null, tok, 2500, 15000) }
        catch (e: Exception) { if (rescan(ctx)) http(net, "GET", "http://${host(ctx)}:$PORT/dala/tasks", null, tok, 2500, 15000) else throw Exception("Kompyuter topilmadi (bitta Wi‑Fi'da bo'ling, Ish jadvali ochiq bo'lsin)") }
        if (c == 401) { p(ctx).edit().putString("token", "").putString("err", "Kompyuterda uzilgan — qayta ulang").apply(); changed(); throw Exception("Kompyuterda uzilgan — qayta ulang") }
        if (c != 200) throw Exception(errOf(t, c))
        return t
    }

    /** Ish jadvaliga umumiy so'rov: /dala/task/new, /dala/task/set, /dala/timer */
    fun call(ctx: Context, method: String, path: String, body: String?): String {
        if (!path.startsWith("/dala/")) throw Exception("Noto'g'ri so'rov")
        val tok = token(ctx)
        if (tok.isEmpty()) throw Exception("Kompyuter ulanmagan")
        val net = wifi(ctx)?.first ?: throw Exception("Telefon Wi‑Fi'ga ulanmagan")
        val b = body?.takeIf { it.isNotEmpty() }?.toByteArray()
        val (c, t) = try { http(net, method, "http://${host(ctx)}:$PORT$path", b, tok, 2500, 20000) }
        catch (e: Exception) {
            if (rescan(ctx)) http(net, method, "http://${host(ctx)}:$PORT$path", b, tok, 2500, 20000)
            else throw Exception("Kompyuter topilmadi — Ish jadvali ochiq va bitta Wi‑Fi'da bo'lsin")
        }
        if (c == 401) { p(ctx).edit().putString("token", "").putString("err", "Kompyuterda uzilgan — qayta ulang").apply(); changed(); throw Exception("Kompyuterda uzilgan — qayta ulang") }
        if (c == 404 && t.isBlank()) throw Exception("Ish jadvalini yangilang (2.10 yoki yangiroq kerak)")
        if (c != 200) throw Exception(errOf(t, c))
        return t
    }

    /** Kompyuter IP manzili o'zgargan bo'lsa (DHCP) — nomi bo'yicha qayta topish */
    private fun rescan(ctx: Context): Boolean {
        if (System.currentTimeMillis() - lastRescan < 90_000) return false
        lastRescan = System.currentTimeMillis()
        val pc = p(ctx).getString("pc", "") ?: ""
        val f = find(ctx)
        for (i in 0 until f.length()) {
            val o = f.getJSONObject(i)
            if (pc.isEmpty() || o.optString("pc") == pc) {
                p(ctx).edit().putString("host", o.getString("ip")).apply()
                return true
            }
        }
        return false
    }

    // ---------------- Kompyuterdan so'rov (Ish jadvalida papka bosilganda) ----------------
    const val PHONE_PORT = 47821
    @Volatile private var serverOn = false
    var onPoke: ((String, String, String) -> Unit)? = null

    fun startServer(ctx: Context) {
        if (serverOn) return
        serverOn = true
        val app = ctx.applicationContext
        Thread {
            try {
                java.net.ServerSocket(PHONE_PORT).use { ss ->
                    while (true) {
                        val c = ss.accept()
                        Thread { try { c.use { poke(app, it) } } catch (_: Exception) {} }.start()
                    }
                }
            } catch (_: Exception) { serverOn = false }
        }.apply { isDaemon = true; name = "DalaPoke" }.start()
    }

    private fun poke(ctx: Context, c: java.net.Socket) {
        c.soTimeout = 5000
        val ins = c.getInputStream()
        val hb = java.io.ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = ins.read()
            if (b < 0) return
            hb.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (hb.size() > 16384) return
        }
        val lines = hb.toString("UTF-8").split("\r\n")
        var len = 0
        var tok = ""
        for (l in lines.drop(1)) {
            val k = l.indexOf(':')
            if (k <= 0) continue
            val name = l.substring(0, k).trim().lowercase()
            val v = l.substring(k + 1).trim()
            if (name == "content-length") len = v.toIntOrNull() ?: 0
            if (name == "x-token") tok = v
        }
        if (len < 0 || len > 65536) return
        val body = ByteArray(len)
        var got = 0
        while (got < len) { val n = ins.read(body, got, len - got); if (n <= 0) return; got += n }
        val mine = token(ctx)
        val ok = mine.isNotEmpty() && tok == mine
        val out = c.getOutputStream()
        val resp = if (ok) "{\"ok\":true}" else "{\"err\":\"token\"}"
        out.write(("HTTP/1.1 " + (if (ok) "200 OK" else "401 Unauthorized") + "\r\nContent-Type: application/json\r\nContent-Length: " + resp.length + "\r\nConnection: close\r\n\r\n" + resp).toByteArray())
        out.flush()
        if (!ok) return
        // Kompyuterning hozirgi manzili shu ulanishdan ma'lum
        c.inetAddress?.hostAddress?.let { ip -> if (ip != host(ctx)) p(ctx).edit().putString("host", ip).apply() }
        val j = try { JSONObject(String(body, Charsets.UTF_8)) } catch (_: Exception) { JSONObject() }
        main.post { try { onPoke?.invoke(j.optString("task"), j.optString("t"), j.optString("section", "ish")) } catch (_: Exception) {}; kick(ctx) }
    }

    // ---------------- Avtomatik ulanish (Ulash tugmasisiz) ----------------
    @Volatile var autoPhase = ""
    @Volatile private var autoAt = 0L

    /** Ilova ochilganda / Wi‑Fi ulanganda: kompyuterni o'zi topib ulanadi (kompyuterda bir marta «Да» kerak). */
    fun autoConnect(ctx: Context) {
        val app = ctx.applicationContext
        val pr = p(app)
        if (token(app).isNotEmpty() || autoPhase.isNotEmpty() || pr.getBoolean("noauto", false)) return
        val now = System.currentTimeMillis()
        if (now - autoAt < 10 * 60_000L) return
        if (now - pr.getLong("declined", 0L) < 24 * 3600_000L) return
        if (wifi(app) == null) return
        autoAt = now
        autoPhase = "find"
        changed()
        Thread {
            try {
                val f = find(app)
                val known = pr.getString("pc", "") ?: ""
                var pick: JSONObject? = null
                for (i in 0 until f.length()) {
                    val o = f.getJSONObject(i)
                    if (known.isNotEmpty() && o.optString("pc") == known) pick = o
                }
                if (pick == null && f.length() == 1) pick = f.getJSONObject(0)
                if (pick == null) {
                    setErr(app, if (f.length() > 1) "Bir nechta kompyuter topildi — «Ulash»ni bosib tanlang"
                                else "Kompyuter topilmadi — Ish jadvali ochiq va bitta Wi‑Fi'da bo'lsin")
                    return@Thread
                }
                autoPhase = "pair"
                changed()
                val r = pair(app, pick.getString("ip"))
                if (!r.optBoolean("ok")) {
                    val e = r.optString("err")
                    if (e.contains("rad etildi")) pr.edit().putLong("declined", System.currentTimeMillis()).apply()
                    setErr(app, e)
                }
            } catch (_: Exception) {
            } finally {
                autoPhase = ""
                changed()
                main.post { kick(app) }
            }
        }.apply { isDaemon = true; name = "DalaAuto" }.start()
    }

    // ---------------- Navbat ----------------
    private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(60)

    fun push(ctx: Context, id: String, json: String) {
        val f = File(qdir(ctx), safe(id) + ".json")
        val tmp = File(qdir(ctx), safe(id) + ".tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        changed()
        kick(ctx)
    }

    fun kick(ctx: Context) {
        val app = ctx.applicationContext
        registerNet(app)
        if (token(app).isEmpty()) { autoConnect(app); return }
        if (busy) return
        if (qdir(app).list()?.none { it.endsWith(".json") } != false) return
        busy = true
        worker.execute { drain(app) }
    }

    private fun registerNet(ctx: Context) {
        if (netRegistered) return
        netRegistered = true
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { main.postDelayed({ kick(ctx) }, 4000) }
                })
        } catch (_: Exception) {}
    }

    private fun planRetry(ctx: Context) {
        if (retryPlanned) return
        retryPlanned = true
        main.postDelayed({ retryPlanned = false; kick(ctx) }, 120_000)
    }

    private fun drain(ctx: Context) {
        changed()
        var failed = false
        try {
            var pass = 0
            while (!failed && pass++ < 4) {
                val files = qdir(ctx).listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.lastModified() } ?: break
                if (files.isEmpty()) break
                for (f in files) {
                    val ok = try { sendOne(ctx, f) }
                    catch (e: OutOfMemoryError) { setErr(ctx, "Xotira yetmadi — bu ishda fayllar juda katta"); false }
                    catch (e: Exception) { setErr(ctx, e.message ?: "Xato"); false }
                    if (!ok) { failed = true; break }
                }
            }
        } finally {
            busy = false
            changed()
            if (failed && token(ctx).isNotEmpty()) planRetry(ctx)
            else if (!failed) main.post { kick(ctx) }   // yuborish paytida navbatga yangi ish tushgan bo'lsa
        }
    }

    private fun sha1(b: ByteArray) = MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }

    private fun dataBytes(s: String): ByteArray? {
        val k = s.indexOf(',')
        if (!s.startsWith("data:") || k < 0) return null
        return if (s.substring(0, k).endsWith(";base64")) Base64.decode(s.substring(k + 1), Base64.DEFAULT)
        else java.net.URLDecoder.decode(s.substring(k + 1), "UTF-8").toByteArray()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun sendOne(ctx: Context, f: File): Boolean {
        val stamp = f.lastModified()
        val len0 = f.length()
        val j = JSONObject(f.readText())
        val rec = j.getJSONObject("rec")
        val id = rec.getString("id")
        val arr = j.getJSONArray("files")
        val items = LinkedHashMap<String, ByteArray>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val path = o.optString("p")
            if (path.isEmpty()) continue
            val b = if (o.has("text")) o.getString("text").toByteArray(Charsets.UTF_8) else (try { dataBytes(o.optString("data")) } catch (_: Exception) { null }) ?: continue
            items[path] = b
        }
        val man = JSONArray()
        items.forEach { (path, b) -> man.put(JSONObject().put("p", path).put("h", sha1(b)).put("n", b.size)) }
        val tok = token(ctx)
        val net = wifi(ctx)?.first ?: run { setErr(ctx, "Wi‑Fi yo'q — ulanganda yuboriladi"); return false }
        val route = if (rec.optString("section") == "usta") "/dala/usta" else "/dala"
        val beginBody = JSONObject().put("rec", rec).put("files", man).toString().toByteArray()
        var r = try { http(net, "POST", "http://${host(ctx)}:$PORT$route/begin", beginBody, tok) }
        catch (e: Exception) {
            if (rescan(ctx)) http(net, "POST", "http://${host(ctx)}:$PORT$route/begin", beginBody, tok)
            else { setErr(ctx, "Kompyuter topilmadi — Ish jadvali ochiq va bitta Wi‑Fi'da bo'lsin"); return false }
        }
        if (r.first == 401) { p(ctx).edit().putString("token", "").apply(); setErr(ctx, "Kompyuterda uzilgan — qayta ulang"); return false }
        if (r.first != 200) { setErr(ctx, errOf(r.second, r.first)); return false }
        val base = "http://${host(ctx)}:$PORT$route"
        val need = JSONObject(r.second).optJSONArray("need") ?: JSONArray()
        for (i in 0 until need.length()) {
            val path = need.getString(i)
            val b = items[path] ?: continue
            r = http(net, "PUT", "$base/file?rec=${enc(id)}&p=${enc(path)}", b, tok, 2500, 120000)
            if (r.first != 200) { setErr(ctx, errOf(r.second, r.first)); return false }
        }
        r = http(net, "POST", "$base/done", JSONObject().put("rec", id).put("files", JSONArray(items.keys.toList())).toString().toByteArray(), tok)
        if (r.first != 200) { setErr(ctx, errOf(r.second, r.first)); return false }
        val d = JSONObject(r.second)
        val pr = p(ctx)
        val res = try { JSONObject(pr.getString("res", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        res.put(id, JSONObject().put("dir", d.optString("dir")).put("task", d.optString("task")).put("at", System.currentTimeMillis()))
        pr.edit().putString("res", res.toString()).putLong("last", System.currentTimeMillis()).putString("err", "").apply()
        if (f.lastModified() == stamp && f.length() == len0) f.delete()
        changed()
        return true
    }
}
