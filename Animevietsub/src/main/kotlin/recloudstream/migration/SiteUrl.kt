package recloudstream.migration

import java.net.URL
import java.util.Locale

fun normalizeSiteUrl(url: String, currentBase: String): String {
    if (url.isBlank()) return url
    val base = currentBase.trimEnd('/')
    if (base.isBlank()) return url
    if (url.startsWith("//")) return "https:$url"
    if (url.startsWith("/")) return "$base$url"
    if (!url.startsWith("http://") && !url.startsWith("https://")) return url

    return try {
        val u = URL(url)
        val host = u.host.lowercase(Locale.ROOT).removePrefix("www.")
        val curHost = URL(base).host.lowercase(Locale.ROOT).removePrefix("www.")
        if (host == curHost) {
            url
        } else {
            val q = u.query?.let { "?$it" } ?: ""
            val path = if (u.path.isBlank()) "/" else u.path
            "$base$path$q"
        }
    } catch (_: Exception) {
        url
    }
}

fun siteOrigin(url: String): String? {
    return try {
        val u = URL(url)
        val host = u.host
        if (host.isNullOrBlank()) null else "${u.protocol}://$host"
    } catch (_: Exception) {
        null
    }
}

fun siteHost(url: String): String {
    return try {
        URL(url).host.lowercase(Locale.ROOT).removePrefix("www.")
    } catch (_: Exception) {
        ""
    }
}
