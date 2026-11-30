package org.draken.tsukimix.core.parser.external

import android.os.Build
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.AlgorithmParametersSpi
import java.security.Provider
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.EllipticCurve
import java.security.spec.InvalidKeySpecException
import java.security.spec.InvalidParameterSpecException
import java.security.spec.KeySpec
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.SecretKeyFactorySpi
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object CompatCryptoProvider {
	private const val PROVIDER_NAME = "TsukiMixCompat"

	@Volatile
	private var installed = false

	fun installIfNeeded() {
		if (installed || Build.VERSION.SDK_INT >= 26) return
		synchronized(this) {
			if (installed || Security.getProvider(PROVIDER_NAME) != null) {
				installed = true
				return
			}
			val needsEcParams = runCatching { AlgorithmParameters.getInstance("EC") }.isFailure
			val needsPbkdf256 = runCatching { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256") }.isFailure
			val needsPbkdf512 = runCatching { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512") }.isFailure
			if (needsEcParams || needsPbkdf256 || needsPbkdf512) {
				@Suppress("DEPRECATION")
				Security.addProvider(
					object : Provider(PROVIDER_NAME, 1.0, "Backport JCA algorithms for API < 26") {
						init {
							if (needsEcParams) {
								put("AlgorithmParameters.EC", EcAlgorithmParametersSpi::class.java.name)
							}
							if (needsPbkdf256) {
								put("SecretKeyFactory.PBKDF2WithHmacSHA256", Pbkdf2Sha256Spi::class.java.name)
							}
							if (needsPbkdf512) {
								put("SecretKeyFactory.PBKDF2WithHmacSHA512", Pbkdf2Sha512Spi::class.java.name)
							}
						}
					},
				)
			}
			installed = true
		}
	}

	class EcAlgorithmParametersSpi : AlgorithmParametersSpi() {
		private var ecSpec: ECParameterSpec? = null

		override fun engineInit(paramSpec: AlgorithmParameterSpec?) {
			ecSpec =
				when (paramSpec) {
					is ECParameterSpec -> paramSpec
					is ECGenParameterSpec -> resolveCurve(paramSpec.name)
					else -> throw InvalidParameterSpecException("Unsupported spec: ${paramSpec?.javaClass?.name}")
				}
		}

		override fun engineInit(params: ByteArray?) = throw IOException("DER decoding not supported")

		override fun engineInit(
			params: ByteArray?,
			format: String?,
		) = throw IOException("DER decoding not supported")

		@Suppress("UNCHECKED_CAST")
		override fun <T : AlgorithmParameterSpec> engineGetParameterSpec(paramSpec: Class<T>): T {
			val spec = ecSpec ?: throw InvalidParameterSpecException("Not initialized")
			if (paramSpec.isAssignableFrom(ECParameterSpec::class.java)) return spec as T
			throw InvalidParameterSpecException("Unsupported spec: ${paramSpec.name}")
		}

		override fun engineGetEncoded(): ByteArray = throw IOException("DER encoding not supported")

		override fun engineGetEncoded(format: String?): ByteArray = throw IOException("DER encoding not supported")

		override fun engineToString(): String = ecSpec?.toString() ?: "EC(uninitialized)"

		private companion object {
			private fun hex(s: String) = BigInteger(s, 16)

			private fun curve(
				p: String,
				a: String,
				b: String,
				gx: String,
				gy: String,
				n: String,
			) = ECParameterSpec(
				EllipticCurve(ECFieldFp(hex(p)), hex(a), hex(b)),
				ECPoint(hex(gx), hex(gy)),
				hex(n),
				1,
			)

			val p256 by lazy {
				curve(
					p = "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff",
					a = "ffffffff00000001000000000000000000000000fffffffffffffffffffffffc",
					b = "5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b",
					gx = "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296",
					gy = "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5",
					n = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551",
				)
			}
			val p384 by lazy {
				curve(
					p = "fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffeffffffff0000000000000000ffffffff",
					a = "fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffeffffffff0000000000000000fffffffc",
					b = "b3312fa7e23ee7e4988e056be3f82d19181d9c6efe8141120314088f5013875ac656398d8a2ed19d2a85c8edd3ec2aef",
					gx = "aa87ca22be8b05378eb1c71ef320ad746e1d3b628ba79b9859f741e082542a385502f25dbf55296c3a545e3872760ab7",
					gy = "3617de4a96262c6f5d9e98bf9292dc29f8f41dbd289a147ce9da3113b5f0b8c00a60b1ce1d7e819d7a431d7c90ea0e5f",
					n = "ffffffffffffffffffffffffffffffffffffffffffffffffc7634d81f4372ddf581a0db248b0a77aecec196accc52973",
				)
			}
			val p521 by lazy {
				curve(
					p =
						"01ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff" +
							"ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
					a =
						"01ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff" +
							"fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffc",
					b =
						"0051953eb9618e1c9a1f929a21a0b68540eea2da725b99b315f3b8b489918ef109" +
							"e156193951ec7e937b1652c0bd3bb1bf073573df883d2c34f1ef451fd46b503f00",
					gx =
						"00c6858e06b70404e9cd9e3ecb662395b4429c648139053fb521f828af606b4d3d" +
							"baa14b5e77efe75928fe1dc127a2ffa8de3348b3c1856a429bf97e7e31c2e5bd66",
					gy =
						"011839296a789a3bc0045c8a5fb42c7d1bd998f54449579b446817afbd17273e66" +
							"2c97ee72995ef42640c550b9013fad0761353c7086a272c24088be94769fd16650",
					n =
						"01ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff" +
							"fa51868783bf2f966b7fcc0148f709a5d03bb5c9b8899c47aebb6fb71e91386409",
				)
			}

			fun resolveCurve(name: String): ECParameterSpec =
				when (name.lowercase(Locale.ROOT)) {
					"secp256r1", "prime256v1", "p-256", "nistp256", "1.2.840.10045.3.1.7" -> p256
					"secp384r1", "p-384", "nistp384", "1.3.132.0.34" -> p384
					"secp521r1", "p-521", "nistp521", "1.3.132.0.35" -> p521
					else -> throw InvalidParameterSpecException("Unsupported EC curve: $name")
				}
		}
	}

	abstract class Pbkdf2HmacSpi(
		private val macAlgo: String,
		private val keyAlgo: String,
	) : SecretKeyFactorySpi() {
		override fun engineGenerateSecret(keySpec: KeySpec?): SecretKey {
			val spec = keySpec as? PBEKeySpec ?: throw InvalidKeySpecException("Expected PBEKeySpec")
			val salt = spec.salt ?: throw InvalidKeySpecException("Salt is required")
			val iterations = spec.iterationCount
			val keyLenBytes = (spec.keyLength + 7) / 8
			if (iterations <= 0 || keyLenBytes <= 0) throw InvalidKeySpecException("Invalid PBKDF2 params")

			val mac = Mac.getInstance(macAlgo)
			val passwordBytes = String(spec.password).toByteArray(Charsets.UTF_8)
			try {
				mac.init(SecretKeySpec(passwordBytes, macAlgo))
			} finally {
				passwordBytes.fill(0)
			}
			val hLen = mac.macLength
			val blocks = (keyLenBytes + hLen - 1) / hLen
			val out = ByteArray(blocks * hLen)
			val intBuf = ByteArray(4)

			for (block in 1..blocks) {
				intBuf[0] = (block ushr 24).toByte()
				intBuf[1] = (block ushr 16).toByte()
				intBuf[2] = (block ushr 8).toByte()
				intBuf[3] = block.toByte()
				mac.update(salt)
				var u = mac.doFinal(intBuf)
				val t = u.copyOf()
				for (i in 2..iterations) {
					u = mac.doFinal(u)
					for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
				}
				System.arraycopy(t, 0, out, (block - 1) * hLen, hLen)
			}
			return SecretKeySpec(out.copyOf(keyLenBytes), keyAlgo)
		}

		override fun engineGetKeySpec(
			key: SecretKey?,
			keySpec: Class<*>?,
		): KeySpec = throw InvalidKeySpecException("Not supported")

		override fun engineTranslateKey(key: SecretKey?): SecretKey = key ?: throw InvalidKeySpecException("Null key")
	}

	class Pbkdf2Sha256Spi : Pbkdf2HmacSpi("HmacSHA256", "PBKDF2WithHmacSHA256")

	class Pbkdf2Sha512Spi : Pbkdf2HmacSpi("HmacSHA512", "PBKDF2WithHmacSHA512")
}
