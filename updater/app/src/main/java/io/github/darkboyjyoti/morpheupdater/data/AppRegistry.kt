package io.github.darkboyjyoti.morpheupdater.data

object AppRegistry {

    data class KnownApp(
        val packageName: String,
        val aliases: List<String>,
        val displayName: String,
        val assetPrefixes: List<String>,
        val color: Int,
    )

    const val COLOR_BLUE = 0xFF4285F4.toInt()
    const val COLOR_RED = 0xFFEA4335.toInt()
    const val COLOR_YELLOW = 0xFFFBBC05.toInt()
    const val COLOR_GREEN = 0xFF34A853.toInt()

    val apps: List<KnownApp> = listOf(
        KnownApp(
            packageName = "com.google.android.youtube",
            aliases = listOf("app.dbj.youtube", "app.morphe.android.youtube"),
            displayName = "YouTube",
            assetPrefixes = listOf("youtube-"),
            color = COLOR_RED,
        ),
        KnownApp(
            packageName = "com.google.android.apps.youtube.music",
            aliases = listOf("app.dbj.music", "app.morphe.android.apps.youtube.music"),
            displayName = "YouTube Music",
            assetPrefixes = listOf("music-", "youtube-music-"),
            color = COLOR_RED,
        ),
        KnownApp(
            packageName = "com.google.android.apps.photos",
            aliases = listOf("app.dbj.photos", "app.morphe.android.apps.photos"),
            displayName = "Google Photos",
            assetPrefixes = listOf("photos-", "googlephotos-"),
            color = COLOR_BLUE,
        ),
        KnownApp(
            packageName = "app.revanced.android.gms",
            aliases = listOf("app.morphe.android.gms", "com.mgoogle.android.gms"),
            displayName = "MicroG-RE",
            assetPrefixes = listOf("microg-", "gmscore-"),
            color = COLOR_GREEN,
        ),
    )

    fun byPackage(packageName: String): KnownApp? =
        apps.firstOrNull { app ->
            app.packageName == packageName || packageName in app.aliases
        }

    fun canonicalPackageName(packageName: String): String =
        byPackage(packageName)?.packageName ?: packageName

    fun byAssetName(fileName: String): KnownApp? {
        val lower = fileName.lowercase()
        var best: KnownApp? = null
        var bestPrefixLength = -1
        for (app in apps) {
            for (prefix in app.assetPrefixes) {
                if (lower.startsWith(prefix) && prefix.length > bestPrefixLength) {
                    best = app
                    bestPrefixLength = prefix.length
                }
            }
        }
        return best
    }

    fun displayName(packageName: String, fallback: String? = null): String =
        byPackage(packageName)?.displayName ?: fallback?.takeIf { it.isNotBlank() } ?: packageName

    fun colorFor(packageName: String): Int =
        byPackage(packageName)?.color ?: COLOR_BLUE
}
