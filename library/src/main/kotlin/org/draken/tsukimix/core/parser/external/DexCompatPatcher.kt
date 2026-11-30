package org.draken.tsukimix.core.parser.external

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Adler32
import kotlin.math.abs

internal object DexCompatPatcher {
	private const val T_HDR = 0x0000
	private const val T_STR = 0x0001
	private const val T_TYPE = 0x0002
	private const val T_PROTO = 0x0003
	private const val T_FIELD = 0x0004
	private const val T_METHOD = 0x0005
	private const val T_CLASS = 0x0006
	private const val T_CALLSITE = 0x0007
	private const val T_MHANDLE = 0x0008
	private const val T_MAP = 0x1000
	private const val T_TLIST = 0x1001
	private const val T_AREFLIST = 0x1002
	private const val T_ASET = 0x1003
	private const val T_CDATA = 0x2000
	private const val T_CODE = 0x2001
	private const val T_SDATA = 0x2002
	private const val T_AITEM = 0x2004
	private const val T_EARRAY = 0x2005
	private const val T_ADIR = 0x2006
	private const val T_HIDDEN = 0xF000

	private const val W =
		"1123123123111111111232235223211221223331123332222222222222222211" +
			"1111222222222222222222222222222222222222222222333331333331111111" +
			"1111111111111111222222222222222222222222222222221111111111111111" +
			"1111111111111111222222222222222222211111111111111111111111443322"

	class PatchResult(
		val bytes: ByteArray,
		val usesUtilsCompat: Boolean,
	)

	fun patch(
		bytes: ByteArray,
		downgrade035: Boolean,
		resolveTarget: (classDesc: String, methodName: String, paramDescs: List<String>) -> String?,
	): PatchResult? {
		if (bytes.size < 112 || bytes[0] != 100.toByte() || bytes[1] != 101.toByte() ||
			bytes[2] != 120.toByte() || bytes[3] != 10.toByte() || bytes[7] != 0.toByte()
		) {
			return null
		}
		val needsVer =
			downgrade035 &&
				!(bytes[4] == 48.toByte() && bytes[5] == 51.toByte() && bytes[6] == 53.toByte())

		val d = Dex(bytes)
		val sections = d.readMap()
		if (T_CALLSITE in sections || T_MHANDLE in sections || T_HIDDEN in sections) {
			return downgradeOnly(bytes, needsVer)
		}

		// Scan invoke-static targets first so reflection only runs on actual static calls
		val invoked = HashSet<Int>()
		val superInvoked = if (downgrade035) HashSet<Int>() else null
		sections[T_CODE]?.let { (cnt, start) ->
			var pos = start
			repeat(cnt) {
				pos = align4(pos)
				val tries = d.u16(pos + 6)
				val insns = d.u32(pos + 12)
				var pc = 0
				val base = pos + 16
				while (pc < insns) {
					val unit = d.u16(base + pc * 2)
					val op = unit and 0xFF
					if (op == 0x71 || op == 0x77) {
						invoked.add(d.u16(base + (pc + 1) * 2))
					} else if (superInvoked != null && (op == 0x6f || op == 0x75)) {
						superInvoked.add(d.u16(base + (pc + 1) * 2))
					}
					pc += d.insnStep(base, pc, unit, op)
				}
				pos = base + insns * 2
				if (tries > 0) {
					if ((insns and 1) != 0) pos += 2
					pos = d.skipCatches(pos + tries * 8)
				}
			}
		}
		if (invoked.isEmpty() && superInvoked.isNullOrEmpty()) return downgradeOnly(bytes, needsVer)

		val defined = HashSet<Int>(d.clsCnt * 2)
		for (i in 0 until d.clsCnt) defined.add(d.u32(d.clsOff + i * 32))

		val types = Array(d.typCnt) { i -> d.strAt(d.u32(d.typOff + i * 4)) }
		val redirects = HashMap<Int, String>()
		var usesUtils = false
		for (m in invoked) {
			val p = d.mtdOff + m * 8
			val cIdx = d.u16(p)
			if (cIdx in defined) continue
			val clsDesc = types[cIdx]
			if (!clsDesc.startsWith('L')) continue
			val name = d.strAt(d.u32(p + 4))
			val params = d.protoParams(d.u16(p + 2), types)
			val target = resolveTarget(clsDesc, name, params) ?: continue
			redirects[m] = target
			if (target.startsWith("Ltsukimix/")) usesUtils = true
		}
		// Android 5-6 Harmony LinkedHashMap.removeEldestEntry + R8 super AbstractMap.remove loops infinitely
		if (!superInvoked.isNullOrEmpty()) {
			var hasHashMapSub = false
			var hasAbstractMapSub = false
			for (i in 0 until d.clsCnt) {
				val sup = d.u32(d.clsOff + i * 32 + 8)
				if (sup >= 0 && sup < types.size) {
					when (types[sup]) {
						"Ljava/util/LinkedHashMap;", "Ljava/util/HashMap;" -> hasHashMapSub = true
						"Ljava/util/AbstractMap;" -> hasAbstractMapSub = true
					}
				}
			}
			if (hasHashMapSub && !hasAbstractMapSub) {
				for (m in superInvoked) {
					val p = d.mtdOff + m * 8
					if (types[d.u16(p)] == "Ljava/util/AbstractMap;" &&
						d.strAt(d.u32(p + 4)) == "remove" &&
						d.protoParams(d.u16(p + 2), types) == listOf("Ljava/lang/Object;")
					) {
						redirects[m] = "Ljava/util/HashMap;"
					}
				}
			}
		}
		if (redirects.isEmpty()) return downgradeOnly(bytes, needsVer)

		val rebuilt = d.rebuild(sections, types, redirects, downgrade035) ?: return downgradeOnly(bytes, needsVer)
		return PatchResult(rebuilt, usesUtils)
	}

