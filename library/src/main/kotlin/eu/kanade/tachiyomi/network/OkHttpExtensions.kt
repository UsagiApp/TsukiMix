package eu.kanade.tachiyomi.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import rx.Producer
import rx.Subscription
import java.io.IOException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resumeWithException

val jsonMime = "application/json; charset=utf-8".toMediaType()

@OptIn(ExperimentalAtomicApi::class)
fun Call.asObservable(): Observable<Response> {
	return Observable.unsafeCreate { subscriber ->
		val call = clone()
		val requestArbiter =
			object : Producer, Subscription {
				val boolean = AtomicBoolean(false)

				override fun request(n: Long) {
					if (n == 0L || !boolean.compareAndSet(expectedValue = false, newValue = true)) return
					try {
						val response = call.execute()
						if (!subscriber.isUnsubscribed) {
							subscriber.onNext(response)
							subscriber.onCompleted()
						} else {
							response.close()
						}
					} catch (e: Exception) {
						if (!subscriber.isUnsubscribed) {
							subscriber.onError(e)
						}
					}
				}

				override fun unsubscribe() {
					call.cancel()
				}

				override fun isUnsubscribed(): Boolean = call.isCanceled()
			}

		subscriber.add(requestArbiter)
		subscriber.setProducer(requestArbiter)
	}
}

fun Call.asObservableSuccess(): Observable<Response> =
	asObservable().doOnNext { response ->
		if (!response.isSuccessful) {
			response.close()
			throw HttpException(response.code)
		}
	}

@OptIn(ExperimentalCoroutinesApi::class)
suspend fun Call.await(): Response =
	suspendCancellableCoroutine { continuation ->
		enqueue(
			object : Callback {
				override fun onResponse(
					call: Call,
					response: Response,
				) {
					continuation.resume(response) { _, value, _ -> value.body.close() }
				}

				override fun onFailure(
					call: Call,
					e: IOException,
				) {
					if (!continuation.isCancelled) continuation.resumeWithException(e)
				}
			},
		)
		continuation.invokeOnCancellation { runCatching { cancel() } }
	}

suspend fun Call.awaitSuccess(): Response {
	val response = await()
	if (!response.isSuccessful) {
		response.close()
		throw HttpException(response.code)
	}
	return response
}

fun OkHttpClient.newCachelessCallWithProgress(
	request: Request,
	listener: ProgressListener,
): Call {
	val progressClient =
		newBuilder()
			.cache(null)
			.addNetworkInterceptor { chain ->
				val originalResponse = chain.proceed(chain.request())
				originalResponse
					.newBuilder()
					.body(ProgressResponseBody(originalResponse.body, listener))
					.build()
			}.build()
	return progressClient.newCall(request)
}

class HttpException(
	val code: Int,
) : IllegalStateException("HTTP error $code")

/**
 * Decode the [Response] body into the given type using kotlinx.serialization JSON + Okio.
 *
 * @since extensions-lib 1.5
 */
context(_: Json)
inline fun <reified T> Response.parseAs(): T = decodeFromJsonResponse(serializer(), this)

context(json: Json)
fun <T> decodeFromJsonResponse(
	deserializer: DeserializationStrategy<T>,
	response: Response,
): T =
	response.body.source().use {
		json.decodeFromBufferedSource(deserializer, it)
	}
