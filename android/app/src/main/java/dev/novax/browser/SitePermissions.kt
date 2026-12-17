package dev.novax.browser

import android.content.SharedPreferences
import org.json.JSONObject

/** Разрешения для каждого сайта, как в Firefox: Спрашивать / Разрешить / Заблокировать. */
class SitePermissions(private val prefs: SharedPreferences) {

    companion object {
        const val ASK = 0
        const val ALLOW = 1
        const val BLOCK = 2

        const val CAMERA = "camera"
        const val MIC = "mic"
        const val GEO = "geo"
        const val POPUP = "popup"
        const val AUTOPLAY = "autoplay"

        val ALL = listOf(CAMERA, MIC, GEO, POPUP, AUTOPLAY)

        fun label(perm: String) = when (perm) {
            CAMERA -> "Камера"
            MIC -> "Микрофон"
            GEO -> "Местоположение"
            POPUP -> "Всплывающие окна"
            AUTOPLAY -> "Автовоспроизведение"
            else -> perm
        }

        fun stateLabel(perm: String, state: Int) = when (state) {
            ALLOW -> "Разрешено"
            BLOCK -> "Заблокировано"
            else -> if (perm == POPUP || perm == AUTOPLAY) "Блокировать (по умолчанию)" else "Спрашивать"
        }

        /** Варианты выбора для диалога: (состояние, подпись). */
        fun choices(perm: String): List<Pair<Int, String>> =
            if (perm == POPUP || perm == AUTOPLAY) {
                listOf(ASK to "По умолчанию (блокировать)", ALLOW to "Разрешить")
            } else {
                listOf(ASK to "Спрашивать", ALLOW to "Разрешить", BLOCK to "Заблокировать")
            }
    }

    private fun load(): JSONObject =
        try { JSONObject(prefs.getString("site_perms", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }

    private fun save(o: JSONObject) {
        prefs.edit().putString("site_perms", o.toString()).apply()
    }

    fun get(host: String?, perm: String): Int {
        if (host.isNullOrEmpty()) return ASK
        return load().optJSONObject(host)?.optInt(perm, ASK) ?: ASK
    }

    fun set(host: String?, perm: String, state: Int) {
        if (host.isNullOrEmpty()) return
        val o = load()
        val site = o.optJSONObject(host) ?: JSONObject()
        if (state == ASK) site.remove(perm) else site.put(perm, state)
        if (site.length() == 0) o.remove(host) else o.put(host, site)
        save(o)
    }

    fun clear(host: String?) {
        if (host.isNullOrEmpty()) return
        val o = load()
        o.remove(host)
        save(o)
    }

    fun clearAll() = save(JSONObject())

    /** Сайты, для которых что-то сохранено, и краткое описание. */
    fun sites(): List<Pair<String, String>> {
        val o = load()
        val out = mutableListOf<Pair<String, String>>()
        for (host in o.keys().asSequence().sorted()) {
            val s = o.optJSONObject(host) ?: continue
            val parts = ALL.filter { s.has(it) }.map { "${label(it)}: ${stateLabel(it, s.optInt(it)).lowercase()}" }
            if (parts.isNotEmpty()) out += host to parts.joinToString("\n")
        }
        return out
    }
}
