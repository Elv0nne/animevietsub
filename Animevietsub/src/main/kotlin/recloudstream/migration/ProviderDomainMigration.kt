package recloudstream.migration

import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.DataStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

object ProviderDomainMigration {
    private const val KEY_HOST = "migrated_domain_cache"
    private const val KEY_PAIRS = "id_pairs"
    private const val KEY_HOSTS = "known_hosts"
    private const val KEY_HEALED = "healed_v44"

    private const val DUB_STEP = 1_000_000L
    private const val SEASON_STEP = 10_000L
    private const val MAX_SEASONS = 19
    private const val MAX_EPISODES = 2000
    private const val MAX_RELATIVE_EPISODE_ID = 1_073_741_824L

    private val SHORTENERS = setOf(
        "bit.ly", "tinyurl.com", "s.id", "t.co", "cutt.ly", "is.gd",
        "shorturl.at", "rebrand.ly", "goo.gl", "ow.ly", "buff.ly",
        "t.ly", "linktr.ee", "short.gy"
    )

    private val SHOW_FOLDERS = setOf(
        "result_watch_state",
        "result_watch_state_data",
        "result_subscribed_state_data",
        "result_favorites_state_data",
        "result_episode",
        "result_season",
        "result_dub",
        "result_resume_watching_2",
        "result_resume_watching",
        "download_header_cache",
        "BACKUP_download_header_cache"
    )

    private val EPISODE_FOLDERS = setOf(
        "video_pos_dur",
        "video_watch_state"
    )