	private fun downgradeOnly(
		bytes: ByteArray,
		needsVer: Boolean,
	): PatchResult? {
		if (!needsVer) return null
		val copy = bytes.copyOf()
		setDex035(copy)
		fixChecksums(copy)
		return PatchResult(copy, false)
	}

	private fun setDex035(b: ByteArray) {
		b[4] = 48
		b[5] = 51
		b[6] = 53
	}

	private fun fixChecksums(b: ByteArray) {
		MessageDigest.getInstance("SHA-1").digest(b.copyOfRange(32, b.size)).copyInto(b, 12)
		val cs = Adler32().apply { update(b, 12, b.size - 12) }.value
		for (i in 0 until 4) b[8 + i] = (cs ushr (i * 8)).toByte()
	}

	private fun align4(v: Int): Int = (v + 3) and -4

	private class Dex(
		val b: ByteArray,
	) {
		val mapOff = u32(52)
		val strCnt = u32(56)
		val strOff = u32(60)
		val typCnt = u32(64)
		val typOff = u32(68)
		val proCnt = u32(72)
		val proOff = u32(76)
		val fldCnt = u32(80)
		val fldOff = u32(84)
		val mtdCnt = u32(88)
		val mtdOff = u32(92)
		val clsCnt = u32(96)
		val clsOff = u32(100)

		fun readMap(): LinkedHashMap<Int, Pair<Int, Int>> {
			val m = LinkedHashMap<Int, Pair<Int, Int>>()
			if (mapOff > 0 && mapOff + 4 <= b.size) {
				for (i in 0 until u32(mapOff)) {
					val p = mapOff + 4 + i * 12
					m[u16(p)] = u32(p + 4) to u32(p + 8)
				}
			}
			return m
		}

		fun rebuild(
			sec: Map<Int, Pair<Int, Int>>,
			types: Array<String>,
			redirects: Map<Int, String>,
			downgrade035: Boolean,
		): ByteArray? {
			val strings = Array(strCnt) { i -> strAt(i) }
			val strSet = HashSet<String>(strCnt * 2).apply { addAll(strings) }
			val newStrs = ArrayList<Pair<String, Int>>(strCnt + redirects.size)
			for (i in strings.indices) newStrs.add(strings[i] to i)
			for (s in redirects.values.distinct()) if (s !in strSet) newStrs.add(s to -1)
			newStrs.sortWith { x, y -> x.first.compareTo(y.first) }

			val strMap = IntArray(strCnt)
			val strIdx = HashMap<String, Int>(newStrs.size * 2)
			for (i in newStrs.indices) {
				val (s, old) = newStrs[i]
				if (old >= 0) strMap[old] = i
				strIdx[s] = i
			}

			val typSet = HashSet<String>(typCnt * 2).apply { addAll(types) }
			val newTyps = ArrayList<Pair<Int, Int>>(typCnt + redirects.size)
			for (i in types.indices) newTyps.add(strMap[u32(typOff + i * 4)] to i)
			for (t in redirects.values.distinct()) {
				if (t !in typSet) newTyps.add((strIdx[t] ?: return null) to -1)
			}
			newTyps.sortBy { it.first }
			if (newTyps.size > 0xFFFF) return null

			val typMap = IntArray(typCnt)
			val typIdx = HashMap<String, Int>(newTyps.size * 2)
			for (i in newTyps.indices) {
				val (ds, old) = newTyps[i]
				if (old >= 0) typMap[old] = i
				typIdx[newStrs[ds].first] = i
			}

			class MRec(
				val c: Int,
				val p: Int,
				val n: Int,
				val old: Int,
			)
			val rawM = ArrayList<MRec>(mtdCnt)
			for (i in 0 until mtdCnt) {
				val o = mtdOff + i * 8
				val r = redirects[i]
				val ci = if (r != null) typIdx[r] ?: return null else typMap[u16(o)]
				rawM.add(MRec(ci, u16(o + 2), strMap[u32(o + 4)], i))
			}
			rawM.sortWith { x, y ->
				var c = x.c.compareTo(y.c)
				if (c == 0) c = x.n.compareTo(y.n)
				if (c == 0) c = x.p.compareTo(y.p)
				c
			}
			val newM = ArrayList<MRec>(mtdCnt)
			val mtdMap = IntArray(mtdCnt)
			for (m in rawM) {
				val prev = newM.lastOrNull()
				if (prev != null && prev.c == m.c && prev.n == m.n && prev.p == m.p) {
					mtdMap[m.old] = newM.size - 1
				} else {
					mtdMap[m.old] = newM.size
					newM.add(m)
				}
			}

			val nS = newStrs.size
			val nT = newTyps.size
			val nM = newM.size
			val oS = 0x70
			val oT = oS + nS * 4
			val oP = oT + nT * 4
			val oF = oP + proCnt * 12
			val oM = oF + fldCnt * 8
			val oC = oM + nM * 8
			val dataOff = oC + clsCnt * 32

			val out = ByteArrayOutputStream(b.size + 1024)

			fun cur() = dataOff + out.size()

			fun pad4() {
				while ((cur() and 3) != 0) out.write(0)
			}

			val items = ArrayList<Triple<Int, Int, Int>>(16)
			items.add(Triple(T_HDR, 1, 0))
			if (nS > 0) items.add(Triple(T_STR, nS, oS))
			if (nT > 0) items.add(Triple(T_TYPE, nT, oT))
			if (proCnt > 0) items.add(Triple(T_PROTO, proCnt, oP))
			if (fldCnt > 0) items.add(Triple(T_FIELD, fldCnt, oF))
			if (nM > 0) items.add(Triple(T_METHOD, nM, oM))
			if (clsCnt > 0) items.add(Triple(T_CLASS, clsCnt, oC))

			val strDataOff = IntArray(nS)
			val sdStart = cur()
			for (i in 0 until nS) {
				strDataOff[i] = cur()
				val (s, old) = newStrs[i]
				if (old >= 0) {
					val oo = u32(strOff + old * 4)
					var end = ulebEnd(oo)
					while (b[end] != 0.toByte()) end++
					out.write(b, oo, end - oo + 1)
				} else {
					wUleb(out, s.length)
					out.write(s.toByteArray(Charsets.UTF_8))
					out.write(0)
				}
			}
			if (nS > 0) items.add(Triple(T_SDATA, nS, sdStart))

			val tListMap = HashMap<Int, Int>()
			sec[T_TLIST]?.let { (cnt, st) ->
				pad4()
				val s0 = cur()
				var pos = st
				repeat(cnt) {
					pos = align4(pos)
					pad4()
					tListMap[pos] = cur()
					val sz = u32(pos)
					w32(out, sz)
					for (j in 0 until sz) w16(out, typMap[u16(pos + 4 + j * 2)])
					pos += 4 + sz * 2
				}
				items.add(Triple(T_TLIST, cnt, s0))
			}

			val aItemMap = HashMap<Int, Int>()
			sec[T_AITEM]?.let { (cnt, st) ->
				val s0 = cur()
				var pos = st
				repeat(cnt) {
					aItemMap[pos] = cur()
					out.write(b[pos].toInt() and 0xFF)
					pos = remapAnnot(pos + 1, out, strMap, typMap, mtdMap)
				}
				items.add(Triple(T_AITEM, cnt, s0))
			}

			val eArrMap = HashMap<Int, Int>()
			sec[T_EARRAY]?.let { (cnt, st) ->
				val s0 = cur()
				var pos = st
				repeat(cnt) {
					eArrMap[pos] = cur()
					pos = remapArr(pos, out, strMap, typMap, mtdMap)
				}
				items.add(Triple(T_EARRAY, cnt, s0))
			}

			val aSetMap = remapU32ListSection(sec[T_ASET], T_ASET, out, ::cur, ::pad4, items, aItemMap, false) ?: return null
			val aRefMap =
				remapU32ListSection(sec[T_AREFLIST], T_AREFLIST, out, ::cur, ::pad4, items, aSetMap, true) ?: return null

			val aDirMap = HashMap<Int, Int>()
			sec[T_ADIR]?.let { (cnt, st) ->
				pad4()
				val s0 = cur()
				var pos = st
				repeat(cnt) {
					pos = align4(pos)
					pad4()
					aDirMap[pos] = cur()
					val ca = u32(pos)
					val fc = u32(pos + 4)
					val mc = u32(pos + 8)
					val pc = u32(pos + 12)
					pos += 16
					w32(out, if (ca == 0) 0 else aSetMap[ca] ?: return null)
					w32(out, fc)
					w32(out, mc)
					w32(out, pc)
					repeat(fc) {
						w32(out, u32(pos))
						w32(out, aSetMap[u32(pos + 4)] ?: return null)
						pos += 8
					}
					for ((c, map) in arrayOf(mc to aSetMap, pc to aRefMap)) {
						val pairs = ArrayList<Pair<Int, Int>>(c)
						repeat(c) {
							pairs.add(mtdMap[u32(pos)] to (map[u32(pos + 4)] ?: return null))
							pos += 8
						}
						pairs.sortBy { it.first }
						for ((idx, off) in pairs) {
							w32(out, idx)
							w32(out, off)
						}
					}
				}
				items.add(Triple(T_ADIR, cnt, s0))
			}

			val codeMap = HashMap<Int, Int>()
			sec[T_CODE]?.let { (cnt, st) ->
				pad4()
				val s0 = cur()
				var pos = st
				repeat(cnt) {
					pos = align4(pos)
					pad4()
					codeMap[pos] = cur()
					val tries = u16(pos + 6)
					val insns = u32(pos + 12)
					out.write(b, pos, 8)
					w32(out, 0)
					w32(out, insns)
					val code = b.copyOfRange(pos + 16, pos + 16 + insns * 2)
					if (!remapInsns(code, insns, strMap, typMap, mtdMap)) return null
					out.write(code)
					pos += 16 + insns * 2
					if (tries > 0) {
						if ((insns and 1) != 0) {
							w16(out, 0)
							pos += 2
						}
						val hOut = ByteArrayOutputStream()
						val hRel = HashMap<Int, Int>()
						val nextPos = remapCatches(pos + tries * 8, hOut, typMap, hRel)
						for (t in 0 until tries) {
							val tp = pos + t * 8
							out.write(b, tp, 6)
							w16(out, hRel[u16(tp + 6)] ?: return null)
						}
						out.write(hOut.toByteArray())
						pos = nextPos
					}
				}
				items.add(Triple(T_CODE, cnt, s0))
			}

			val cDataMap = HashMap<Int, Int>()
			sec[T_CDATA]?.let { (cnt, st) ->
				val s0 = cur()
				var pos = st
				repeat(cnt) {
					cDataMap[pos] = cur()
					pos = remapClassData(pos, out, mtdMap, codeMap) ?: return null
				}
				items.add(Triple(T_CDATA, cnt, s0))
			}

			pad4()
			val newMapOff = cur()
			items.add(Triple(T_MAP, 1, newMapOff))
			w32(out, items.size)
			for ((t, sz, off) in items) {
				w16(out, t)
				w16(out, 0)
				w32(out, sz)
				w32(out, off)
			}

			val dBytes = out.toByteArray()
			val res = ByteArray(dataOff + dBytes.size)
			b.copyInto(res, 0, 0, 112)
			if (downgrade035) setDex035(res)
			put32(res, 32, res.size)
			put32(res, 52, newMapOff)
			put32(res, 56, nS)
			put32(res, 60, if (nS > 0) oS else 0)
			put32(res, 64, nT)
			put32(res, 68, if (nT > 0) oT else 0)
			put32(res, 72, proCnt)
			put32(res, 76, if (proCnt > 0) oP else 0)
			put32(res, 80, fldCnt)
			put32(res, 84, if (fldCnt > 0) oF else 0)
			put32(res, 88, nM)
			put32(res, 92, if (nM > 0) oM else 0)
			put32(res, 96, clsCnt)
			put32(res, 100, if (clsCnt > 0) oC else 0)
			put32(res, 104, dBytes.size)
			put32(res, 108, dataOff)

			for (i in 0 until nS) put32(res, oS + i * 4, strDataOff[i])
			for (i in 0 until nT) put32(res, oT + i * 4, newTyps[i].first)
			for (i in 0 until proCnt) {
				val s = proOff + i * 12
				val d = oP + i * 12
				val po = u32(s + 8)
				put32(res, d, strMap[u32(s)])
				put32(res, d + 4, typMap[u32(s + 4)])
				put32(res, d + 8, if (po == 0) 0 else tListMap[po] ?: return null)
			}
			for (i in 0 until fldCnt) {
				val s = fldOff + i * 8
				val d = oF + i * 8
				put16(res, d, typMap[u16(s)])
				put16(res, d + 2, typMap[u16(s + 2)])
				put32(res, d + 4, strMap[u32(s + 4)])
			}
			for (i in 0 until nM) {
				val m = newM[i]
				val d = oM + i * 8
				put16(res, d, m.c)
				put16(res, d + 2, m.p)
				put32(res, d + 4, m.n)
			}
			for (i in 0 until clsCnt) {
				val s = clsOff + i * 32
				val d = oC + i * 32
				val sup = u32(s + 8)
				val ifc = u32(s + 12)
				val sfi = u32(s + 16)
				val ann = u32(s + 20)
				val cdo = u32(s + 24)
				val svo = u32(s + 28)
				put32(res, d, typMap[u32(s)])
				put32(res, d + 4, u32(s + 4))
				put32(res, d + 8, if (sup == -1) -1 else typMap[sup])
				put32(res, d + 12, if (ifc == 0) 0 else tListMap[ifc] ?: return null)
				put32(res, d + 16, if (sfi == -1) -1 else strMap[sfi])
				put32(res, d + 20, if (ann == 0) 0 else aDirMap[ann] ?: return null)
				put32(res, d + 24, if (cdo == 0) 0 else cDataMap[cdo] ?: return null)
				put32(res, d + 28, if (svo == 0) 0 else eArrMap[svo] ?: return null)
			}
			dBytes.copyInto(res, dataOff)
			fixChecksums(res)
			return res
		}

		private fun remapU32ListSection(
			entry: Pair<Int, Int>?,
			type: Int,
			out: ByteArrayOutputStream,
			cur: () -> Int,
			pad4: () -> Unit,
			items: MutableList<Triple<Int, Int, Int>>,
			refMap: Map<Int, Int>,
			allowZero: Boolean,
		): HashMap<Int, Int>? {
			val map = HashMap<Int, Int>()
			val (cnt, st) = entry ?: return map
			pad4()
			val s0 = cur()
			var pos = st
			repeat(cnt) {
				pos = align4(pos)
				pad4()
				map[pos] = cur()
				val sz = u32(pos)
				w32(out, sz)
				for (j in 0 until sz) {
					val r = u32(pos + 4 + j * 4)
					w32(out, if (allowZero && r == 0) 0 else refMap[r] ?: return null)
				}
				pos += 4 + sz * 4
			}
			items.add(Triple(type, cnt, s0))
			return map
		}

		private fun remapInsns(
			code: ByteArray,
			size: Int,
			sM: IntArray,
			tM: IntArray,
			mM: IntArray,
		): Boolean {
			var pc = 0
			while (pc < size) {
				val o = pc * 2
				val unit = u16(code, o)
				val op = unit and 0xFF
				when (op) {
					0x1a -> {
						val n = sM[u16(code, o + 2)]
						if (n > 0xFFFF) return false
						put16(code, o + 2, n)
					}

					0x1b -> {
						put32(code, o + 2, sM[u32(code, o + 2)])
					}

					0x1c, 0x1f, 0x20, 0x22, 0x23, 0x24, 0x25 -> {
						put16(code, o + 2, tM[u16(code, o + 2)])
					}

					in 0x6e..0x72, in 0x74..0x78, 0xfa, 0xfb -> {
						put16(code, o + 2, mM[u16(code, o + 2)])
					}
				}
				pc += insnStep(code, 0, pc, unit, op)
			}
			return true
		}

		fun insnStep(
			base: Int,
			pc: Int,
			unit: Int,
			op: Int,
		): Int = insnStep(b, base, pc, unit, op)

		private fun insnStep(
			buf: ByteArray,
			base: Int,
			pc: Int,
			unit: Int,
			op: Int,
		): Int {
			if (op == 0x00) {
				val p = base + pc * 2
				return when (unit) {
					0x0100 -> 4 + u16(buf, p + 2) * 2
					0x0200 -> 2 + u16(buf, p + 2) * 4
					0x0300 -> 4 + (u32(buf, p + 4) * u16(buf, p + 2) + 1) / 2
					else -> 1
				}
			}
			return W[op] - '0'
		}

		fun skipCatches(start: Int): Int {
			var (cnt, pos) = uleb(start)
			repeat(cnt) {
				val (sz, p1) = sleb(pos)
				pos = p1
				repeat(abs(sz)) { pos = ulebEnd(ulebEnd(pos)) }
				if (sz <= 0) pos = ulebEnd(pos)
			}
			return pos
		}

		private fun remapCatches(
			start: Int,
			out: ByteArrayOutputStream,
			tM: IntArray,
			rel: MutableMap<Int, Int>,
		): Int {
			var (cnt, pos) = uleb(start)
			wUleb(out, cnt)
			repeat(cnt) {
				rel[pos - start] = out.size()
				val (sz, p1) = sleb(pos)
				wSleb(out, sz)
				pos = p1
				repeat(abs(sz)) {
					val (t, p2) = uleb(pos)
					val (a, p3) = uleb(p2)
					wUleb(out, tM[t])
					wUleb(out, a)
					pos = p3
				}
				if (sz <= 0) {
					val (ca, p2) = uleb(pos)
					wUleb(out, ca)
					pos = p2
				}
			}
			return pos
		}

		private fun remapClassData(
			start: Int,
			out: ByteArrayOutputStream,
			mM: IntArray,
			cM: Map<Int, Int>,
		): Int? {
			var pos = start
			val counts =
				IntArray(4) {
					val (v, p) = uleb(pos)
					pos = p
					wUleb(out, v)
					v
				}
			val fStart = pos
			repeat(counts[0] + counts[1]) { pos = ulebEnd(ulebEnd(pos)) }
			out.write(b, fStart, pos - fStart)
			for (mc in intArrayOf(counts[2], counts[3])) {
				val list = ArrayList<Triple<Int, Int, Int>>(mc)
				var prev = 0
				repeat(mc) {
					val (df, p1) = uleb(pos)
					val (ac, p2) = uleb(p1)
					val (co, p3) = uleb(p2)
					prev += df
					list.add(Triple(mM[prev], ac, if (co == 0) 0 else cM[co] ?: return null))
					pos = p3
				}
				list.sortBy { it.first }
				var prevN = 0
				for ((ni, ac, nc) in list) {
					wUleb(out, ni - prevN)
					wUleb(out, ac)
					wUleb(out, nc)
					prevN = ni
				}
			}
			return pos
		}

		private fun remapArr(
			start: Int,
			out: ByteArrayOutputStream,
			sM: IntArray,
			tM: IntArray,
			mM: IntArray,
		): Int {
			var (cnt, pos) = uleb(start)
			wUleb(out, cnt)
			repeat(cnt) { pos = remapVal(pos, out, sM, tM, mM) }
			return pos
		}

		private fun remapAnnot(
			start: Int,
			out: ByteArrayOutputStream,
			sM: IntArray,
			tM: IntArray,
			mM: IntArray,
		): Int {
			val (ti, p1) = uleb(start)
			val (cnt, p2) = uleb(p1)
			wUleb(out, tM[ti])
			wUleb(out, cnt)
			var pos = p2
			repeat(cnt) {
				val (ni, pn) = uleb(pos)
				wUleb(out, sM[ni])
				pos = remapVal(pn, out, sM, tM, mM)
			}
			return pos
		}

		private fun remapVal(
			start: Int,
			out: ByteArrayOutputStream,
			sM: IntArray,
			tM: IntArray,
			mM: IntArray,
		): Int {
			val hdr = b[start].toInt() and 0xFF
			val t = hdr and 0x1F
			val arg = (hdr ushr 5) and 7
			var pos = start + 1
			when (t) {
				0x17, 0x18, 0x1a -> {
					val len = arg + 1
					var v = 0
					for (i in 0 until len) v = v or ((b[pos + i].toInt() and 0xFF) shl (i * 8))
					pos += len
					val mv =
						when (t) {
							0x17 -> sM[v]
							0x18 -> tM[v]
							else -> mM[v]
						}
					val nl =
						when {
							mv ushr 8 == 0 -> 1
							mv ushr 16 == 0 -> 2
							mv ushr 24 == 0 -> 3
							else -> 4
						}
					out.write(((nl - 1) shl 5) or t)
					for (i in 0 until nl) out.write((mv ushr (i * 8)) and 0xFF)
				}

				0x1c -> {
					out.write(hdr)
					pos = remapArr(pos, out, sM, tM, mM)
				}

				0x1d -> {
					out.write(hdr)
					pos = remapAnnot(pos, out, sM, tM, mM)
				}

				0x1e, 0x1f -> {
					out.write(hdr)
				}

				else -> {
					val len = if (t == 0) 1 else arg + 1
					out.write(hdr)
					out.write(b, pos, len)
					pos += len
				}
			}
			return pos
		}

		fun protoParams(
			protoIdx: Int,
			types: Array<String>,
		): List<String> {
			val po = u32(proOff + protoIdx * 12 + 8)
			if (po == 0) return emptyList()
			return List(u32(po)) { j -> types[u16(po + 4 + j * 2)] }
		}

		fun strAt(idx: Int): String {
			val (len, st) = uleb(u32(strOff + idx * 4))
			val chars = CharArray(len)
			var p = st
			var o = 0
			while (o < len) {
				val a = b[p++].toInt() and 0xFF
				if (a == 0) break
				chars[o++] =
					when {
						a < 0x80 -> a.toChar()
						(a and 0xE0) == 0xC0 -> (((a and 0x1F) shl 6) or (b[p++].toInt() and 0x3F)).toChar()
						else -> (((a and 0x0F) shl 12) or ((b[p++].toInt() and 0x3F) shl 6) or (b[p++].toInt() and 0x3F)).toChar()
					}
			}
			return String(chars, 0, o)
		}

		fun u16(o: Int) = u16(b, o)

		fun u32(o: Int) = u32(b, o)

		private fun u16(
			a: ByteArray,
			o: Int,
		) = (a[o].toInt() and 0xFF) or ((a[o + 1].toInt() and 0xFF) shl 8)

		private fun u32(
			a: ByteArray,
			o: Int,
		) = (a[o].toInt() and 0xFF) or ((a[o + 1].toInt() and 0xFF) shl 8) or
			((a[o + 2].toInt() and 0xFF) shl 16) or ((a[o + 3].toInt() and 0xFF) shl 24)

		private fun put16(
			a: ByteArray,
			o: Int,
			v: Int,
		) {
			a[o] = v.toByte()
			a[o + 1] = (v ushr 8).toByte()
		}

		private fun put32(
			a: ByteArray,
			o: Int,
			v: Int,
		) {
			a[o] = v.toByte()
			a[o + 1] = (v ushr 8).toByte()
			a[o + 2] = (v ushr 16).toByte()
			a[o + 3] = (v ushr 24).toByte()
		}

		private fun w16(
			out: ByteArrayOutputStream,
			v: Int,
		) {
			out.write(v and 0xFF)
			out.write((v ushr 8) and 0xFF)
		}

		private fun w32(
			out: ByteArrayOutputStream,
			v: Int,
		) {
			out.write(v and 0xFF)
			out.write((v ushr 8) and 0xFF)
			out.write((v ushr 16) and 0xFF)
			out.write((v ushr 24) and 0xFF)
		}

		private fun uleb(s: Int): Pair<Int, Int> {
			var r = 0
			var sh = 0
			var p = s
			while (true) {
				val c = b[p++].toInt() and 0xFF
				r = r or ((c and 0x7F) shl sh)
				if ((c and 0x80) == 0) return r to p
				sh += 7
			}
		}

		private fun ulebEnd(s: Int): Int {
			var p = s
			while ((b[p++].toInt() and 0x80) != 0) Unit
			return p
		}

		private fun sleb(s: Int): Pair<Int, Int> {
			var r = 0
			var sh = 0
			var p = s
			var c: Int
			do {
				c = b[p++].toInt() and 0xFF
				r = r or ((c and 0x7F) shl sh)
				sh += 7
			} while ((c and 0x80) != 0)
			if (sh < 32 && (c and 0x40) != 0) r = r or (-1 shl sh)
			return r to p
		}

		private fun wUleb(
			out: ByteArrayOutputStream,
			value: Int,
		) {
			var v = value
			do {
				var x = v and 0x7F
				v = v ushr 7
				if (v != 0) x = x or 0x80
				out.write(x)
			} while (v != 0)
		}

		private fun wSleb(
			out: ByteArrayOutputStream,
			value: Int,
		) {
			var v = value
			var more = true
			while (more) {
				var x = v and 0x7F
				v = v shr 7
				val s = (x and 0x40) != 0
				if ((v == 0 && !s) || (v == -1 && s)) more = false else x = x or 0x80
				out.write(x)
			}
		}
	}
}
