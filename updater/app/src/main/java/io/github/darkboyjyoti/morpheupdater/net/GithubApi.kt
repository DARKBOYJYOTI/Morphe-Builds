package io.github.darkboyjyoti.morpheupdater.net

import android.content.Context
import io.github.darkboyjyoti.morpheupdater.data.AppRegistry
import io.github.darkboyjyoti.morpheupdater.data.Prefs
import io.github.darkboyjyoti.morpheupdater.data.Release
import io.github.darkboyjyoti.morpheupdater.data.ReleaseAsset
import io.github.darkboyjyoti.morpheupdater.data.SelfUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

object GithubApi {

    private const val API = "https://api.github.com"
    private const val MAX_RELEASES_TO_SCAN = 5

    private val VERSION_ARCH = Regex(
        """-v([0-9][A-Za-z0-9.]*?)-(arm64-v8a|armeabi-v7a|arm-v7a|x86|x86_64|universal|all)\.apk$""",
        RegexOption.IGNORE_CASE,
    )

    private data class CandidateRelease(
        val json: JSONObject,
        val tag: String,
        val assets: JSONArray,
    )

    fun loadCachedRelease(context: Context): Release? {
        val prefs = Prefs(context.applicationContext)
        val cached = prefs.cachedReleases ?: return null
        val repo = prefs.repo
        val releases = runCatching { JSONArray(cached) }.getOrNull() ?: return null
        val candidates = collectCandidates(releases)
        if (candidates.isEmpty()) return null

        val mergedAssets = mutableListOf<ReleaseAsset>()
        val seenPackages = HashSet<String>()
        var primary: CandidateRelease? = null

        for (candidate in candidates) {
            val manifestBody = prefs.cachedManifest(repo, candidate.tag)
            val parsed = if (manifestBody != null) {
                runCatching { parseManifest(repo, candidate.tag, manifestBody) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val releaseAssets = parsed.ifEmpty {
                parseAssetsFallback(repo, candidate.tag, candidate.assets)
            }
            if (releaseAssets.isEmpty()) continue
            val isFirst = primary == null
            if (isFirst) primary = candidate
            mergeAssets(releaseAssets, seenPackages, mergedAssets)
            // Primary releases carry forward all active apps in manifest.json; stop here
            // so removed apps from older releases do not reappear.
            if (isFirst && parsed.isNotEmpty()) break
        }

        val selected = primary ?: return null
        if (mergedAssets.isEmpty()) return null
        return Release(
            tag = selected.tag,
            title = selected.json.optString("name").ifBlank { selected.tag },
            publishedAt = selected.json.optString("published_at"),
            assets = mergedAssets,
        )
    }

    suspend fun loadLatestRelease(context: Context, force: Boolean): Release =
        withContext(Dispatchers.IO) {
            val prefs = Prefs(context.applicationContext)
            val repo = prefs.repo
            val etag = if (force) null else prefs.cachedReleasesEtag

            val response = Http.get("$API/repos/$repo/releases?per_page=10", etag = etag)

            val body: String = when {
                response.code == 304 && !prefs.cachedReleases.isNullOrBlank() -> prefs.cachedReleases!!
                response.code == 200 && response.body != null -> {
                    prefs.cachedReleases = response.body
                    prefs.cachedReleasesEtag = response.etag
                    response.body
                }
                response.code == 404 -> throw IOException("release_not_found")
                response.code == 403 -> throw IOException("rate_limited")
                else -> throw IOException("http_${response.code}")
            }

            val releases = JSONArray(body)
            val candidates = collectCandidates(releases)
            if (candidates.isEmpty()) throw IOException("release_not_found")

            val resolvedLists = coroutineScope {
                candidates.mapIndexed { idx, candidate ->
                    async(Dispatchers.IO) {
                        val manifestAsset = findAsset(candidate.assets, "manifest.json")
                        val parsed = if (manifestAsset != null) {
                            val cachedManifest = if (force && idx == 0) {
                                null
                            } else {
                                prefs.cachedManifest(repo, candidate.tag)
                            }
                            if (cachedManifest != null) {
                                runCatching { parseManifest(repo, candidate.tag, cachedManifest) }
                                    .getOrDefault(emptyList())
                            } else {
                                val manifestUrl = manifestAsset.optString("browser_download_url")
                                runCatching {
                                    fetchManifest(prefs, repo, candidate.tag, manifestUrl)
                                }.getOrDefault(emptyList())
                            }
                        } else {
                            emptyList()
                        }
                        val hasManifest = parsed.isNotEmpty()
                        Triple(
                            candidate,
                            hasManifest,
                            parsed.ifEmpty {
                                parseAssetsFallback(repo, candidate.tag, candidate.assets)
                            },
                        )
                    }
                }.awaitAll()
            }

            var primary: CandidateRelease? = null
            val mergedAssets = mutableListOf<ReleaseAsset>()
            val seenPackages = HashSet<String>()

            for ((candidate, hasManifest, releaseAssets) in resolvedLists) {
                if (releaseAssets.isEmpty()) continue
                val isFirst = primary == null
                if (isFirst) primary = candidate
                mergeAssets(releaseAssets, seenPackages, mergedAssets)
                // Primary releases carry forward all active apps in manifest.json; stop here
                // so removed apps from older releases do not reappear.
                if (isFirst && hasManifest) break
            }

            val selectedRelease = primary ?: throw IOException("release_not_found")
            if (mergedAssets.isEmpty()) throw IOException("release_not_found")

            Release(
                tag = selectedRelease.tag,
                title = selectedRelease.json.optString("name").ifBlank { selectedRelease.tag },
                publishedAt = selectedRelease.json.optString("published_at"),
                assets = mergedAssets,
            )
        }

    suspend fun checkSelfUpdate(context: Context, currentVersionCode: Int): SelfUpdate? =
        withContext(Dispatchers.IO) {
            val prefs = Prefs(context.applicationContext)
            val repo = prefs.repo

            val updaterRelease = findUpdaterReleaseInCache(prefs.cachedReleases)
                ?: runCatching {
                    val resp = Http.get(
                        "$API/repos/$repo/releases/tags/updater-latest",
                        timeoutMs = 10_000,
                    )
                    if (resp.code == 200 && !resp.body.isNullOrBlank()) JSONObject(resp.body) else null
                }.getOrNull()
                ?: return@withContext null

            val assets = updaterRelease.optJSONArray("assets") ?: return@withContext null
            val manifestAsset = findAsset(assets, "updater-manifest.json") ?: return@withContext null
            val manifestUrl = manifestAsset.optString("browser_download_url")
            if (manifestUrl.isBlank()) return@withContext null

            val resp = runCatching {
                Http.get(url = manifestUrl, accept = "application/json", timeoutMs = 10_000)
            }.getOrNull() ?: return@withContext null
            if (resp.code !in 200..299 || resp.body.isNullOrBlank()) return@withContext null

            val manifest = runCatching { JSONObject(resp.body) }.getOrNull() ?: return@withContext null
            val versionCode = manifest.optLong("versionCode", 0L)
            if (versionCode <= currentVersionCode.toLong()) return@withContext null

            val apkName = manifest.optString("apk").ifBlank { "morphe-builds-updater.apk" }
            val apkAsset = findAsset(assets, apkName)
            val apkUrl = apkAsset?.optString("browser_download_url")
                ?.takeIf { it.isNotBlank() }
                ?: releaseDownloadUrl(repo, "updater-latest", apkName)

            SelfUpdate(
                versionCode = versionCode,
                versionName = manifest.optString("versionName").ifBlank { versionCode.toString() },
                apkUrl = apkUrl,
                sha256 = manifest.optNullableString("sha256"),
                size = manifest.optLong("size", apkAsset?.optLong("size", 0L) ?: 0L),
            )
        }

    private fun findUpdaterReleaseInCache(cached: String?): JSONObject? {
        if (cached.isNullOrBlank()) return null
        val releases = runCatching { JSONArray(cached) }.getOrNull() ?: return null
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            if (release.optString("tag_name").equals("updater-latest", ignoreCase = true)) {
                return release
            }
        }
        return null
    }

    private fun collectCandidates(releases: JSONArray): List<CandidateRelease> {
        val list = mutableListOf<CandidateRelease>()
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            if (release.optBoolean("draft", false)) continue
            if (release.optBoolean("prerelease", false)) continue
            val tag = release.optString("tag_name").ifBlank { release.optString("name") }
            if (tag.equals("updater-latest", ignoreCase = true)) continue
            val assets = release.optJSONArray("assets") ?: continue
            if (!containsInstallableAsset(assets)) continue
            list += CandidateRelease(release, tag, assets)
            if (list.size >= MAX_RELEASES_TO_SCAN) break
        }
        return list
    }

