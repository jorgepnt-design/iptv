package com.jorgepnt.pintotv

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Abgleich mit iPhone / Laptop (PintoTV im Browser) und anderen Fernsehern über einen Sync-Code.
 * Jede Einstellung wird einzeln abgeglichen – die neuere Änderung gewinnt.
 */
object Sync {
    private const val API = "https://ylbfimgvfnhlwtjxwvov.supabase.co/rest/v1/rpc/"
    private const val KEY = "sb_publishable_MBPdek1YNta-vJ6gYftzlw_nfzTuoL8"
    const val WEB = "https://pintotv-setup.vercel.app/app"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val CODE = Regex("^PS-[A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4}$")

    private val EXACT = setOf("playlists", "favlists", "fav_urls", "favs", "people", "send_templates", "sortName", "favByCountry")
    private val PREFIX = listOf("hidden_", "shown_", "allowc_", "pos_", "dur_", "resinfo_", "gorder_", "corder_", "chnum_", "recent_", "ua_", "uafix_", "fav_")
    fun synced(k: String) = k in EXACT || PREFIX.any { k.startsWith(it) }

    /** wird auf dem Hauptablauf aufgerufen, wenn von anderen Geräten etwas übernommen wurde */
    @Volatile var onChanged: ((Set<String>) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val main = Handler(Looper.getMainLooper())
    /** gerade von außen übernommene Werte – nicht wieder als eigene Änderung hochladen */
    private val ignore = ConcurrentHashMap<String, Int>()
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private lateinit var app: Context

    private fun sp() = app.getSharedPreferences("pintotv", Context.MODE_PRIVATE)
    private fun dev() = app.getSharedPreferences("pintotv_device", Context.MODE_PRIVATE)

    fun code(): String? = dev().getString("sync_code", null)
    fun lastSync(): Long = dev().getLong("sync_last", 0)
    fun lastError(): String? = dev().getString("sync_err", null)

    fun install(ctx: Context) {
        app = ctx.applicationContext
        if (listener != null) return
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
            if (k == null || !synced(k)) return@OnSharedPreferenceChangeListener
            val n = ignore[k]
            if (n != null) { if (n <= 1) ignore.remove(k) else ignore[k] = n - 1; return@OnSharedPreferenceChangeListener }
            if (code() == null) return@OnSharedPreferenceChangeListener
            markDirty(listOf(k))
            schedulePush()
        }
        listener = l
        sp().registerOnSharedPreferenceChangeListener(l)
    }

    @Synchronized private fun dirty(): JSONObject = try { JSONObject(dev().getString("sync_dirty", "{}")!!) } catch (e: Exception) { JSONObject() }
    @Synchronized private fun markDirty(keys: Collection<String>, t: Long = System.currentTimeMillis()) {
        val d = dirty(); keys.forEach { d.put(it, t) }
        dev().edit().putString("sync_dirty", d.toString()).apply()
    }

    private val pushTask = Runnable { scope.launch { runCatching { run() } } }
    private fun schedulePush() { main.removeCallbacks(pushTask); main.postDelayed(pushTask, 15000) }

    fun newCode(): String {
        val r = SecureRandom()
        fun part() = (1..4).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("")
        return "PS-${part()}-${part()}-${part()}"
    }

    fun normalize(s: String): String? {
        val c = s.uppercase().filter { it.isLetterOrDigit() }.removePrefix("PS")
        if (c.length != 12) return null
        val r = "PS-${c.substring(0, 4)}-${c.substring(4, 8)}-${c.substring(8, 12)}"
        return if (CODE.matches(r)) r else null
    }

    /** dieses Gerät als erstes einrichten: alles hochladen */
    suspend fun start(code: String) {
        dev().edit().putString("sync_code", code).putLong("sync_ver", 0).putString("sync_dirty", "{}").commit()
        markDirty(sp().all.keys.filter { synced(it) })
        run()
    }

    /** einem bestehenden Sync-Code beitreten: was dort liegt, hat Vorrang; nur Eigenes, das dort fehlt, wird ergänzt */
    suspend fun join(code: String): Boolean {
        dev().edit().putString("sync_code", code).putLong("sync_ver", 0).putString("sync_dirty", "{}").commit()
        val res = call("pintotv_sync_pull", JSONObject().put("k", code).put("since", 0))
        if (!res.optBoolean("exists", false)) { markDirty(sp().all.keys.filter { synced(it) }); run(); return false }
        val ch = res.optJSONObject("changes") ?: JSONObject()
        val changed = apply(ch, force = true)
        dev().edit().putLong("sync_ver", res.optLong("ver")).commit()
        val missing = sp().all.keys.filter { synced(it) && !ch.has(it) }
        if (missing.isNotEmpty()) markDirty(missing, 1) // ältester Stand: verdrängt nichts
        run()
        notify(changed)
        return true
    }

