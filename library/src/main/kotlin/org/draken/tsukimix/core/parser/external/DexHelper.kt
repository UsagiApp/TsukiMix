package org.draken.tsukimix.core.parser.external

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import dalvik.system.DexClassLoader
import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private val DEX_REGEX = Regex("classes(\\d*)?\\.dex")
private const val COMPAT_VER = 6

internal class DirectDexClassLoader(
	dexPath: String,
	optDir: String,
	libPath: String?,
	parent: ClassLoader,
) : DexClassLoader(dexPath, optDir, libPath, parent) {
	private val sys = getSystemClassLoader()

	override fun loadClass(
		name: String,
		resolve: Boolean,
	): Class<*> {
		val cls =
			findLoadedClass(name) ?: when {
				name.startsWith("app.cash.quickjs.") || name.startsWith("kotlinx.coroutines.") -> {
					runCatching { super.loadClass(name, false) }.getOrElse {
						val loader =
							if (name.startsWith("app.cash.quickjs.")) {
								app.cash.quickjs.QuickJs::class.java.classLoader
							} else {
								kotlinx.coroutines.Dispatchers::class.java.classLoader
							}
						loader?.loadClass(name) ?: throw it
					}
				}

				name.startsWith("java.") || name.startsWith("javax.") ||
					name.startsWith("android.") || name.startsWith("dalvik.") -> {
					runCatching { sys?.loadClass(name) }.getOrNull()
						?: runCatching { findClass(name) }.getOrElse { super.loadClass(name, false) }
				}

				name.startsWith("kotlin.") || name.startsWith("kotlinx.") || name.startsWith("okhttp3.") ||
					name.startsWith("okio.") || name.startsWith("org.jsoup.") || name.startsWith("rx.") ||
					name.startsWith("androidx.") -> {
					super.loadClass(name, false)
				}

				else -> {
					runCatching { findClass(name) }.getOrElse { super.loadClass(name, false) }
				}
			}
		if (resolve) resolveClass(cls)
		return cls
	}
}

internal class CompatApkResult(
	val file: File,
	val needsUtilsDex: Boolean,
)

@SuppressLint("SetWorldWritable")
internal fun prepareDex(
	input: File,
	output: File,
): Boolean =
	runCatching {
		output.setWritable(true, false)
		output.delete()
		ZipFile(input).use { zip ->
			val hasManifest = zip.getEntry("AndroidManifest.xml") != null
			val hasDex = zip.entries().asSequence().any { it.name.matches(DEX_REGEX) }
			if (hasManifest && hasDex) {
				input.copyTo(output, overwrite = true)
				return@use true
			}
			val nested =
				zip
					.entries()
					.asSequence()
					.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
			if (nested != null) {
				zip.getInputStream(nested).use { s -> output.outputStream().use { t -> s.copyTo(t) } }
				return@use ZipFile(output).use {
					it.getEntry("AndroidManifest.xml") != null &&
						it.entries().asSequence().any { e -> e.name.matches(DEX_REGEX) }
				}
			}
			false
		}
	}.getOrDefault(false)

