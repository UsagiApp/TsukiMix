@file:Suppress("unused")

package org.draken.tsukimix.core.parser.external

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.OkHttpClient
import okhttp3.Request
import org.draken.tsukimix.core.parser.external.model.ExtArtifact
import org.draken.tsukimix.core.parser.external.model.ExtSource
import org.draken.tsukimix.core.parser.external.model.ExtensionListPb
import org.draken.tsukimix.core.parser.external.model.IndexPb
import org.draken.tsukimix.core.parser.external.model.contentTypeFromCatalog
import org.json.JSONArray
import org.json.JSONObject
import tsuki.network.UserAgents
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class ExtensionProvider(
	context: Context,
	private val httpClient: OkHttpClient,
) {
	private val appContext = context.applicationContext ?: context
	private val prefs by lazy { appContext.getSharedPreferences("tachiyomi_catalogs", Context.MODE_PRIVATE) }
	private val cacheDir by lazy { File(appContext.filesDir, "tachiyomi-catalog-cache").also { it.mkdirs() } }
	private val client by lazy {
		httpClient
			.newBuilder()
			.connectTimeout(5, TimeUnit.SECONDS)
			.readTimeout(8, TimeUnit.SECONDS)
			.followRedirects(true)
			.build()
	}

	@Volatile
	var lastLoadError: String? = null
		private set

	fun saveRepository(input: String) {
		val entry = normalizeUrl(input) ?: input.trim().removeSuffix("/")
		if (entry.isBlank()) return
		val current = prefs.getStringSet("repositories", emptySet()).orEmpty()
		val key = canonicalKey(entry)
		val filtered = current.filterNot { canonicalKey(it) == key }.toSet()
		prefs.edit { putStringSet("repositories", filtered + entry) }
	}

	fun canonicalKey(input: String): String {
		val pair = parseOwnerRepo(input)
		if (pair != null) {
			val owner = pair.first
			val repo = pair.second.removeSuffix("-source").removeSuffix("-sources")
			return "$owner/$repo".lowercase(Locale.ROOT)
		}
		val raw = input.trim().removeSuffix("/")
		return (normalizeUrl(raw) ?: raw).lowercase(Locale.ROOT)
	}

	fun repositoryName(input: String): String? {
		val key = canonicalKey(input)
		val url = normalizeUrl(input) ?: input.trim().removeSuffix("/")
		val raw = input.trim().removeSuffix("/")
		val names = runCatching { JSONObject(prefs.getString("repository_names", "{}").orEmpty()) }.getOrNull() ?: return null
		return names.optString(key).takeIf { it.isNotBlank() }
			?: names.optString(url).takeIf { it.isNotBlank() }
			?: names.optString(raw).takeIf { it.isNotBlank() }
			?: names.keys().asSequence().firstOrNull { canonicalKey(it) == key }?.let {
				names.optString(it).takeIf { s -> s.isNotBlank() }
			}
	}

	fun setRepositoryName(
		input: String,
		name: String?,
	) {
		val key = canonicalKey(input)
		val url = normalizeUrl(input) ?: input.trim().removeSuffix("/")
		val names = runCatching { JSONObject(prefs.getString("repository_names", "{}").orEmpty()) }.getOrElse { JSONObject() }
		if (name.isNullOrBlank()) {
			names.remove(key)
			names.remove(url)
			names.remove(input.trim().removeSuffix("/"))
			val keysToRemove =
				names
					.keys()
					.asSequence()
					.filter { canonicalKey(it) == key }
					.toList()
			keysToRemove.forEach { names.remove(it) }
		} else {
			names.put(key, name.trim())
			names.put(url, name.trim())
		}
		prefs.edit { putString("repository_names", names.toString()) }
	}

	fun removeRepository(input: String) {
		val raw = input.trim().removeSuffix("/")
		val url = normalizeUrl(input) ?: raw
		val key = canonicalKey(input)
		cacheFile(raw).delete()
		cacheFile(url).delete()
		val currentRepos = prefs.getStringSet("repositories", emptySet()).orEmpty()
		val toRemove =
			currentRepos
				.filter {
					val itRaw = it.trim().removeSuffix("/")
					itRaw == raw ||
						(normalizeUrl(it) ?: itRaw) == url ||
						canonicalKey(it) == key
				}.toSet()
		toRemove.forEach { cacheFile(it).delete() }
		val names = runCatching { JSONObject(prefs.getString("repository_names", "{}").orEmpty()) }.getOrElse { JSONObject() }
		names.remove(url)
		names.remove(raw)
		names.remove(key)
		val keysToRemove =
			names
				.keys()
				.asSequence()
				.filter { canonicalKey(it) == key }
				.toList()
		keysToRemove.forEach { names.remove(it) }
		prefs.edit {
			putStringSet("repositories", currentRepos - toRemove - raw - url)
			putString("repository_names", names.toString())
		}
	}

	fun ignorePackage(pkg: String) =
		prefs.edit {
			putStringSet("ignored_packages", prefs.getStringSet("ignored_packages", emptySet()).orEmpty() + pkg)
		}

	fun restorePackage(pkg: String) =
		prefs.edit {
			putStringSet("ignored_packages", prefs.getStringSet("ignored_packages", emptySet()).orEmpty() - pkg)
		}

	fun getSavedRepositories(): Set<String> {
		val current = prefs.getStringSet("repositories", emptySet()).orEmpty()
		val map = mutableMapOf<String, String>()
		for (repo in current) {
			val key = canonicalKey(repo)
			if (!map.containsKey(key)) {
				map[key] = normalizeUrl(repo) ?: repo
			}
		}
		return map.values.toSet()
	}

	suspend fun loadSavedCached(): List<ExtArtifact> =
		runInterruptible(Dispatchers.IO) {
			val ignored = prefs.getStringSet("ignored_packages", emptySet()).orEmpty()
			getSavedRepositories()
				.flatMap(::readCachedArtifacts)
				.filterNot { it.packageName in ignored }
		}

	suspend fun loadSaved(): List<ExtArtifact> =
		withContext(Dispatchers.Default) {
			val ignored = prefs.getStringSet("ignored_packages", emptySet()).orEmpty()
			getSavedRepositories()
				.flatMap { url ->
					ensureActive()
					load(url).ifEmpty { runInterruptible(Dispatchers.IO) { readCachedArtifacts(url) } }
				}.filterNot { it.packageName in ignored }
		}

	suspend fun load(input: String): List<ExtArtifact> =
		withContext(Dispatchers.Default) {
			val urls = candidateUrls(input)
			if (urls.isEmpty()) {
				lastLoadError = "Invalid repository URL"
				return@withContext emptyList()
			}
			for (batch in urls.chunked(4)) {
				ensureActive()
				val results =
					batch
						.map { url ->
							async { runInterruptible(Dispatchers.IO) { fetchAndParse(url, input) } }
						}.awaitAll()
				val result = results.firstOrNull { it.isNotEmpty() && !isDummyCatalog(it) }
				if (result != null) {
					runInterruptible(Dispatchers.IO) {
						writeCachedArtifacts(input, result)
						val normalized = normalizeUrl(input)
						if (normalized != null && normalized != input) {
							writeCachedArtifacts(normalized, result)
						}
					}
					lastLoadError = null
					return@withContext result
				}
			}
			lastLoadError = "Failed to load catalog from $input"
			emptyList()
		}

	private fun fetchAndParse(
		url: String,
		input: String,
	): List<ExtArtifact> {
		val request =
			Request
				.Builder()
				.url(url)
				.header("Accept", if (url.isPb()) "application/octet-stream, */*" else "application/json")
				.header("User-Agent", UserAgents.KOTATSU)
				.build()
		return runCatching {
			client.newCall(request).execute().use { res ->
				if (!res.isSuccessful) return@use emptyList()
				if (url.isPb()) return@use parsePb(res.body.bytes(), url, input = input)
				val rawBody = res.body.string()
				val body = decodeBody(url, rawBody)
				val trimmed = body.removePrefix("\uFEFF").trim()
				if (trimmed.startsWith("{")) {
					val obj = runCatching { JSONObject(trimmed) }.getOrNull()
					val meta = obj?.optJSONObject("meta")
					val repoName = meta?.optString("name")?.takeIf { it.isNotBlank() }
					if (repoName != null) {
						setRepositoryName(input, repoName)
					}
					val indexV2 = obj?.optString("index_v2")?.takeIf { it.isNotBlank() }
					if (indexV2 != null) {
						val v2Result = fetchAndParse(indexV2, input)
						if (v2Result.isNotEmpty() && !isDummyCatalog(v2Result)) return@use v2Result
					}
					if (url.endsWith("/repo.json")) {
						for (compUrl in listOf(
							url.replace("/repo.json", "/index.min.json"),
							url.replace("/repo.json", "/index.json"),
						)) {
							val companionResult =
								runCatching {
									val req =
										Request
											.Builder()
											.url(compUrl)
											.header("Accept", "application/json")
											.header("User-Agent", UserAgents.KOTATSU)
											.build()
									client.newCall(req).execute().use { compRes ->
										if (compRes.isSuccessful) parse(compUrl, decodeBody(compUrl, compRes.body.string())) else emptyList()
									}
								}.onFailure {
									if (it is InterruptedException) throw it
								}.getOrDefault(emptyList())
							if (companionResult.isNotEmpty() && !isDummyCatalog(companionResult)) return@use companionResult
						}
					}
				}
				parse(url, body)
			}
		}.onFailure {
			if (it is InterruptedException) throw it
		}.getOrDefault(emptyList())
	}

	private fun isDummyCatalog(artifacts: List<ExtArtifact>): Boolean =
		artifacts.isNotEmpty() &&
			artifacts.all { it.name.contains("Outdated App", true) || it.name.contains("Update to Mihon", true) }

	private fun cacheFile(url: String): File {
		val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
		val hex = CharArray(digest.size * 2)
		for (i in digest.indices) {
			val v = digest[i].toInt() and 0xFF
			hex[i * 2] = HEX_CHARS[v ushr 4]
			hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
		}
		return File(cacheDir, "${String(hex)}.json")
	}

	private fun writeCachedArtifacts(
		url: String,
		artifacts: List<ExtArtifact>,
	) = runCatching {
		val array =
			JSONArray(
				artifacts.map { art ->
					JSONObject().apply {
						put("name", art.name)
						put("packageName", art.packageName)
						put("jarUrl", art.jarUrl)
						put("apkUrl", art.apkUrl)
						put("iconUrl", art.iconUrl)
						put("extensionLib", art.extensionLib)
						put("versionCode", art.versionCode)
						put("versionName", art.versionName)
						put("contentWarning", if (art.isNsfw) "CONTENT_WARNING_NSFW" else "CONTENT_WARNING_SAFE")
						put("contentType", art.contentType.name)
						put("isNsfw", art.isNsfw)
						put("nsfw", if (art.isNsfw) 1 else 0)
						put(
							"sources",
							JSONArray(
								art.sources.map { s ->
									JSONObject().apply {
										put("id", s.id)
										put("name", s.name)
										put("language", s.language)
										put("homeUrl", s.homeUrl)
										put("contentWarning", if (s.isNsfw) "CONTENT_WARNING_NSFW" else "CONTENT_WARNING_SAFE")
										put("contentType", s.contentType.name)
										put("isNsfw", s.isNsfw)
										put("nsfw", if (s.isNsfw) 1 else 0)
									}
								},
							),
						)
					}
				},
			)
		cacheFile(url).writeText(JSONObject().put("repositoryUrl", url).put("artifacts", array).toString())
	}

	private fun readCachedArtifacts(input: String): List<ExtArtifact> {
		val candidates = listOfNotNull(input, normalizeUrl(input)).distinct()
		for (key in candidates) {
			val file = cacheFile(key).takeIf { it.exists() } ?: continue
			val list = parseCachedFile(file, key)
			if (list.isNotEmpty()) return list
		}
		return emptyList()
	}

	private fun parseCachedFile(
		file: File,
		key: String,
	): List<ExtArtifact> {
		return runCatching {
			val root = JSONObject(file.readText())
			val arr = root.optJSONArray("artifacts") ?: return emptyList()
			(0 until arr.length()).mapNotNull { i ->
				val obj = arr.optJSONObject(i) ?: return@mapNotNull null
				val pkg =
					obj.optString("pkg").ifBlank { obj.optString("packageName") }.takeIf { it.isNotBlank() }
						?: return@mapNotNull null
				val lib = obj.optDouble("extensionLib", Double.NaN).takeUnless { it.isNaN() }
				val rawNsfw =
					obj.opt("contentWarning") ?: obj.opt("contentRating")
						?: obj.opt("contentType") ?: obj.opt("isNsfw") ?: obj.opt("nsfw")
				val type = contentTypeFromCatalog(rawNsfw, lib)
				val srcArr = obj.optJSONArray("sources")
				val sources =
					(0 until (srcArr?.length() ?: 0)).mapNotNull { si ->
						val s = srcArr?.optJSONObject(si) ?: return@mapNotNull null
						val id = s.optLong("id").takeIf { it != 0L } ?: return@mapNotNull null
						val sRawNsfw =
							s.opt("contentWarning") ?: s.opt("contentRating") ?: s.opt("contentType")
								?: s.opt("isNsfw") ?: s.opt("nsfw")
						val sType = if (sRawNsfw != null) contentTypeFromCatalog(sRawNsfw, lib, type) else type
						ExtSource(
							id,
							s.optString("name", pkg),
							s.optString("language", "all").ifBlank { s.optString("lang", "all") },
							s.optString("homeUrl").takeIf { it.isNotBlank() }
								?: s.optString("baseUrl").takeIf { it.isNotBlank() },
							sType,
						)
					}
				ExtArtifact(
					root.optString("repositoryUrl", key),
					obj.optString("name", pkg),
					pkg,
					obj.optString("jarUrl").takeIf { it.isNotBlank() },
					obj.optString("apkUrl").takeIf { it.isNotBlank() },
					obj.optString("iconUrl").takeIf { it.isNotBlank() },
					lib,
					obj.optString("versionCode").toLongOrNull() ?: obj.optLong("code", -1L).takeIf { it != -1L },
					obj.optString("versionName").takeIf { it.isNotBlank() }
						?: obj.optString("version").takeIf { it.isNotBlank() },
					type,
					sources,
				)
			}
		}.getOrDefault(emptyList())
	}

	fun parseOwnerRepo(input: String): Pair<String, String>? {
		val raw = input.trim().removeSuffix("/")
		if (raw.startsWith("local:", ignoreCase = true) ||
			raw.startsWith("file:", ignoreCase = true) ||
			raw.startsWith("installed:", ignoreCase = true) ||
			raw.startsWith("content:", ignoreCase = true)
		) {
			return null
		}
		val gh =
			GITHUB_REGEX.matchEntire(raw) ?: RAW_GH_REGEX.matchEntire(raw)
				?: JSDELIVR_GH_REGEX.matchEntire(raw)
		if (gh != null) return gh.groupValues[1] to gh.groupValues[2]
		if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return null
		val parts = raw.split('/').filter { it.isNotBlank() }
		if (parts.size >= 2 && !parts[0].contains('.') && !parts[0].contains(':')) {
			val owner = parts[0]
			val repo = parts[1].substringBefore('@').removeSuffix(".git")
			return owner to repo
		}
		return null
	}

	fun normalizeUrl(input: String): String? {
		val pair = parseOwnerRepo(input)
		if (pair != null) {
			val owner = pair.first
			val repo = pair.second.removeSuffix("-source").removeSuffix("-sources")
			return "https://raw.githubusercontent.com/$owner/$repo/repo/index.min.json"
		}
		val raw = input.trim().removeSuffix("/")
		return if (raw.startsWith("http://") || raw.startsWith("https://")) raw else null
	}

	private fun candidateUrls(input: String): List<String> {
		val raw = input.trim().removeSuffix("/")
		val pair = parseOwnerRepo(raw)
		val owner = pair?.first
		val repoName = pair?.second

		if (owner != null && repoName != null) {
			val baseRepo = repoName.removeSuffix("-source").removeSuffix("-sources")
			val repos = listOfNotNull(repoName, baseRepo.takeIf { it != repoName }).distinct()
			val branches = listOf("repo", "gh-pages", "main", "master")
			val files = listOf("index.min.json", "index.json", "repo.json", "index.pb")
			val list = mutableListOf<String>()
			if ((raw.startsWith("http://") || raw.startsWith("https://")) &&
				(raw.endsWith(".json", true) || raw.endsWith(".pb", true))
			) {
				list.add(raw)
			}
			for (r in repos) {
				for (b in branches) {
					for (f in files) {
						list.add("https://raw.githubusercontent.com/$owner/$r/$b/$f")
					}
				}
				for (f in files) {
					list.add("https://$owner.github.io/$r/$f")
					list.add("https://github.com/$owner/$r/releases/latest/download/$f")
				}
			}
			return list.distinct()
		}

		if (raw.startsWith("http://") || raw.startsWith("https://")) {
			val list = mutableListOf(raw)
			when {
				raw.endsWith("/index.min.json") -> {
					list.add(raw.replace("/index.min.json", "/index.json"))
					list.add(raw.replace("/index.min.json", "/repo.json"))
				}

				raw.endsWith("/index.json") -> {
					list.add(raw.replace("/index.json", "/index.min.json"))
					list.add(raw.replace("/index.json", "/repo.json"))
				}

				raw.endsWith("/repo.json") -> {
					list.add(raw.replace("/repo.json", "/index.min.json"))
					list.add(raw.replace("/repo.json", "/index.json"))
				}

				raw.endsWith("/index.pb") -> {
					list.add(raw.replace("/index.pb", "/index.min.json"))
					list.add(raw.replace("/index.pb", "/index.json"))
					list.add(raw.replace("/index.pb", "/repo.json"))
				}

				else -> {
					list.add("$raw/index.min.json")
					list.add("$raw/index.json")
					list.add("$raw/repo.json")
					list.add("$raw/index.pb")
				}
			}
			return list.distinct()
		}
		return emptyList()
	}

	private fun decodeBody(
		url: String,
		body: String,
	): String {
		if (!url.startsWith("https://api.github.com/repos/")) return body
		val content = runCatching { JSONObject(body).optString("content").filterNot(Char::isWhitespace) }.getOrNull()
		return if (!content.isNullOrBlank()) Base64.decode(content, Base64.DEFAULT).toString(Charsets.UTF_8) else body
	}

	private fun parse(
		repoUrl: String,
		body: String,
	): List<ExtArtifact> =
		runCatching {
			val trimmed = body.removePrefix("\uFEFF").trim()
			val arr =
				when {
					trimmed.startsWith("[") -> {
						JSONArray(trimmed)
					}

					else -> {
						val root = JSONObject(trimmed)
						root.optJSONObject("extensionList")?.optJSONArray("extensions")
							?: root.optJSONArray("extensions")
							?: root.optJSONArray("extensionList")
							?: JSONArray()
					}
				}
			val baseRepoUrl = repoUrl.substringBeforeLast('/')
			(0 until arr.length()).mapNotNull { i ->
				val obj = arr.optJSONObject(i) ?: return@mapNotNull null
				val pkg =
					obj.optString("pkg").ifBlank { obj.optString("packageName") }.takeIf { it.isNotBlank() }
						?: return@mapNotNull null
				val res = obj.optJSONObject("resources")
				val name = obj.optString("name", pkg)
				val lib =
					obj.optDouble("extensionLib", Double.NaN).takeUnless { it.isNaN() }
						?: obj.optDouble("libVersion", Double.NaN).takeUnless { it.isNaN() }

				val rawNsfw =
					obj.opt("contentWarning") ?: obj.opt("contentRating")
						?: obj.opt("contentType") ?: obj.opt("isNsfw") ?: obj.opt("nsfw")
				val type = contentTypeFromCatalog(rawNsfw, lib)

				val apkRaw = obj.optString("apk").ifBlank { obj.optString("apkUrl") }.ifBlank { res?.optString("apkUrl").orEmpty() }
				val apkUrl =
					when {
						apkRaw.isBlank() -> null
						apkRaw.startsWith("http://") || apkRaw.startsWith("https://") -> apkRaw
						else -> "$baseRepoUrl/apk/$apkRaw"
					}
				val jarRaw = obj.optString("jar").ifBlank { obj.optString("jarUrl") }.ifBlank { res?.optString("jarUrl").orEmpty() }
				val jarUrl =
					when {
						jarRaw.isBlank() -> null
						jarRaw.startsWith("http://") || jarRaw.startsWith("https://") -> jarRaw
						else -> "$baseRepoUrl/jar/$jarRaw"
					}
				val iconRaw = obj.optString("iconUrl").ifBlank { res?.optString("iconUrl").orEmpty() }
				val iconUrl =
					when {
						iconRaw.isNotBlank() -> iconRaw
						else -> "$baseRepoUrl/icon/$pkg.png"
					}
				val code =
					obj.optLong("code", -1L).takeIf { it != -1L }
						?: obj.optLong("versionCode", -1L).takeIf { it != -1L }
						?: obj.optString("versionCode").toLongOrNull()
				val versionName = obj.optString("version").ifBlank { obj.optString("versionName") }.takeIf { it.isNotBlank() }

				val srcArr = obj.optJSONArray("sources")
				val sources =
					(0 until (srcArr?.length() ?: 0)).mapNotNull { si ->
						val s = srcArr?.optJSONObject(si) ?: return@mapNotNull null
						val id = s.optLong("id", 0L).takeIf { it != 0L } ?: s.optString("id").toLongOrNull() ?: return@mapNotNull null
						val sRawNsfw =
							s.opt("contentWarning") ?: s.opt("contentRating")
								?: s.opt("contentType") ?: s.opt("isNsfw") ?: s.opt("nsfw")
						val sType = if (sRawNsfw != null) contentTypeFromCatalog(sRawNsfw, lib, type) else type
						ExtSource(
							id = id,
							name = s.optString("name", name),
							language = s.optString("lang").ifBlank { s.optString("language", "all") },
							homeUrl = s.optString("baseUrl").ifBlank { s.optString("homeUrl") }.takeIf { it.isNotBlank() },
							contentType = sType,
						)
					}
				ExtArtifact(
					repositoryUrl = repoUrl,
					name = name,
					packageName = pkg,
					jarUrl = jarUrl,
					apkUrl = apkUrl,
					iconUrl = iconUrl,
					extensionLib = lib,
					versionCode = code,
					versionName = versionName,
					contentType = type,
					sources = sources,
				)
			}
		}.getOrDefault(emptyList())

	@OptIn(ExperimentalSerializationApi::class)
	private fun parsePb(
		bytes: ByteArray,
		repo: String,
		depth: Int = 0,
		input: String? = null,
	): List<ExtArtifact> =
		runCatching {
			if (depth > 3) return@runCatching emptyList()
			val payload = bytes.gunzip()
			val index = runCatching { ProtoBuf.decodeFromByteArray<IndexPb>(payload) }.getOrNull()
			index?.name?.takeIf { it.isNotBlank() }?.let { name ->
				input?.let { setRepositoryName(it, name) }
				setRepositoryName(repo, name)
			}
			val baseRepoUrl = repo.substringBeforeLast('/')
			if (index?.extensionListUrl != null) {
				val resolved =
					index.extensionListUrl.resolveUrl(baseRepoUrl)
						?: return@runCatching emptyList()
				val request =
					Request
						.Builder()
						.url(resolved)
						.header("Accept", "application/octet-stream, */*")
						.header("User-Agent", UserAgents.KOTATSU)
						.build()
				return@runCatching client.newCall(request).execute().use { res ->
					if (!res.isSuccessful) {
						emptyList()
					} else {
						parsePb(res.body.bytes(), repo, depth + 1, input)
					}
				}
			}
			val extensions =
				index?.extensionList?.extensions ?: runCatching {
					ProtoBuf.decodeFromByteArray<ExtensionListPb>(payload).extensions
				}.getOrNull() ?: emptyList()
			extensions.mapNotNullTo(ArrayList(extensions.size)) { ext ->
				val pkg = ext.packageName ?: return@mapNotNullTo null
				val lib = ext.extensionLib?.toDoubleOrNull()
				val rawNsfw = ext.contentWarning?.name
				val type = contentTypeFromCatalog(rawNsfw, lib)
				val apk = ext.resources?.apkUrl.resolveUrl(baseRepoUrl)
				val jar = ext.resources?.jarUrl.resolveUrl(baseRepoUrl)
				val icon = ext.resources?.iconUrl.resolveUrl(baseRepoUrl) ?: "$baseRepoUrl/icon/$pkg.png"
				val sources =
					ext.sources.mapNotNullTo(ArrayList(ext.sources.size)) { src ->
						val id = src.id ?: return@mapNotNullTo null
						ExtSource(
							id = id,
							name = src.name ?: pkg,
							language = src.language ?: "all",
							homeUrl = src.homeUrl?.takeIf { it.isNotBlank() },
							contentType = type,
						)
					}
				ExtArtifact(
					repositoryUrl = repo,
					name = ext.name ?: pkg,
					packageName = pkg,
					jarUrl = jar,
					apkUrl = apk,
					iconUrl = icon,
					extensionLib = lib,
					versionCode = ext.versionCode,
					versionName = ext.versionName,
					contentType = type,
					sources = sources,
				)
			}
		}.getOrDefault(emptyList())

	private companion object {
		const val HEX_CHARS = "0123456789abcdef"
		val GITHUB_REGEX = Regex("(?i)^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+?)(?:/.*)?$")
		val RAW_GH_REGEX = Regex("(?i)^https?://raw\\.githubusercontent\\.com/([^/]+)/([^/]+?)(?:/.*)?$")
		val JSDELIVR_GH_REGEX = Regex("(?i)^https?://cdn\\.jsdelivr\\.net/gh/([^/]+)/([^/@]+?)(?:[@/].*)?$")

		private fun String?.resolveUrl(base: String): String? {
			val u = this?.takeIf { it.isNotBlank() } ?: return null
			return if (u.startsWith("http://", true) || u.startsWith("https://", true)) u else "$base/$u"
		}

		private fun ByteArray.gunzip(): ByteArray =
			if (size >= 2 && this[0] == 0x1f.toByte() && this[1] == 0x8b.toByte()) {
				runCatching { GZIPInputStream(inputStream()).use { it.readBytes() } }.getOrDefault(this)
			} else {
				this
			}

		private fun String.isPb(): Boolean = this.endsWith(".pb", true)
	}
}
