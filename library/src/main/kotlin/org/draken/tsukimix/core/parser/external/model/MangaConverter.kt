@file:Suppress("unused")

package org.draken.tsukimix.core.parser.external.model

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.draken.tsukimix.core.parser.external.chapter.ResolveTitle
import tsuki.model.ContentRating
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaPage
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.util.nl2br
import java.util.Locale
import java.util.zip.CRC32
import org.draken.tsukimix.core.parser.external.model.Manga as ExternalManga

private const val MEMO_TAG = "#memo="
private val MD_RULES =
	listOf(
		Regex("""\*\*(.+?)\*\*""") to "<b>$1</b>",
		Regex("""(?<![*\w])\*(?!\s)([^*\n]+?)\*(?![*\w])""") to "<i>$1</i>",
		Regex("""\[([^]]+)]\((\S+?)\)""") to "<a href=\"$2\">$1</a>",
		Regex("""^\s*[-*] """, RegexOption.MULTILINE) to "• ",
	)

fun resolveBranch(
	source: ExternalManga,
	scanlator: String? = null,
): String? {
	val lang =
		if (source.locale.isBlank() || source.locale.equals("all", ignoreCase = true)) {
			null
		} else {
			val loc = Locale.forLanguageTag(source.locale)
			loc.getDisplayName(loc).takeIf { it.isNotBlank() && it != source.locale }
				?: loc.getDisplayName(Locale.getDefault()).takeIf { it.isNotBlank() && it != source.locale }
				?: loc.displayLanguage.takeIf { it.isNotBlank() }
				?: source.locale.uppercase(Locale.ROOT)
		}
	val group = scanlator?.trim()?.takeIf { it.isNotBlank() }
	return when {
		lang != null && group != null -> "$lang ($group)"
		group != null -> group
		else -> lang
	}
}

fun Manga.toSManga(): SManga =
	SManga.create().also {
		val (cleanUrl, parsedMemo) = url.decodeMemo()
		val isMemo = url.contains(MEMO_TAG)
		it.url = if (isMemo) cleanUrl else url
		it.memo = parsedMemo
		it.title = title
		it.thumbnail_url = coverUrl
		it.author = authors.firstOrNull()
		it.artist = authors.drop(1).firstOrNull()
		it.description = description
		it.genre = tags.joinToString(", ") { tag -> tag.title }
		it.status = state.toSMangaStatus()
		it.initialized = true
	}

fun MangaChapter.toSChapter(): SChapter =
	SChapter.create().also {
		val (cleanUrl, parsedMemo) = url.decodeMemo()
		val isMemo = url.contains(MEMO_TAG)
		it.url = if (isMemo) cleanUrl else url
		it.memo = parsedMemo
		it.name = title.orEmpty()
		it.chapter_number = number
		it.scanlator = scanlator
		it.date_upload = uploadDate
	}

fun Page.toMangaPage(
	source: ExternalManga,
	resolvedUrl: String,
): MangaPage =
	MangaPage(
		id = stableId(source.name, "$index:$resolvedUrl"),
		url = resolvedUrl,
		preview = null,
		source = source,
	)

fun SChapter.toMangaChapter(
	source: ExternalManga,
	mangaTitle: String,
	fallbackIndex: Int = 0,
): MangaChapter {
	val safeUrl =
		runCatching { url }.getOrNull()?.takeIf { it.isNotBlank() }
			?: "$mangaTitle#$fallbackIndex"
	val safeName = runCatching { name }.getOrNull().orEmpty()
	val number =
		chapter_number.takeIf { it >= 0f }
			?: ResolveTitle.parseChapterNumber(mangaTitle, safeName).toFloat().takeIf { it >= 0f }
			?: 0f
	val group = runCatching { scanlator }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
	val rawUrl = safeUrl.substringBefore(MEMO_TAG)
	return MangaChapter(
		id = stableId(source.name, rawUrl),
		title = safeName.takeIf { it.isNotBlank() },
		number = number,
		volume = 0,
		url = safeUrl.withMemo(memo),
		scanlator = group,
		uploadDate = runCatching { date_upload }.getOrDefault(0),
		branch = resolveBranch(source, group),
		source = source,
	)
}