internal fun prepareCompatApk(
	context: Context,
	apk: File,
	pkg: String,
): CompatApkResult {
	val hostLoader = context.classLoader
	val hostDesugared = isHostDesugared(hostLoader)
	if (!callDex && !hostDesugared) return CompatApkResult(apk, false)

	val flags = (if (callDex) 1 else 0) or (if (hostDesugared) 2 else 0)
	val cacheDir = File(context.codeCacheDir, "tachiyomi-direct-dex/$pkg").also { it.mkdirs() }
	val stem = "compat_v${COMPAT_VER}_${flags}_${apk.length()}_${apk.lastModified()}"
	val okMarker = File(cacheDir, "$stem.ok")
	if (okMarker.exists()) return CompatApkResult(apk, callDex)
	val cachedPlain = File(cacheDir, "$stem.apk")
	if (cachedPlain.exists() && cachedPlain.length() > 0L) {
		makeReadOnly(cachedPlain)
		return CompatApkResult(cachedPlain, callDex)
	}
	val cachedUtils = File(cacheDir, "${stem}_u.apk")
	if (cachedUtils.exists() && cachedUtils.length() > 0L) {
		makeReadOnly(cachedUtils)
		return CompatApkResult(cachedUtils, true)
	}

	val tmp = File(cacheDir, "$stem.tmp")
	var anyPatched = false
	var needsUtils = callDex
	val ok =
		runCatching {
			ZipFile(apk).use { zip ->
				val patched = HashMap<String, ByteArray>()
				val ifaceCache = HashMap<String, Class<*>?>()
				zip.entries().asSequence().filter { it.name.matches(DEX_REGEX) }.forEach { entry ->
					val raw = zip.getInputStream(entry).use { it.readBytes() }
					val res =
						runCatching {
							DexCompatPatcher.patch(raw, callDex) { clsDesc, name, params ->
								runCatching { resolveRedirect(hostLoader, ifaceCache, clsDesc, name, params) }.getOrNull()
							}
						}.getOrElse {
							if (callDex) DexCompatPatcher.patch(raw, true) { _, _, _ -> null } else null
						}
					if (res != null) {
						patched[entry.name] = res.bytes
						anyPatched = true
						if (res.usesUtilsCompat) needsUtils = true
					}
				}
				if (!anyPatched) return@use true

				ZipOutputStream(tmp.outputStream().buffered()).use { out ->
					val buf = ByteArray(8192)
					zip.entries().asSequence().forEach { entry ->
						val replaced = patched[entry.name]
						if (replaced != null) {
							val ze =
								ZipEntry(entry.name).apply {
									method = ZipEntry.STORED
									size = replaced.size.toLong()
									compressedSize = replaced.size.toLong()
									crc = CRC32().apply { update(replaced) }.value
									time = entry.time
								}
							out.putNextEntry(ze)
							out.write(replaced)
						} else {
							out.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
							zip.getInputStream(entry).use { input ->
								var r: Int
								while (input.read(buf).also { r = it } >= 0) out.write(buf, 0, r)
							}
						}
						out.closeEntry()
					}
				}
				true
			}
		}.getOrElse {
			tmp.delete()
			false
		}

	if (!ok) return CompatApkResult(apk, needsUtils)
	cacheDir.listFiles()?.forEach { if (it.name.startsWith("compat_") && it.name != tmp.name) it.delete() }
	if (!anyPatched) {
		tmp.delete()
		runCatching { okMarker.createNewFile() }
		return CompatApkResult(apk, needsUtils)
	}
	val dest = if (needsUtils && !callDex) cachedUtils else cachedPlain
	if (!tmp.renameTo(dest)) {
		tmp.delete()
		return CompatApkResult(apk, needsUtils)
	}
	makeReadOnly(dest)
	return CompatApkResult(dest, needsUtils)
}

@Volatile
private var cachedHostDesugared: Boolean? = null

private fun isHostDesugared(hostLoader: ClassLoader): Boolean {
	cachedHostDesugared?.let { return it }
	val desugared =
		runCatching {
			val job = hostLoader.loadClass("kotlinx.coroutines.Job")
			val ce = hostLoader.loadClass("java.util.concurrent.CancellationException")
			val m =
				runCatching {
					job.getDeclaredMethod(
						$$"cancel$default",
						job,
						ce,
						Int::class.java,
						Any::class.java,
					)
				}.getOrNull()
			m == null || !Modifier.isStatic(m.modifiers)
		}.getOrDefault(false)
	cachedHostDesugared = desugared
	return desugared
}

