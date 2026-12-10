package com.jorgepnt.pintotv

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Merkt sich Abstürze, damit sie beim nächsten Start angezeigt werden können */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
                File(filesDir, "crash.txt").writeText("${appVersion(this)} · Thread ${t.name}\n$sw")
            } catch (_: Throwable) { }
            prev?.uncaughtException(t, e)
        }
        startWatchdog()
        Sync.install(this)
    }

    /** Wächter: merkt, wenn die Bedienung (Hauptablauf) länger als 2 s hängt, und speichert die Stelle */
    private fun startWatchdog() {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread({
            var lastSaved = 0L
            while (true) {
                val tick = java.util.concurrent.atomic.AtomicBoolean(false)
                main.post { tick.set(true) }
                Thread.sleep(2000)
                if (!tick.get()) {
                    // solange der Hauptablauf hängt, jede Sekunde nachsehen, wo er steckt
                    var waited = 2000L
                    var saved = false
                    while (!tick.get()) {
                        val now = System.currentTimeMillis()
                        if (!saved && now - lastSaved > 20_000) {
                            try {
                                val lines = android.os.Looper.getMainLooper().thread.stackTrace.map { it.toString() }
                                val mine = lines.filter { it.contains("pintotv") || it.contains("media3") }.take(10)
                                // kurze Hänger nur im Android-System (Bildschirm aus, Grafik) nicht melden – lange schon
                                if (mine.isNotEmpty() || waited >= 5000) {
                                    val txt = "${appVersion(this)} · Bedienung hing > ${waited / 1000} s" + (if (mine.isEmpty()) " (im System)" else "") + "\n" +
                                        (if (mine.isNotEmpty()) mine.joinToString("\n") + "\n—\n" else "") + lines.take(12).joinToString("\n")
                                    java.io.File(filesDir, "hang.txt").writeText(txt)
                                    saved = true; lastSaved = now
                                }
                            } catch (_: Throwable) { }
                        }
                        Thread.sleep(1000); waited += 1000
                    }
                }
                Thread.sleep(500)
            }
        }, "PintoTV-Waechter").apply { isDaemon = true; start() }
    }

    companion object {
        /** warum wurde die App zuletzt beendet? (Android 11+, erfasst auch Speichermangel, „reagiert nicht“ und Decoder-Abstürze) */
        fun lastExitProblem(ctx: android.content.Context): String? {
            if (android.os.Build.VERSION.SDK_INT < 30) return null
            return try {
                val am = ctx.getSystemService(android.app.ActivityManager::class.java)
                val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() ?: return null
                val sp = ctx.getSharedPreferences("pintotv", android.content.Context.MODE_PRIVATE)
                if (info.timestamp <= sp.getLong("exitSeen", 0)) return null
                sp.edit().putLong("exitSeen", info.timestamp).apply()
                val why = when (info.reason) {
                    android.app.ApplicationExitInfo.REASON_CRASH -> "Absturz (Java)"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "Absturz im System/Decoder (nativ)"
                    android.app.ApplicationExitInfo.REASON_ANR -> "App reagierte nicht (ANR)"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "Speicher voll (vom System beendet)"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Zu hoher Verbrauch (vom System beendet)"
                    android.app.ApplicationExitInfo.REASON_SIGNALED -> "Vom System beendet (Signal ${info.status})"
                    else -> return null // normales Beenden
                }
                // im Hintergrund beendet (App war nicht offen, z. B. Speicher für andere Apps freigemacht): kein Fehler, nicht melden
                val fg = info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                if (!fg && info.reason != android.app.ApplicationExitInfo.REASON_CRASH && info.reason != android.app.ApplicationExitInfo.REASON_CRASH_NATIVE &&
                    info.reason != android.app.ApplicationExitInfo.REASON_ANR) return null
                // Hänger im Hintergrund (App war nicht zu sehen, „bg anr“): hat niemand bemerkt – nicht melden
                if (info.reason == android.app.ApplicationExitInfo.REASON_ANR && (!fg || (info.description ?: "").contains("bg anr"))) return null
                val time = java.text.SimpleDateFormat("dd.MM. HH:mm:ss", java.util.Locale.GERMANY).format(java.util.Date(info.timestamp))
                var text = "$why · " + (if (fg) "App war im Vordergrund" else "App war im Hintergrund") + "\n$time · Speicher ${info.pss / 1024} MB (RSS ${info.rss / 1024} MB)\n${info.description ?: ""}"
                try {
                    info.traceInputStream?.bufferedReader()?.use { r ->
                        val lines = r.readLines()
                        // 1) Grund laut Android („Subject: Input dispatching timed out …“)
                        val subject = lines.filter { it.startsWith("Subject") || it.contains("Reason") }.take(2)
                        // 2) alle Abläufe, die in PintoTV oder im Player stecken – mit Name des Ablaufs
                        val interesting = ArrayList<String>()
                        var thread = ""
                        var shownFor = ""
                        for (l in lines) {
                            if (l.startsWith("\"")) thread = l.substringBefore(" prio").take(40)
                            if (thread.contains("Waechter")) continue   // unser eigener Wächter ist kein Fehler
                            val t = l.trim()
                            if (t.startsWith("at ") && (t.contains("pintotv") || t.contains("media3") || t.contains("exoplayer") ||
                                        t.contains("FileOutputStream") || t.contains("MediaCodec") || t.contains("Surface"))) {
                                if (shownFor != thread) { interesting.add("▶ $thread"); shownFor = thread }
                                if (interesting.size < 22) interesting.add("  " + t.removePrefix("at ").take(90))
                            }
                        }
                        // 3) Hauptablauf (Java-Teil)
                        // Hauptablauf zuerst – der hängt bei einem ANR; bis zur ersten PintoTV-Zeile (oder 10 Zeilen)
                        val mainAll = lines.dropWhile { !it.startsWith("\"main\"") }.drop(1).takeWhile { !it.startsWith("\"") }
                            .map { it.trim() }.filter { it.startsWith("at ") || it.startsWith("native:") || it.startsWith("- ") }
                        val firstMine = mainAll.indexOfFirst { it.contains("pintotv") }
                        val main = mainAll.take(if (firstMine in 0..14) firstMine + 3 else 10).map { "  " + it.removePrefix("at ").take(90) }
                        text = subject.joinToString("\n") + "\n" + text + "\n\n▶ main (hing):\n" + main.joinToString("\n") + "\n\n" +
                            (if (interesting.isNotEmpty()) interesting.joinToString("\n") else "(keine PintoTV-/Player-Abläufe aktiv)")
                    }
                } catch (_: Throwable) { }
                text.trim()
            } catch (e: Throwable) { null }
        }

        fun takeHang(app: android.content.Context): String? {
            val f = File(app.filesDir, "hang.txt")
            if (!f.exists()) return null
            val s = f.readText(); f.delete(); return s
        }

        fun takeCrash(app: android.content.Context): String? {
            val f = File(app.filesDir, "crash.txt")
            if (!f.exists()) return null
            val s = f.readText(); f.delete()
            // nur die wichtigen Zeilen (eigener Code zuerst)
            val lines = s.lines()
            val head = lines.take(3)
            val mine = lines.filter { it.contains("pintotv") }.take(8)
            val cause = lines.filter { it.startsWith("Caused by") }.take(2)
            return (head + cause + mine).distinct().joinToString("\n")
        }
    }
}