    private val repairedShows: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())

    fun migrate(api: MainAPI, baseUrl: String? = null) {
        try {
            val ctx = CloudStreamApp.context ?: return
            val origin = siteOrigin(baseUrl ?: api.mainUrl) ?: return
            val host = hostOf(origin)
            if (host.isEmpty() || SHORTENERS.contains(host)) return

            val migPrefs = ctx.getSharedPreferences("${api.name}_migrated_prefs", 0)
            if (migPrefs.getString(KEY_HOST, null) != host) {
                val knownHosts = readHosts(migPrefs).toMutableSet()
                migPrefs.getString(KEY_HOST, null)?.let { knownHosts.add(it) }

                if (knownHosts.isEmpty()) {
                    val allPrefs = with(DataStore) { ctx.getSharedPrefs() }.all
                    for ((_, v) in allPrefs) {
                        val raw = v as? String ?: continue
                        if (!raw.startsWith("{")) continue
                        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                        if (obj.optString("apiName") != api.name) continue
                        val h = hostOf(obj.optString("url", ""))
                        if (h.isNotEmpty() && h != host && !SHORTENERS.contains(h)) {
                            knownHosts.add(h)
                        }
                    }
                }

                if (knownHosts.isNotEmpty()) {
                    val prefs = with(DataStore) { ctx.getSharedPrefs() }
                    val all = prefs.all
                    val edit = prefs.edit()
                    migrateSnapshot(all, edit, api, origin, host, knownHosts, migPrefs)?.invoke()
                }

                knownHosts.add(host)
                migPrefs.edit()
                    .putString(KEY_HOSTS, JSONObject.wrap(knownHosts.toList()).toString())
                    .putString(KEY_HOST, host)
                    .apply()
            }

            runCatching {
                val prefs = with(DataStore) { ctx.getSharedPrefs() }
                healOrphanedShows(api, origin, prefs.all, prefs, migPrefs)
            }
        } catch (_: Throwable) {
        }
    }

    fun repairShow(
        api: MainAPI,
        incomingUrl: String,
        realUrl: String,
        episodeCount: Int = 0
    ) {
        try {
            val ctx = CloudStreamApp.context ?: return
            val origin = siteOrigin(realUrl) ?: return
            val newId = cloudStreamId(realUrl, api.mainUrl)
            val guardKey = "${api.name}|$newId"
            if (repairedShows.contains(guardKey)) return

            val prefs = with(DataStore) { ctx.getSharedPrefs() }
            val snapshot = prefs.all
            val migPrefs = ctx.getSharedPreferences("${api.name}_migrated_prefs", 0)
            val candidates = linkedSetOf<Int>()

            val incomingId = cloudStreamId(incomingUrl, api.mainUrl)
            if (incomingId != newId) {
                candidates.add(incomingId)
            }
            val paired = readPairs(migPrefs).optInt(newId.toString(), Int.MIN_VALUE)
            if (paired != Int.MIN_VALUE) {
                candidates.add(paired)
            }
            candidates.addAll(staleParents(snapshot, newId))
            candidates.remove(newId)

            if (candidates.isNotEmpty()) {
                repairIds(api, origin, newId, candidates, episodeCount, snapshot, prefs.edit(), migPrefs)
            }
            repairedShows.add(guardKey)
        } catch (_: Throwable) {
        }
    }

    private fun migrateSnapshot(
        snapshot: Map<String, *>,
        editor: SharedPreferences.Editor,
        api: MainAPI,
        origin: String,
        host: String,
        knownHosts: Set<String>,
        migPrefs: SharedPreferences
    ): (() -> Unit)? {
        val idMap = linkedMapOf<Int, Int>()
        val fixedValues = hashMapOf<String, String>()
        var changed = false

        for ((key, value) in snapshot) {
            val raw = value as? String ?: continue
            if (!raw.startsWith("{")) continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            if (obj.optString("apiName") != api.name) continue
            val url = obj.optString("url", "")
            if (!url.startsWith("http")) continue
            val oldId = prefKeyId(key) ?: continue
            val urlHost = hostOf(url)
            if (urlHost != host && knownHosts.contains(urlHost)) {
                val newUrl = rebaseUrl(url, origin) ?: continue
                val newId = cloudStreamId(newUrl, api.mainUrl)
                obj.put("url", newUrl)
                if (oldId != newId) {
                    if (obj.optInt("id", Int.MIN_VALUE) == oldId) {
                        obj.put("id", newId)
                    }
                    idMap[oldId] = newId
                }
                fixedValues[key] = obj.toString()
                changed = true
            }
        }

        if (idMap.isNotEmpty()) {
            for ((key, value) in snapshot) {
                if (!isShowKey(key)) continue
                val oldId = prefKeyId(key) ?: continue
                val newId = idMap[oldId] ?: continue
                val raw = value as? String ?: continue
                if (!belongsTo(raw, api.name)) continue

                val newKey = "${prefFolder(key)}/$newId"
                if (newKey == key) continue
                if (hasKey(snapshot, newKey)) {
                    editor.remove(key)
                    changed = true
                } else {
                    val baseRaw = fixedValues[key] ?: raw
                    editor.putString(newKey, migrateStateJson(baseRaw, oldId, newId, origin))
                    editor.remove(key)
                    changed = true
                }
            }

            val folders = episodeFolders(snapshot)
            if (folders.isNotEmpty()) {
                for ((oldId, newId) in idMap) {
                    if (moveEpisodeKeys(snapshot, editor, folders, oldId, newId, MAX_EPISODES)) {
                        changed = true
                    }
                }
            }

            val pairs = readPairs(migPrefs)
            for ((oldId, newId) in idMap) {
                pairs.put(newId.toString(), oldId)
            }
            migPrefs.edit().putString(KEY_PAIRS, pairs.toString()).apply()
        }

        return if (changed) ({ editor.apply() }) else null
    }

    private fun healOrphanedShows(
        api: MainAPI,
        origin: String,
        snapshot: Map<String, *>,
        prefs: SharedPreferences,
        migPrefs: SharedPreferences
    ) {
        if (migPrefs.getBoolean(KEY_HEALED, false)) return
        val editor = prefs.edit()
        var changed = false

        for ((key, _) in snapshot) {
            if (prefFolderName(key) != "result_resume_watching_2") continue
            val showId = prefKeyId(key) ?: continue
            val stale = staleParents(snapshot, showId)
            if (stale.isEmpty()) continue

            val folders = episodeFolders(snapshot)
            val maxEpisode = maxEpisodeHint(snapshot, showId)

            for (oldId in stale) {
                for ((k, v) in snapshot) {
                    if (!isShowKey(k)) continue
                    if (prefKeyId(k) != oldId) continue
                    val raw = v as? String ?: continue
                    if (!belongsTo(raw, api.name)) continue
                    val newKey = "${prefFolder(k)}/$showId"
                    if (newKey != k && !hasKey(snapshot, newKey)) {
                        editor.putString(newKey, migrateStateJson(raw, oldId, showId, origin))
                        editor.remove(k)
                        changed = true
                    }
                }

                for ((k, v) in snapshot) {
                    if (!isShowKey(k)) continue
                    if (prefKeyId(k) != showId) continue
                    val raw = v as? String ?: continue
                    val fixed = migrateStateJson(raw, oldId, showId, origin)
                    if (fixed != raw) {
                        editor.putString(k, fixed)
                        changed = true
                    }
                }

                if (moveEpisodeKeys(snapshot, editor, folders, oldId, showId, maxEpisode)) {
                    changed = true
                }
            }
        }

        if (changed) editor.apply()
        migPrefs.edit().putBoolean(KEY_HEALED, true).apply()
    }

    private fun maxEpisodeHint(snapshot: Map<String, *>, showId: Int): Int {
        var max = 0
        for ((key, value) in snapshot) {
            if (prefKeyId(key) != showId) continue
            val raw = value as? String ?: continue
            when (prefFolderName(key)) {
                "result_episode" -> {
                    val ep = raw.trim().toIntOrNull()
                    if (ep != null && ep > max) max = ep
                }
                "result_resume_watching", "result_resume_watching_2" -> {
                    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    val ep = obj.optInt("episode", 0)
                    if (ep > max) max = ep
                }
            }
        }
        return max.coerceIn(1, MAX_EPISODES)
    }

    private fun staleParents(snapshot: Map<String, *>, newId: Int): List<Int> {
        val out = mutableListOf<Int>()
        for ((key, value) in snapshot) {
            if (prefFolderName(key) != "result_resume_watching_2") continue
            if (prefKeyId(key) != newId) continue
            val raw = value as? String ?: ""
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val parentId = obj.optInt("parentId", Int.MIN_VALUE)
            if (parentId != Int.MIN_VALUE && parentId != newId) {
                out.add(parentId)
            }
        }
        return out
    }

    private fun repairIds(
        api: MainAPI,
        origin: String,
        newId: Int,
        candidates: Set<Int>,
        episodeCount: Int,
        snapshot: Map<String, *>,
        editor: SharedPreferences.Editor,
        migPrefs: SharedPreferences
    ) {
        var changed = false
        val folders = episodeFolders(snapshot)
        val maxEpisode = if (episodeCount > 0) episodeCount else MAX_EPISODES

        for (oldId in candidates) {
            if (oldId == newId) continue

            for ((key, value) in snapshot) {
                if (!isShowKey(key)) continue
                if (prefKeyId(key) != oldId) continue
                val raw = value as? String ?: continue
                if (!belongsTo(raw, api.name)) continue
                val newKey = "${prefFolder(key)}/$newId"
                if (newKey != key && !hasKey(snapshot, newKey)) {
                    editor.putString(newKey, migrateStateJson(raw, oldId, newId, origin))
                    editor.remove(key)
                    changed = true
                }
            }

            for ((key, value) in snapshot) {
                if (!isShowKey(key)) continue
                if (prefKeyId(key) != newId) continue
                val raw = value as? String ?: continue
                val fixed = migrateStateJson(raw, oldId, newId, origin)
                if (fixed != raw) {
                    editor.putString(key, fixed)
                    changed = true
                }
            }

            if (moveEpisodeKeys(snapshot, editor, folders, oldId, newId, maxEpisode)) {
                changed = true
            }
        }

        if (changed) editor.apply()
        if (migPrefs.getString(KEY_PAIRS, null) != null) {
            val pairs = readPairs(migPrefs)
            for (c in candidates) {
                pairs.remove(c.toString())
            }
            migPrefs.edit().putString(KEY_PAIRS, pairs.toString()).apply()
        }
    }

    private fun moveEpisodeKeys(
        snapshot: Map<String, *>,
        editor: SharedPreferences.Editor,
        folders: Set<String>,
        oldId: Int,
        newId: Int,
        maxEpisode: Int
    ): Boolean {
        if (folders.isEmpty()) return false
        var changed = false
        val limit = maxEpisode.coerceIn(1, MAX_EPISODES)

        val episodeKeys = snapshot.keys.mapNotNull { k ->
            if (!EPISODE_FOLDERS.contains(prefFolderName(k))) return@mapNotNull null
            val id = prefKeyId(k) ?: return@mapNotNull null
            k to id
        }
        if (episodeKeys.isEmpty()) return false

        for ((key, id) in episodeKeys) {
            val delta = (id - oldId).toLong() and 0xFFFFFFFFL
            if (!isEpisodeDelta(delta, limit)) continue
            val to = "${prefFolder(key)}/${(newId + delta).toInt()}"
            if (to != key && !hasKey(snapshot, to)) {
                val raw = snapshot[key] as? String ?: continue
                editor.putString(to, raw)
                editor.remove(key)
                changed = true
            }
        }
        return changed
    }

    private fun isEpisodeDelta(delta: Long, maxEpisode: Int): Boolean {
        if (delta < 0 || delta > 0xFFFFFFFFL) return false
        for (dub in 0..1) {
            val rest = delta - dub * DUB_STEP
            if (rest < 0) continue
            val season = rest / SEASON_STEP
            if (season <= MAX_SEASONS) {
                val ep = rest % SEASON_STEP
                if (ep in 0..maxEpisode.toLong()) return true
            }
        }
        return false
    }

    private fun hostOf(url: String): String = siteHost(url)

    private fun rebaseUrl(url: String, origin: String): String? {
        if (url.isBlank() || origin.isBlank()) return null
        return normalizeSiteUrl(url, origin)
    }

    private fun cloudStreamId(url: String, mainUrl: String): Int {
        return url.replace(mainUrl, "").replace("/", "").hashCode()
    }

    private fun episodeKeyId(showId: Int, offset: Int): Int = showId + offset

    private fun shiftEpisodeId(episodeId: Int, oldShowId: Int, newShowId: Int): Int {
        val delta = (episodeId - oldShowId).toLong() and 0xFFFFFFFFL
        return if (delta >= MAX_RELATIVE_EPISODE_ID) episodeId else (newShowId + delta).toInt()
    }

    private fun prefFolder(key: String): String = key.substringBeforeLast('/', "")

    private fun prefFolderName(key: String): String = prefFolder(key).substringAfterLast('/')

    private fun prefKeyId(key: String): Int? = key.substringAfterLast('/').toIntOrNull()

    private fun isShowKey(key: String): Boolean {
        val folder = prefFolderName(key)
        return SHOW_FOLDERS.contains(folder) || folder.endsWith("_sync")
    }

    private fun belongsTo(raw: String, apiName: String): Boolean {
        if (!raw.trimStart().startsWith("{")) return true
        val name = runCatching { JSONObject(raw).optString("apiName", "") }.getOrNull() ?: ""
        return name.isEmpty() || name == apiName
    }

    private fun hasKey(snapshot: Map<String, *>, key: String): Boolean = snapshot.containsKey(key)

    private fun episodeFolders(snapshot: Map<String, *>): Set<String> {
        val folders = linkedSetOf<String>()
        for (k in snapshot.keys) {
            if (EPISODE_FOLDERS.contains(prefFolderName(k))) {
                folders.add(prefFolder(k))
            }
        }
        return folders
    }

    private fun migrateStateJson(raw: String, oldId: Int, newId: Int, origin: String?): String {
        if (!raw.trimStart().startsWith("{")) return raw
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return raw
        var touched = false

        if (oldId != newId) {
            if (obj.optInt("id", Int.MIN_VALUE) == oldId) {
                obj.put("id", newId)
                touched = true
            }
            if (obj.optInt("parentId", Int.MIN_VALUE) == oldId) {
                obj.put("parentId", newId)
                touched = true
                val episodeId = obj.optInt("episodeId", Int.MIN_VALUE)
                if (episodeId != Int.MIN_VALUE) {
                    val shifted = shiftEpisodeId(episodeId, oldId, newId)
                    if (shifted != episodeId) {
                        obj.put("episodeId", shifted)
                        touched = true
                    }
                }
            }
        }

        if (origin != null) {
            val url = obj.optString("url", "")
            if (url.startsWith("http")) {
                val rebased = rebaseUrl(url, origin)
                if (rebased != null && rebased != url) {
                    obj.put("url", rebased)
                    touched = true
                }
            }
        }

        return if (touched) obj.toString() else raw
    }

    private fun readPairs(migPrefs: SharedPreferences): JSONObject {
        val raw = migPrefs.getString(KEY_PAIRS, null)
        if (raw.isNullOrBlank()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
    }

    private fun readHosts(migPrefs: SharedPreferences): Set<String> {
        val raw = migPrefs.getString(KEY_HOSTS, null) ?: return emptySet()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
        val out = linkedSetOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i, "")
            if (item.isNotBlank()) out.add(item)
        }
        return out
    }
}
