@file:Suppress("unused")

package org.draken.tsukimix.core.parser.tachiyomi

import androidx.preference.PreferenceScreen
import org.draken.tsukimix.core.parser.external.ExtensionBridge
import org.draken.tsukimix.core.parser.external.ExtensionLoader
import org.draken.tsukimix.core.parser.external.ExtensionManager
import org.draken.tsukimix.core.parser.external.ExtensionSourceSettings
import org.draken.tsukimix.core.parser.external.addLanguagePreference
import org.draken.tsukimix.core.parser.external.model.Manga

typealias TachiyomiExtensionLoader = ExtensionLoader
typealias TachiyomiExtensionManager = ExtensionManager
typealias TachiyomiInjektBridge = ExtensionBridge
typealias TachiyomiSourceSettings = ExtensionSourceSettings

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
	) { lang ->
		setActiveLanguage(source, lang)
		onChanged()
	}
}