fun SManga.toManga(
	source: ExternalManga,
	fallbackUrl: String? = null,
	fallbackTitle: String? = null,
): Manga {
	val safeUrl = safeUrl(fallbackUrl)
	val safeTitle = safeTitle(fallbackTitle ?: safeUrl)
	val publicUrl =
		runCatching {
			(source.catalogueSource as? HttpSource)?.getMangaUrl(this)
		}.getOrNull() ?: safeUrl
	val rawUrl = safeUrl.substringBefore(MEMO_TAG)
	val cover = runCatching { thumbnail_url }.getOrNull()
	return Manga(
		id = stableId(source.name, rawUrl.ifBlank { safeTitle }),
		title = safeTitle,
		altTitles = extractAltTitles(),
		url = safeUrl.withMemo(memo),
		publicUrl = publicUrl,
		rating = RATING_UNKNOWN,
		contentRating = if (source.isNsfw) ContentRating.ADULT else null,
		coverUrl = cover,
		tags =
			safeGenres().mapTo(LinkedHashSet()) {
				MangaTag(title = it, key = it, source = source)
			},
		state = runCatching { status }.getOrDefault(SManga.UNKNOWN).toMangaState(),
		authors =
			setOfNotNull(
				runCatching { author }.getOrNull(),
				runCatching { artist }.getOrNull(),
			).filterTo(LinkedHashSet()) { it.isNotBlank() },
		largeCoverUrl = cover,
		description = runCatching { description }.getOrNull()?.toHtml(),
		source = source,
	)
}

// Some private helper functions

private fun stableId(vararg parts: String): Long {
	val crc = CRC32()
	parts.forEach {
		crc.update(it.toByteArray())
		crc.update(0)
	}
	return crc.value
}

private fun Int.toMangaState(): MangaState? =
	when (this) {
		SManga.ONGOING -> MangaState.ONGOING
		SManga.COMPLETED -> MangaState.FINISHED
		SManga.LICENSED -> MangaState.RESTRICTED
		SManga.PUBLISHING_FINISHED -> MangaState.FINISHED
		SManga.CANCELLED -> MangaState.ABANDONED
		SManga.ON_HIATUS -> MangaState.PAUSED
		else -> null
	}

private fun MangaState?.toSMangaStatus(): Int =
	when (this) {
		MangaState.ONGOING -> SManga.ONGOING
		MangaState.FINISHED -> SManga.COMPLETED
		MangaState.RESTRICTED -> SManga.LICENSED
		MangaState.ABANDONED -> SManga.CANCELLED
		MangaState.PAUSED -> SManga.ON_HIATUS
		else -> SManga.UNKNOWN
	}

private fun SManga.safeUrl(fallback: String?): String =
	runCatching { url }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback.orEmpty()

private fun SManga.safeTitle(fallback: String): String =
	runCatching { title }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback

private fun SManga.safeGenres(): List<String> = runCatching { getGenres().orEmpty() }.getOrDefault(emptyList())

private val ALT_TITLES_RE =
	Regex(
		"""^\*{0,2}(?:alternative\s*(?:names?|titles?)|nombres?\s*alternativos?)\s*:?\*{0,2}\s*""",
		setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
	)

private fun SManga.extractAltTitles(): Set<String> {
	val desc = runCatching { description }.getOrNull() ?: return emptySet()
	val match = ALT_TITLES_RE.find(desc) ?: return emptySet()
	val after = desc.substring(match.range.last + 1)
	// markdown list items: "- Title" or "* Title"
	val listItems =
		after
			.lineSequence()
			.takeWhile {
				val trimmed = it.trimStart()
				trimmed.startsWith("- ") || trimmed.startsWith("* ")
			}.mapNotNullTo(LinkedHashSet()) { line ->
				line
					.trimStart()
					.removePrefix("- ")
					.removePrefix("* ")
					.trim()
					.takeIf { it.isNotEmpty() }
			}
	if (listItems.isNotEmpty()) return listItems
	// inline comma/semicolon separated
	val inline =
		after
			.lineSequence()
			.firstOrNull()
			?.trim()
			.orEmpty()
	return inline.split(',', ';').mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
}

private fun String.decodeMemo(): Pair<String, JsonObject> {
	val idx = indexOf(MEMO_TAG)
	if (idx != -1) {
		val json =
			runCatching {
				Json.parseToJsonElement(substring(idx + MEMO_TAG.length)).jsonObject
			}.getOrNull()
		if (json != null) return substring(0, idx) to json
	}
	if (contains('/')) {
		val clean = trim('/')
		val slug = clean.substringAfterLast('/')
		val path = "/${clean.substringBeforeLast('/')}/"
		if (slug.isNotBlank() && path.length > 2) {
			return slug to buildJsonObject { put("mangaPath", JsonPrimitive(path)) }
		}
	}
	return this to JsonObject(emptyMap())
}

private fun String.withMemo(memo: JsonObject): String =
	if (memo.isNotEmpty()) "${substringBefore(MEMO_TAG)}$MEMO_TAG$memo" else this

private fun String.toHtml() = MD_RULES.fold(trim()) { s, (re, to) -> s.replace(re, to) }.nl2br()