private fun resolveRedirect(
	loader: ClassLoader,
	cache: MutableMap<String, Class<*>?>,
	classDesc: String,
	name: String,
	params: List<String>,
): String? {
	if (!classDesc.startsWith('L') || !classDesc.endsWith(';')) return null
	if ((
			classDesc == "Lkotlinx/coroutines/BuildersKt;" ||
				classDesc == "Lkotlinx/coroutines/BuildersKt__Builders_concurrentKt;"
		) &&
		(name == "runBlockingK" || name == $$"runBlockingK$default")
	) {
		val cn = classDesc.substring(1, classDesc.length - 1).replace('/', '.')
		val cls = cache.getOrPut(cn) { runCatching { loader.loadClass(cn) }.getOrNull() }
		return if (cls == null || !hasStatic(loader, cls, name, params)) "Ltsukimix/DexCompat;" else null
	}

	val cn = classDesc.substring(1, classDesc.length - 1).replace('/', '.')
	val hostCls = cache.getOrPut(cn) { runCatching { loader.loadClass(cn) }.getOrNull() } ?: return null
	if (!hostCls.isInterface || hasStatic(loader, hostCls, name, params)) return null

	for (suffix in arrayOf("$-CC", $$"$DefaultImpls")) {
		val cand = cn + suffix
		val cls = cache.getOrPut(cand) { runCatching { loader.loadClass(cand) }.getOrNull() }
		if (cls != null && hasStatic(loader, cls, name, params)) return "L${cand.replace('.', '/')};"
	}
	if (classDesc == "Lkotlinx/coroutines/Job;" && name == $$"cancel$default" && params.size == 4) {
		return "Ltsukimix/DexCompat;"
	}
	return null
}

private fun hasStatic(
	loader: ClassLoader,
	cls: Class<*>,
	name: String,
	params: List<String>,
): Boolean =
	runCatching {
		val types = Array<Class<*>>(params.size) { i -> descToClass(loader, params[i]) ?: return@runCatching false }
		Modifier.isStatic(cls.getDeclaredMethod(name, *types).modifiers)
	}.getOrDefault(false)

private fun descToClass(
	loader: ClassLoader,
	desc: String,
): Class<*>? =
	when (desc) {
		"Z" -> {
			Boolean::class.java
		}

		"B" -> {
			Byte::class.java
		}

		"C" -> {
			Char::class.java
		}

		"S" -> {
			Short::class.java
		}

		"I" -> {
			Int::class.java
		}

		"J" -> {
			Long::class.java
		}

		"F" -> {
			Float::class.java
		}

		"D" -> {
			Double::class.java
		}

		"V" -> {
			Void.TYPE
		}

		else -> {
			runCatching {
				val n =
					if (desc.startsWith('L') &&
						desc.endsWith(';')
					) {
						desc.substring(1, desc.length - 1).replace('/', '.')
					} else {
						desc.replace('/', '.')
					}
				Class.forName(n, false, loader)
			}.getOrNull()
		}
	}

@Volatile
internal var callDex = Build.VERSION.SDK_INT < 26

internal fun checkDexError(t: Throwable): Boolean {
	val m = t.message.orEmpty()
	val match =
		t is LinkageError || m.contains("No static method", true) ||
			m.contains("NoClassDefFound", true) || (t.cause?.let(::checkDexError) == true)
	if (match) callDex = true
	return match
}

@Volatile
private var cachedDexBytes: ByteArray? = null

internal fun getDexBytes(): ByteArray? {
	cachedDexBytes?.let { return it }
	return runCatching {
		val stream = DirectDexClassLoader::class.java.getResourceAsStream("/tsukimix/utils.dex.gz") ?: return@runCatching null
		stream.use { GZIPInputStream(it).use { gz -> gz.readBytes() } }.also { cachedDexBytes = it }
	}.getOrNull()
}

internal fun getDex(
	context: Context,
	force: Boolean = false,
): File? {
	if (!force && !callDex) return null
	val bytes = getDexBytes() ?: return null
	val dir = File(context.cacheDir, "tsukimix").also { it.mkdirs() }
	val dest = File(dir, "utils_v$COMPAT_VER.dex")
	if (dest.exists() && dest.length() == bytes.size.toLong()) {
		makeReadOnly(dest)
		return dest
	}
	return runCatching {
		dir.listFiles()?.forEach { if (it.name.startsWith("utils") && it.name.endsWith(".dex")) it.delete() }
		val tmp = File(dir, "utils_v$COMPAT_VER.dex.tmp")
		tmp.outputStream().use { it.write(bytes) }
		if (tmp.renameTo(dest)) {
			makeReadOnly(dest)
			dest
		} else {
			tmp.delete()
			null
		}
	}.getOrNull()
}

@SuppressLint("SetWorldReadable")
internal fun makeReadOnly(file: File): Boolean {
	if (!file.exists() || !file.isFile) return false
	file.setReadable(true, false)
	file.setWritable(false, false)
	return !file.canWrite()
}
