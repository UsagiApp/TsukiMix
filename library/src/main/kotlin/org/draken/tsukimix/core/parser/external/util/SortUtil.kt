@file:Suppress("unused")

package org.draken.tsukimix.core.parser.external.util

import java.text.Collator
import java.util.Locale

private val collator =
	object : ThreadLocal<Collator>() {
		override fun initialValue(): Collator =
			Collator.getInstance(Locale.getDefault()).apply {
				strength = Collator.PRIMARY
			}
	}

fun String.compareToWithCollator(other: String): Int =
	(collator.get() ?: Collator.getInstance(Locale.getDefault())).compare(this, other)