    private fun mergeAssets(
        releaseAssets: List<ReleaseAsset>,
        seenPackages: MutableSet<String>,
        target: MutableList<ReleaseAsset>,
    ) {
        val grouped = releaseAssets.groupBy { AppRegistry.canonicalPackageName(it.packageName) }
        grouped.forEach { (canonicalPackage, packageAssets) ->
            if (canonicalPackage.isNotBlank() && seenPackages.add(canonicalPackage)) {
                target += packageAssets
            }
        }
    }

    private fun containsInstallableAsset(assets: JSONArray): Boolean {
        for (index in 0 until assets.length()) {
            val name = assets.optJSONObject(index)?.optString("name").orEmpty()
            if (name.endsWith(".apk", ignoreCase = true) || name == "manifest.json") return true
        }
        return false
    }

    private fun findAsset(assets: JSONArray, name: String): JSONObject? {
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            if (asset.optString("name").equals(name, ignoreCase = true)) return asset
        }
        return null
    }

    private fun fetchManifest(prefs: Prefs, repo: String, tag: String, url: String): List<ReleaseAsset> {
        val response = Http.get(
            url = url,
            accept = "application/json",
            timeoutMs = 15_000,
        )
        if (response.code !in 200..299 || response.body == null) {
            throw IOException("http_${response.code}")
        }
        prefs.saveManifest(repo, tag, response.body)
        return parseManifest(repo, tag, response.body)
    }

    private fun parseManifest(repo: String, tag: String, body: String): List<ReleaseAsset> {
        val root = JSONObject(body)
        val array = root.optJSONArray("assets") ?: return emptyList()
        val result = mutableListOf<ReleaseAsset>()

        for (index in 0 until array.length()) {
            val asset = array.optJSONObject(index) ?: continue
            val fileName = asset.optString("file").ifBlank { asset.optString("name") }
            if (fileName.lowercase().contains("-noicon-")) continue
            if (!fileName.endsWith(".apk", ignoreCase = true)) continue

            val packageName = asset.optString("package").ifBlank {
                AppRegistry.byAssetName(fileName)?.packageName.orEmpty()
            }
            if (packageName.isBlank()) continue

            val abis = asset.optJSONArray("abis")?.let { abisArray ->
                buildList {
                    for (abiIndex in 0 until abisArray.length()) {
                        val abi = abisArray.optString(abiIndex)
                        if (abi.isNotBlank()) add(abi)
                    }
                }
            }.orEmpty()

            result += ReleaseAsset(
                fileName = fileName,
                url = releaseDownloadUrl(repo, tag, fileName),
                packageName = packageName,
                label = asset.optString("label").ifBlank {
                    AppRegistry.displayName(packageName)
                },
                versionName = asset.optString("versionName"),
                versionCode = asset.optLong("versionCode", 0L),
                minSdk = asset.optInt("minSdk", 0).takeIf { it > 0 },
                targetSdk = asset.optInt("targetSdk", 0).takeIf { it > 0 },
                abis = abis,
                size = asset.optLong("size", 0L),
                sha256 = asset.optNullableString("sha256"),
                signerSha256 = asset.optNullableString("signerSha256"),
                iconUrl = asset.optNullableString("icon")
                    ?.let { releaseDownloadUrl(repo, tag, it) },
                releaseTag = tag,
            )
        }

        return result
    }

    private fun parseAssetsFallback(repo: String, tag: String, assets: JSONArray): List<ReleaseAsset> {
        val result = mutableListOf<ReleaseAsset>()

        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val fileName = asset.optString("name")
            if (!fileName.endsWith(".apk", ignoreCase = true)) continue

            val known = AppRegistry.byAssetName(fileName) ?: continue
            val match = VERSION_ARCH.find(fileName)
            val versionName = match?.groupValues?.getOrNull(1).orEmpty()
            val arch = match?.groupValues?.getOrNull(2).orEmpty()
            val abis = when {
                arch.isBlank() -> emptyList()
                arch.equals("universal", ignoreCase = true) -> emptyList()
                arch.equals("all", ignoreCase = true) -> emptyList()
                else -> listOf(arch)
            }

            result += ReleaseAsset(
                fileName = fileName,
                url = asset.optString("browser_download_url")
                    .ifBlank { releaseDownloadUrl(repo, tag, fileName) },
                packageName = known.packageName,
                label = known.displayName,
                versionName = versionName,
                versionCode = 0L,
                minSdk = null,
                targetSdk = null,
                abis = abis,
                size = asset.optLong("size", 0L),
                sha256 = null,
                signerSha256 = null,
                iconUrl = null,
                releaseTag = tag,
            )
        }

        return result
    }

    private fun releaseDownloadUrl(repo: String, tag: String, fileName: String): String {
        val encodedTag = tag.split('/').joinToString("/") { encode(it) }
        return "https://github.com/$repo/releases/download/$encodedTag/${encode(fileName)}"
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun JSONObject.optNullableString(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
}