    fun stop() {
        dev().edit().remove("sync_code").remove("sync_ver").remove("sync_dirty").remove("sync_err").apply()
    }

    /** Änderungen hochladen und Neues von den anderen Geräten holen */
    suspend fun run(): Set<String> = lock.withLock {
        val code = code() ?: return@withLock emptySet()
        try {
            val d = dirty()
            val all = sp().all
            val changes = JSONObject()
            val sentT = HashMap<String, Long>()
            d.keys().forEach { k ->
                val t = d.optLong(k)
                sentT[k] = t
                changes.put(k, encode(all[k]).put("t", t))
            }
            val since = dev().getLong("sync_ver", 0)
            val res = call(if (changes.length() > 0) "pintotv_sync_push" else "pintotv_sync_pull",
                JSONObject().put("k", code).put("since", since).apply { if (changes.length() > 0) put("changes", changes) })
            // was hochgeladen wurde und sich seitdem nicht wieder geändert hat, ist erledigt
            synchronized(this) {
                val now = dirty()
                sentT.forEach { (k, t) -> if (now.optLong(k, -1) == t) now.remove(k) }
                dev().edit().putString("sync_dirty", now.toString()).apply()
            }
            val ch = res.optJSONObject("changes") ?: JSONObject()
            val changed = apply(ch, force = false, ownT = sentT)
            dev().edit().putLong("sync_ver", res.optLong("ver", since)).putLong("sync_last", System.currentTimeMillis()).remove("sync_err").apply()
            notify(changed)
            changed
        } catch (e: Exception) {
            dev().edit().putString("sync_err", e.message ?: "Fehler").apply()
            throw e
        }
    }

    private fun notify(changed: Set<String>) {
        if (changed.isEmpty()) return
        main.post { onChanged?.invoke(changed) }
    }

    private fun encode(v: Any?): JSONObject = when (v) {
        null -> JSONObject().put("d", true)
        is String -> JSONObject().put("ty", "s").put("v", v)
        is Boolean -> JSONObject().put("ty", "b").put("v", v)
        is Int -> JSONObject().put("ty", "i").put("v", v)
        is Long -> JSONObject().put("ty", "l").put("v", v)
        is Float -> JSONObject().put("ty", "f").put("v", v.toDouble())
        is Set<*> -> JSONObject().put("ty", "set").put("v", JSONArray(v.map { it.toString() }))
        else -> JSONObject().put("ty", "s").put("v", v.toString())
    }

    /** Werte der anderen Geräte übernehmen (nur wenn sie neuer sind als eine eigene, noch offene Änderung) */
    private fun apply(ch: JSONObject, force: Boolean, ownT: Map<String, Long> = emptyMap()): Set<String> {
        val d = dirty()
        val e = sp().edit()
        val changed = HashSet<String>()
        val cur = sp().all
        ch.keys().forEach { k ->
            if (!synced(k)) return@forEach
            val o = ch.optJSONObject(k) ?: return@forEach
            val t = o.optLong("t")
            if (ownT[k] == t) return@forEach                 // eigene Änderung kommt zurück
            if (!force && d.has(k) && d.optLong(k) > t) return@forEach   // eigene ist neuer
            val old = cur[k]
            if (o.optBoolean("d")) {
                if (old == null) return@forEach
                ignore.merge(k, 1, Int::plus); e.remove(k)
            } else {
                val nv: Any = when (o.optString("ty")) {
                    "b" -> o.optBoolean("v"); "i" -> o.optInt("v"); "l" -> o.optLong("v")
                    "f" -> o.optDouble("v").toFloat()
                    "set" -> o.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet<String>()
                    else -> o.optString("v")
                }
                if (nv == old) return@forEach
                ignore.merge(k, 1, Int::plus)
                when (nv) {
                    is Boolean -> e.putBoolean(k, nv); is Int -> e.putInt(k, nv); is Long -> e.putLong(k, nv)
                    is Float -> e.putFloat(k, nv)
                    is Set<*> -> e.putStringSet(k, nv.map { it.toString() }.toSet())
                    else -> e.putString(k, nv.toString())
                }
            }
            if (d.has(k)) d.remove(k)
            changed.add(k)
        }
        if (changed.isNotEmpty()) {
            e.commit()
            synchronized(this) {
                val now = dirty(); changed.forEach { now.remove(it) }
                dev().edit().putString("sync_dirty", now.toString()).apply()
            }
        }
        return changed
    }

    private fun call(fn: String, body: JSONObject): JSONObject {
        val c = URL(API + fn).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("apikey", KEY)
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(txt).optString("message") } catch (e: Exception) { txt }
            throw Exception("Sync-Server: ${msg.ifBlank { "Fehler $code" }}")
        }
        return JSONObject(txt)
    }
}
