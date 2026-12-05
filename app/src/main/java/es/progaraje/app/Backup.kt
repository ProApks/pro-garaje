package es.progaraje.app

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Copias de seguridad de Pro Garaje (y de lo que las otras apps Pro comparten con el Código Pro).
 *
 * - El archivo es un JSON: {tipo, v: 2, fecha, auto, garaje: {…datos de Pro Garaje…}, otras: {maps:{t,d}, radio:{t,d}, inicio:{t,d}, obd:{t,d}}}
 * - «otras» lo rellena la pantalla (app.js) leyendo los canales del Código Pro, como mucho una vez al día.
 * - Copia automática cada 7 días en Descargas («ProGaraje-auto-AAAA-MM-DD.json»), se guardan las 8 últimas.
 *   La lanza la alarma diaria de los avisos (Reminders) y también al abrir la app.
 * - Sin cifrar a propósito: si se pierden el móvil y la pantalla, también se pierde el Código Pro,
 *   y una copia cifrada con él ya no se podría abrir.
 */
object Backup {

    private const val WEEK = 7L * 24 * 60 * 60 * 1000
    private const val KEEP = 8
    const val AUTO_PREFIX = "ProGaraje-auto-"
    const val MANUAL_PREFIX = "ProGaraje-copia-"

    private fun prefs(c: Context) = Reminders.prefs(c)

    /** De serie encendida en el móvil (Android 10 o más) y apagada en pantallas de coche antiguas (Android 9 o menos). */
    fun autoOn(c: Context): Boolean = prefs(c).getBoolean("autoBackup", Build.VERSION.SDK_INT >= 29)

    fun setAuto(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("autoBackup", on).apply()
    }

    fun saveOtras(c: Context, json: String) {
        prefs(c).edit().putString("otras", json).apply()
    }

    fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Texto del archivo de copia, o null si todavía no hay datos. */
    fun build(c: Context, auto: Boolean): String? {
        val data = prefs(c).getString("data", "") ?: ""
        if (data.isEmpty()) return null
        return try {
            val o = JSONObject()
            o.put("tipo", "ProGaraje-copia")
            o.put("v", 2)
            o.put("fecha", System.currentTimeMillis())
            o.put("auto", auto)
            o.put("garaje", JSONObject(data))
            o.put("otras", try { JSONObject(prefs(c).getString("otras", "{}") ?: "{}") } catch (_: Exception) { JSONObject() })
            o.toString()
        } catch (_: Exception) {
            null
        }
    }

    fun canWriteDownloads(c: Context): Boolean =
        Build.VERSION.SDK_INT >= 29 ||
                c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Guarda un archivo en la carpeta Descargas. En Android 9 o anterior hace falta el permiso de almacenamiento. */
    fun writeDownloads(c: Context, name: String, text: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                c.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } ?: return false
            } else {
                if (!canWriteDownloads(c)) return false
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, name).writeText(text, Charsets.UTF_8)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Copia hecha a mano («Hacer copia ahora»). Devuelve el nombre del archivo o "" si falló. */
    fun manual(c: Context): String {
        val text = build(c, false) ?: return ""
        val name = MANUAL_PREFIX + today() + ".json"
        if (!writeDownloads(c, name, text)) return ""
        prefs(c).edit().putLong("copyLast", System.currentTimeMillis()).putString("copyKind", "manual").apply()
        return name
    }

    /** Copia automática si toca (cada 7 días). Devuelve true si ha hecho una. */
    fun maybeAuto(c: Context): Boolean {
        val p = prefs(c)
        if (!autoOn(c)) return false
        val now = System.currentTimeMillis()
        // margen de 2 h para que la alarma diaria (siempre a la misma hora) no se la salte por minutos
        if (now - p.getLong("autoLast", 0L) < WEEK - 2 * 3600_000L) return false
        if (!canWriteDownloads(c)) {
            p.edit().putBoolean("autoNeedsPerm", true).apply()
            return false
        }
        val text = build(c, true) ?: return false
        if (!writeDownloads(c, AUTO_PREFIX + today() + ".json", text)) return false
        p.edit()
            .putLong("autoLast", now)
            .putLong("copyLast", now)
            .putString("copyKind", "auto")
            .putBoolean("autoNeedsPerm", false)
            .apply()
        prune(c)
        return true
    }

    /** Deja solo las 8 copias automáticas más nuevas (las hechas a mano no se tocan). */
    private fun prune(c: Context) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val found = ArrayList<Pair<String, Long>>()
                c.contentResolver.query(
                    col, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
                    MediaStore.Downloads.DISPLAY_NAME + " LIKE ?", arrayOf("$AUTO_PREFIX%"), null
                )?.use { cur ->
                    while (cur.moveToNext()) found.add(cur.getString(1) to cur.getLong(0))
                }
                found.sortedByDescending { it.first }.drop(KEEP).forEach {
                    try { c.contentResolver.delete(ContentUris.withAppendedId(col, it.second), null, null) } catch (_: Exception) { }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                (dir.listFiles { f -> f.name.startsWith(AUTO_PREFIX) } ?: arrayOf())
                    .sortedByDescending { it.name }.drop(KEEP).forEach { it.delete() }
            }
        } catch (_: Exception) {
        }
    }

    /** Copia guardada fuera del móvil (Drive u otro sitio). */
    fun markOutside(c: Context) {
        val now = System.currentTimeMillis()
        prefs(c).edit().putLong("outsideLast", now).putLong("copyLast", now).putString("copyKind", "fuera").apply()
    }

    /** Estado para la pantalla de Ajustes. */
    fun info(c: Context): String {
        val p = prefs(c)
        return JSONObject()
            .put("on", autoOn(c))
            .put("last", p.getLong("copyLast", 0L))
            .put("kind", p.getString("copyKind", ""))
            .put("autoLast", p.getLong("autoLast", 0L))
            .put("outside", p.getLong("outsideLast", 0L))
            .put("needsPerm", autoOn(c) && !canWriteDownloads(c))
            .toString()
    }
}
