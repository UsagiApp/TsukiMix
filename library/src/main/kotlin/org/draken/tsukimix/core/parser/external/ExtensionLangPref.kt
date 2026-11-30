@file:Suppress("unused")

package org.draken.tsukimix.core.parser.external

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import org.draken.tsukimix.core.parser.external.model.Manga
import java.util.Locale

internal fun addLanguagePreference(
	screen: PreferenceScreen,
	sources: List<Manga>,
	activeLanguage: String?,
	title: CharSequence,
	onSelected: (String) -> Unit,
) {
	val variants =
		sources
			.distinctBy { it.locale.lowercase(Locale.ROOT) }
			.sortedBy { it.languageDisplayName }
	if (variants.size <= 1) return
	ListPreference(screen.context).apply {
		key = ExtensionLangPref.KEY_LANGUAGE
		order = 1
		isPersistent = false
		isIconSpaceReserved = false
		entries = variants.map { it.languageDisplayName }.toTypedArray()
		entryValues = variants.map { it.locale }.toTypedArray()
		value = activeLanguage ?: variants.first().locale
		summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
		this.title = title
		dialogTitle = title
		setOnPreferenceChangeListener { _, newValue ->
			val language = newValue as? String ?: return@setOnPreferenceChangeListener false
			onSelected(language)
			true
		}
		screen.addPreference(this)
	}
}

class ExtensionLangPref {
	fun ExtensionManager.addLangToPref(
		screen: PreferenceScreen,
		source: Manga,
		title: CharSequence,
		onChanged: () -> Unit,
	) {
		addLanguagePreference(
			screen = screen,
			sources = getLanguage(source),
			activeLanguage = getActiveLanguage(source),
			title = title,
		) { language ->
			setActiveLanguage(source, language)
			onChanged()
		}
	}

	companion object {
		const val KEY_LANGUAGE = "language"
	}
}
