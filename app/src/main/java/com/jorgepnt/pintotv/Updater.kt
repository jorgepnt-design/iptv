package com.jorgepnt.pintotv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Updates direkt in der App: prüft GitHub, lädt die neue APK und startet die Installation */
object Updater {
    private const val VERSION_URL = "https://github.com/jorgepnt-design/iptv/raw/main/version.json"

    class Info(val code: Int, val name: String, val url: String, val notes: String)

    private fun currentCode(a: Activity): Long = try {
        val pi = a.packageManager.getPackageInfo(a.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (e: Exception) { 0 }

    private fun readInfo(url: String, raw: Boolean): Info? = try {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 6000
        c.useCaches = false
        c.setRequestProperty("Cache-Control", "no-cache")
        if (raw) c.setRequestProperty("Accept", "application/vnd.github.raw")
        val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        Info(o.getInt("versionCode"), o.getString("versionName"), o.getString("url"), o.optString("notes"))
    } catch (e: Exception) { null }

    /** neueste Version: GitHub-Schnittstelle (sofort aktuell) und die normale Datei (kann ein paar Minuten alt sein) – die höhere gewinnt */
    private fun latest(): Info? {
        val api = readInfo("https://api.github.com/repos/jorgepnt-design/iptv/contents/version.json?ref=main&t=${System.currentTimeMillis()}", true)
        val rawFile = readInfo("$VERSION_URL?t=${System.currentTimeMillis()}", false)
        return listOfNotNull(api, rawFile).maxByOrNull { it.code }
    }

    /** quiet = beim Start: nur melden, wenn es etwas Neues gibt */
    /** nur ein Update-Fenster bzw. ein Download gleichzeitig (sonst überschreiben sich zwei Downloads gegenseitig) */
    @Volatile private var offering = false
    @Volatile private var busy = false
    /** eigener Ablauf für den Download – läuft weiter, auch wenn der Bildschirm wechselt */
    private val dlScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)

    fun check(a: Activity, scope: CoroutineScope, quiet: Boolean) {
        if (busy) { if (!quiet) toast(a, "Update wird bereits geladen …"); return }
        if (offering) { if (!quiet) toast(a, "Das Update-Fenster ist schon offen"); return }
        scope.launch {
            val info = withContext(Dispatchers.IO) { latest() }
            if (a.isFinishing) return@launch
            if (info == null) { if (!quiet) toast(a, "Update-Server nicht erreichbar"); return@launch }
            if (info.code <= currentCode(a)) { if (!quiet) toast(a, "PintoTV ist aktuell (${appVersion(a)})"); return@launch }
            if (offering || busy) return@launch
            offering = true
            AlertDialog.Builder(a)
                .setOnDismissListener { offering = false }
                .setTitle("Update verfügbar: PintoTV v${info.name}")
                .setMessage("Installiert: ${appVersion(a)}\n\n${info.notes}".trim())
                .setPositiveButton("Jetzt installieren") { _, _ ->
                    // direkt vor dem Laden nochmal nachsehen – es könnte schon eine noch neuere Version geben
                    if (busy) return@setPositiveButton
                    busy = true
                    dlScope.launch {
                        val newest = withContext(Dispatchers.IO) { latest() }?.takeIf { it.code > info.code } ?: info
                        if (!a.isFinishing) download(a, dlScope, newest) else busy = false
                    }
                }
                .setNegativeButton("Später", null)
                .show()
        }
    }

    private fun download(a: Activity, scope: CoroutineScope, info: Info) {
        if (Build.VERSION.SDK_INT >= 26 && !a.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(a)
                .setTitle("Erlaubnis nötig")
                .setMessage("Damit PintoTV sich selbst aktualisieren kann, im nächsten Fenster „Apps aus dieser Quelle zulassen“ einschalten. Danach zurück und nochmal „Nach Updates suchen“.")
                .setPositiveButton("Einstellungen öffnen") { _, _ ->
                    try { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))) }
                    catch (e: Exception) { toast(a, "Bitte in den Einstellungen bei PintoTV „Unbekannte Apps installieren“ erlauben") }
                }
                .setNegativeButton("Abbrechen", null).show()
            busy = false
            return
        }
        val dlg = AlertDialog.Builder(a).setTitle("Update wird geladen").setMessage("Starte …").setCancelable(false).create()
        dlg.show()
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                try {
                    val dir = File(a.cacheDir, "updates").apply { mkdirs() }
                    dir.listFiles()?.filter { !it.name.endsWith("-${info.code}.apk") }?.forEach { it.delete() }
                    val f = File(dir, "pintotv-update-${info.code}.apk")
                    f.delete()
                    // bricht die Verbindung mittendrin ab, automatisch an der Stelle weiterladen (bis zu 6 Versuche)
                    var total = -1L
                    var attempt = 0
                    while (true) {
                        val have = if (f.exists()) f.length() else 0L
                        if (total > 0 && have >= total) break
                        try {
                            val c = java.net.URL(info.url).openConnection() as java.net.HttpURLConnection
                            c.instanceFollowRedirects = true
                            c.connectTimeout = 15000; c.readTimeout = 30000
                            if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                            val code = c.responseCode
                            val append = have > 0 && code == 206
                            if (!append && f.exists()) f.delete()
                            val start = if (append) have else 0L
                            val len = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                            if (len > 0) total = start + len
                            c.inputStream.use { inp ->
                                java.io.FileOutputStream(f, append).use { out ->
                                    val buf = ByteArray(64 * 1024)
                                    var done = start
                                    var last = 0L
                                    while (true) {
                                        val n = inp.read(buf); if (n < 0) break
                                        out.write(buf, 0, n); done += n
                                        val now = System.currentTimeMillis()
                                        if (now - last > 300) {
                                            last = now
                                            val t = total; val d = done
                                            a.runOnUiThread { if (!a.isFinishing) try { dlg.setMessage(if (t > 0) "${mb(d)} von ${mb(t)}  ·  ${d * 100 / t} %" else mb(d)) } catch (_: Exception) { } }
                                        }
                                    }
                                }
                            }
                            if (total <= 0 || f.length() >= total) break   // vollständig
                        } catch (e: Exception) {
                            if (++attempt >= 6) throw e
                            a.runOnUiThread { if (!a.isFinishing) try { dlg.setMessage("Verbindung unterbrochen – lade weiter … (Versuch ${attempt + 1})") } catch (_: Exception) { } }
                            Thread.sleep(1500)
                        }
                    }
                    if (total > 0 && f.length() != total) throw java.io.IOException("unvollständig")
                    f
                } catch (e: Exception) { null }
            }
            try { dlg.dismiss() } catch (_: Exception) { }
            busy = false
            // über die App selbst starten – klappt auch, wenn der Bildschirm inzwischen gewechselt hat
            val app = a.applicationContext
            if (file == null || file.length() < 100_000) { Toast.makeText(app, "Download fehlgeschlagen – bitte nochmal versuchen", Toast.LENGTH_LONG).show(); return@launch }
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            try { app.startActivity(i) } catch (e: Exception) { Toast.makeText(app, "Installation konnte nicht gestartet werden: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun toast(a: Activity, t: String) = Toast.makeText(a, t, Toast.LENGTH_LONG).show()
}
