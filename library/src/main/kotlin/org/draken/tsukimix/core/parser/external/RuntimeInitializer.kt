package org.draken.tsukimix.core.parser.external

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tsuki.util.runCatchingCancellable
import java.util.concurrent.atomic.AtomicBoolean

class RuntimeInitializer(
	private val extRuntime: () -> ExtRuntime,
) {
	constructor(extRuntime: ExtRuntime) : this({ extRuntime })

	private val isStarted = AtomicBoolean(false)

	suspend fun initialize() {
		if (!isStarted.compareAndSet(false, true)) return
		try {
			withContext(Dispatchers.Default) {
				runCatchingCancellable { extRuntime().ensureReady() }
			}
		} catch (e: CancellationException) {
			isStarted.set(false)
			throw e
		}
	}
}
