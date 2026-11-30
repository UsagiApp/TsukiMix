package eu.kanade.tachiyomi.network.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.util.system.WebViewUtil
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class CloudflareInterceptor(
	private val context: Context,
	private val cookieManager: AndroidCookieJar,
	defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, defaultUserAgentProvider) {
	private val executor = ContextCompat.getMainExecutor(context)
	private val hostLocks = ConcurrentHashMap<String, ReentrantReadWriteLock>()

	override fun shouldIntercept(response: Response): Boolean {
		if (response.header("Server") !in SERVER_CHECK) return false
		if (response.header("cf-mitigated") == "challenge") return true
		if (response.code !in ERROR_CODES) return false
		val body = response.peekBody(64L * 1024).string()
		return "challenge-error-title" in body || "challenge-error-text" in body
	}

	override fun intercept(chain: Interceptor.Chain): Response {
		val request = chain.request()
		val lock = hostLocks.getOrPut(request.url.host) { ReentrantReadWriteLock() }
		val (response, prev) =
			lock.read {
				val res = chain.proceed(request)
				if (!shouldIntercept(res)) return res
				res to clearance(request.url)
			}
		lock.write {
			if (isCleared(request.url, prev)) {
				response.close()
			} else {
				if (!WebViewUtil.supportsWebView(context)) return response
				solve(request, response, prev)
			}
		}
		return chain.proceed(request)
	}

	override fun intercept(
		chain: Interceptor.Chain,
		request: Request,
		response: Response,
	): Response {
		solve(request, response, clearance(request.url))
		return chain.proceed(request)
	}

	private fun clearance(url: HttpUrl) = cookieManager.get(url).firstOrNull { it.name == "cf_clearance" }?.value

	private fun isCleared(
		url: HttpUrl,
		prev: String?,
	) = clearance(url).let { !it.isNullOrBlank() && it != prev }

	private fun solve(
		request: Request,
		response: Response,
		prev: String?,
	) {
		try {
			response.close()
			cookieManager.remove(request.url, COOKIE_NAMES, 0)
			resolveWithWebView(request, prev)
		} catch (e: CloudflareBypassException) {
			throw IOException("Cloudflare bypass failed", e)
		} catch (e: Exception) {
			throw e as? IOException ?: IOException(e)
		}
	}

	@SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
	private fun resolveWithWebView(
		originalRequest: Request,
		prevClearance: String?,
	) {
		val latch = CountDownLatch(1)
		var webView: WebView? = null
		var challengeFound = false
		var bypassed = false
		var failed = false
		var gone = false
		// Non-GET requests (e.g. POST admin-ajax.php) earn clearance on site root
		val challengeUrl =
			if (originalRequest.method == "GET") {
				originalRequest.url.toString()
			} else {
				originalRequest.url
					.newBuilder()
					.encodedPath("/")
					.query(null)
					.fragment(null)
					.build()
					.toString()
			}
		val headers = parseHeaders(originalRequest.headers)

		executor.execute {
			val view = createWebView(originalRequest).also { webView = it }
			view.addJavascriptInterface(
				object {
					@Suppress("unused")
					@JavascriptInterface
					fun postMessage(event: String) {
						if (event == "fail") failed = true
						if (event == "fail" || event == "interactiveBegin") latch.countDown()
					}
				},
				"tsukimix",
			)
			view.webViewClient =
				object : WebViewClient() {
					override fun onPageFinished(
						view: WebView,
						url: String,
					) {
						if (!failed && isCleared(originalRequest.url, prevClearance)) {
							bypassed = true
							latch.countDown()
						}
						if (url == challengeUrl) {
							if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !challengeFound) {
								latch.countDown()
							} else {
								view.evaluateJavascript(LISTENER_JS, null)
							}
						}
					}

					override fun onReceivedHttpError(
						v: WebView?,
						req: WebResourceRequest?,
						err: WebResourceResponse?,
					) {
						if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && req?.isForMainFrame == true) {
							if (err?.responseHeaders?.get("cf-mitigated") == "challenge" || err?.statusCode in ERROR_CODES) {
								challengeFound = true
							} else {
								latch.countDown()
							}
						}
					}

					override fun onRenderProcessGone(
						view: WebView,
						detail: RenderProcessGoneDetail,
					): Boolean {
						gone = true
						latch.countDown()
						return true
					}
				}
			view.loadUrl(challengeUrl, headers)
		}

		latch.awaitFor30Seconds()
		executor.execute {
			webView?.run {
				if (!gone) {
					removeJavascriptInterface("tsukimix")
					stopLoading()
				}
				destroy()
			}
		}
		if (!bypassed) {
			cookieManager.remove(originalRequest.url, COOKIE_NAMES, 0)
			throw CloudflareBypassException()
		}
	}
}

private const val LISTENER_JS =
	"""addEventListener("message",({data})=>{if(data?.source==="cloudflare-challenge")tsukimix?.postMessage(data.event)})"""
private val ERROR_CODES = listOf(403, 503)
private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private val COOKIE_NAMES = listOf("cf_clearance")

private class CloudflareBypassException : Exception()
