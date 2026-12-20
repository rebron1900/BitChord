package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import com.music.bitchord.data.AppUpdateChecker.CheckResult
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class AppUpdateCheckTest {

    private companion object {
        const val NO_AUTH_HEADER = "<absent>"
    }

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        resetAutoCheckState()
    }

    @After
    fun tearDown() {
        server.shutdown()
        resetAutoCheckState()
    }

    @Suppress("UNCHECKED_CAST")
    private fun resetAutoCheckState() {
        val cls = AppUpdateChecker::class.java
        (cls.getDeclaredField("_available").apply { isAccessible = true }.get(AppUpdateChecker)
            as MutableStateFlow<AppUpdateChecker.UpdateInfo?>).value = null
        cls.getDeclaredField("hasCheckedOnce").apply { isAccessible = true }
            .setBoolean(AppUpdateChecker, false)
        cls.getDeclaredField("lastCheckAtMs").apply { isAccessible = true }
            .setLong(AppUpdateChecker, 0L)
        cls.getDeclaredField("lastCheckSucceeded").apply { isAccessible = true }
            .setBoolean(AppUpdateChecker, false)
    }

    private fun setAutoCheckState(
        hasChecked: Boolean,
        lastAtMs: Long,
        succeeded: Boolean,
        available: AppUpdateChecker.UpdateInfo? = null,
    ) {
        val cls = AppUpdateChecker::class.java
        @Suppress("UNCHECKED_CAST")
        (cls.getDeclaredField("_available").apply { isAccessible = true }.get(AppUpdateChecker)
            as MutableStateFlow<AppUpdateChecker.UpdateInfo?>).value = available
        cls.getDeclaredField("hasCheckedOnce").apply { isAccessible = true }
            .setBoolean(AppUpdateChecker, hasChecked)
        cls.getDeclaredField("lastCheckAtMs").apply { isAccessible = true }
            .setLong(AppUpdateChecker, lastAtMs)
        cls.getDeclaredField("lastCheckSucceeded").apply { isAccessible = true }
            .setBoolean(AppUpdateChecker, succeeded)
    }

    private fun apiUrl() = server.url("/api/releases/latest").toString()
    private fun pageUrl() = server.url("/rebron1900/BitChord/releases/latest").toString()

    @Test
    fun isNewerComparesNumericPartsAndPreReleaseMarkers() {
        assertTrue(AppUpdateChecker.isNewer("1.10", "1.9"))
        assertTrue(AppUpdateChecker.isNewer("1.11.3-fork", "1.11.2"))
        assertFalse(AppUpdateChecker.isNewer("1.11.3-fork", "1.11.3"))
        assertTrue(AppUpdateChecker.isNewer("1.11.4-fork", "1.11.3"))
        assertTrue(AppUpdateChecker.isNewer("1.11.3", "1.11.3-beta1"))
        assertFalse(AppUpdateChecker.isNewer("1.11.3", "1.11.3"))
        assertFalse(AppUpdateChecker.isNewer("1.11.2", "1.11.3"))
    }

    @Test
    fun extractReleaseTagFromUrlParsesTagPathOnly() {
        assertEquals(
            "v1.11.3-fork",
            AppUpdateChecker.extractReleaseTagFromUrl(
                "https://github.com/rebron1900/BitChord/releases/tag/v1.11.3-fork".toHttpUrl(),
            ),
        )
        assertNull(
            AppUpdateChecker.extractReleaseTagFromUrl(
                "https://github.com/rebron1900/BitChord/releases".toHttpUrl(),
            ),
        )
        assertNull(
            AppUpdateChecker.extractReleaseTagFromUrl(
                "https://github.com/rebron1900/BitChord/releases/tag/".toHttpUrl(),
            ),
        )
    }

    @Test
    fun apiSuccessReturnsUpdateWithAssetAndNotes() {
        val digest = "a".repeat(64)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "tag_name": "v1.11.4-fork",
                  "html_url": "https://github.com/rebron1900/BitChord/releases/tag/v1.11.4-fork",
                  "body": "Faster playback",
                  "assets": [
                    {
                      "name": "BitChord-v1.11.4_arm64-v8a.apk",
                      "browser_download_url": "https://example.com/app.apk",
                      "state": "uploaded",
                      "digest": "sha256:$digest",
                      "size": 1234
                    }
                  ]
                }
                """.trimIndent(),
            ),
        )

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
        )

        val update = (result as CheckResult.UpdateAvailable).info
        assertEquals("1.11.4-fork", update.version)
        assertEquals("https://example.com/app.apk", update.apkUrl)
        assertEquals(digest, update.apkSha256)
        assertEquals(1234L, update.apkSize)
        assertEquals("Faster playback", update.notes)
    }

    @Test
    fun apiUpToDateReturnsUpToDate() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "tag_name": "v1.11.3-fork",
                  "html_url": "https://github.com/rebron1900/BitChord/releases/tag/v1.11.3-fork",
                  "assets": []
                }
                """.trimIndent(),
            ),
        )

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
        )

        assertEquals(CheckResult.UpToDate, result)
    }

    @Test
    fun apiRateLimitFallsBackToWebRedirectAndFindsUpdate() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/releases/latest" -> MockResponse().setResponseCode(403)
                "/rebron1900/BitChord/releases/latest" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.3-fork")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.2",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
        )

        val update = (result as CheckResult.UpdateAvailable).info
        assertEquals("1.11.3-fork", update.version)
        assertNull(update.apkUrl)
        assertNull(update.notes)
        assertTrue(update.releaseUrl.endsWith("/rebron1900/BitChord/releases/tag/v1.11.3-fork"))
    }

    @Test
    fun apiInvalidJsonFallsBackToWebRedirectAndReportsUpToDate() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/releases/latest" -> MockResponse().setResponseCode(200).setBody("{not-json")
                "/rebron1900/BitChord/releases/latest" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.3-fork")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
        )

        assertEquals(CheckResult.UpToDate, result)
    }

    @Test
    fun apiAndFallbackBothFailingReturnsFailedWithBothReasons() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/releases/latest" -> MockResponse().setResponseCode(429)
                "/rebron1900/BitChord/releases/latest" -> MockResponse().setResponseCode(503)
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.2",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
        )

        val failed = result as CheckResult.Failed
        assertTrue(failed.reason.contains("429"))
        assertTrue(failed.reason.contains("503"))
    }

    @Test
    fun fallbackRedirectWithoutTagReturnsFailed() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/releases/latest" -> MockResponse().setResponseCode(403)
                "/rebron1900/BitChord/releases/latest" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/rebron1900/BitChord/releases")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.2",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
        )

        assertTrue(result is CheckResult.Failed)
    }

    @Test
    fun tvBuildDoesNotFallBackToPhoneWebRedirect() {
        val pageHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/releases/latest" -> MockResponse().setResponseCode(403)
                "/rebron1900/BitChord/releases/latest" -> {
                    pageHits.incrementAndGet()
                    MockResponse().setResponseCode(302)
                        .setHeader("Location", "/rebron1900/BitChord/releases/tag/v9.9.9")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = true,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.2",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChordTV-",
            baseClient = client,
        )

        assertTrue(result is CheckResult.Failed)
        assertEquals(0, pageHits.get())
    }

    @Test
    fun shouldRunAutoCheckAppliesFailureAndSuccessCooldowns() {
        assertTrue(AppUpdateChecker.shouldRunAutoCheck(nowMs = 1_000L))

        // Failure cooldown: 10 minutes
        setAutoCheckState(hasChecked = true, lastAtMs = 1_000L, succeeded = false)
        assertFalse(AppUpdateChecker.shouldRunAutoCheck(nowMs = 1_000L + AppUpdateChecker.AUTO_RETRY_FAILURE_MS - 1))
        assertTrue(AppUpdateChecker.shouldRunAutoCheck(nowMs = 1_000L + AppUpdateChecker.AUTO_RETRY_FAILURE_MS))

        // Success cooldown: 6 hours
        setAutoCheckState(hasChecked = true, lastAtMs = 1_000L, succeeded = true)
        assertFalse(AppUpdateChecker.shouldRunAutoCheck(nowMs = 1_000L + AppUpdateChecker.AUTO_RECHECK_SUCCESS_MS - 1))
        assertTrue(AppUpdateChecker.shouldRunAutoCheck(nowMs = 1_000L + AppUpdateChecker.AUTO_RECHECK_SUCCESS_MS))

        // Skip auto recheck when an update is already known
        setAutoCheckState(
            hasChecked = true,
            lastAtMs = 1_000L,
            succeeded = true,
            available = AppUpdateChecker.UpdateInfo("1.11.4", "https://example.com", null, notes = null),
        )
        assertFalse(AppUpdateChecker.shouldRunAutoCheck(nowMs = 1_000L + AppUpdateChecker.AUTO_RECHECK_SUCCESS_MS * 2))
    }

    @Test
    fun configuredTokenSendsBearerHeaderOnApiRequestOnly() {
        val token = "ghp_testToken123"
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "tag_name": "v1.11.4-fork",
                  "html_url": "https://github.com/rebron1900/BitChord/releases/tag/v1.11.4-fork",
                  "assets": []
                }
                """.trimIndent(),
            ),
        )

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = "  $token  ",
            manual = true,
        )

        assertTrue(result is CheckResult.UpdateAvailable)
        val request = server.takeRequest()
        assertEquals("Bearer $token", request.getHeader("Authorization"))
    }

    @Test
    fun blankTokenDoesNotSendAuthorizationHeader() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "tag_name": "v1.11.3-fork",
                  "html_url": "https://github.com/rebron1900/BitChord/releases/tag/v1.11.3-fork",
                  "assets": []
                }
                """.trimIndent(),
            ),
        )

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = "   ",
            manual = true,
        )

        assertEquals(CheckResult.UpToDate, result)
        val request = server.takeRequest()
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun webFallbackDoesNotCarryAuthorizationHeader() {
        val token = "ghp_secretMustNotLeak"
        val authHeaders = ConcurrentHashMap<String, String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.path?.let { path ->
                    authHeaders[path] = request.getHeader("Authorization") ?: NO_AUTH_HEADER
                }
                return when (request.path) {
                    "/api/releases/latest" -> MockResponse().setResponseCode(403)
                    "/rebron1900/BitChord/releases/latest" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.4-fork")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = token,
            manual = false,
        )

        assertTrue(result is CheckResult.UpdateAvailable)
        assertEquals("Bearer $token", authHeaders["/api/releases/latest"])
        assertTrue(authHeaders.containsKey("/rebron1900/BitChord/releases/latest"))
        assertEquals(NO_AUTH_HEADER, authHeaders["/rebron1900/BitChord/releases/latest"])
    }

    @Test
    fun apiRedirectDoesNotFollowOrLeakAuthorizationHeader() {
        val token = "ghp_secretMustNotFollow"
        val authHeaders = ConcurrentHashMap<String, String>()
        val leakedHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.path?.let { path ->
                    authHeaders[path] = request.getHeader("Authorization") ?: NO_AUTH_HEADER
                }
                return when (request.path) {
                    "/api/releases/latest" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "/leaked-target")
                    "/leaked-target" -> {
                        leakedHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody("{}")
                    }
                    "/rebron1900/BitChord/releases/latest" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.4-fork")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = token,
            manual = false,
        )

        val update = (result as CheckResult.UpdateAvailable).info
        assertEquals("1.11.4-fork", update.version)
        assertEquals(0, leakedHits.get())
        assertEquals("Bearer $token", authHeaders["/api/releases/latest"])
        assertEquals(NO_AUTH_HEADER, authHeaders["/rebron1900/BitChord/releases/latest"])
    }

    @Test
    fun tokenUnauthorizedFailsExplicitlyOnManualCheck() {
        val token = "ghp_expiredToken"
        val pageHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/releases/latest" -> MockResponse().setResponseCode(401)
                "/rebron1900/BitChord/releases/latest" -> {
                    pageHits.incrementAndGet()
                    MockResponse().setResponseCode(302)
                        .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.4-fork")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = token,
            manual = true,
        )

        val failed = result as CheckResult.Failed
        assertTrue(failed.reason.contains("401"))
        assertFalse(failed.reason.contains(token))
        assertEquals(0, pageHits.get())
    }

    @Test
    fun tokenUnauthorizedFallsBackSilentlyOnAutoCheck() {
        val token = "ghp_expiredToken"
        val authHeaders = ConcurrentHashMap<String, String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.path?.let { path ->
                    authHeaders[path] = request.getHeader("Authorization") ?: NO_AUTH_HEADER
                }
                return when (request.path) {
                    "/api/releases/latest" -> MockResponse().setResponseCode(401)
                    "/rebron1900/BitChord/releases/latest" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.4-fork")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val result = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = token,
            manual = false,
        )

        val update = (result as CheckResult.UpdateAvailable).info
        assertEquals("1.11.4-fork", update.version)
        assertNull(update.apkUrl)
        assertEquals("Bearer $token", authHeaders["/api/releases/latest"])
        assertEquals(NO_AUTH_HEADER, authHeaders["/rebron1900/BitChord/releases/latest"])
    }

    @Test
    fun invalidTokenCharactersFailManualAndFallbackAutoWithoutLeakingToken() {
        val badToken = "ghp_bad\ntoken"
        val pageHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/rebron1900/BitChord/releases/latest" -> {
                        pageHits.incrementAndGet()
                        MockResponse().setResponseCode(302)
                            .setHeader("Location", "/rebron1900/BitChord/releases/tag/v1.11.4-fork")
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }

        val manualResult = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = badToken,
            manual = true,
        )
        val failed = manualResult as CheckResult.Failed
        assertFalse(failed.reason.contains("ghp_bad"))
        assertEquals(0, pageHits.get())

        val autoResult = AppUpdateChecker.checkForUpdate(
            isTv = false,
            apiUrl = apiUrl(),
            latestPageUrl = pageUrl(),
            currentVersion = "1.11.3",
            supportedAbis = listOf("arm64-v8a"),
            prefix = "BitChord-",
            baseClient = client,
            githubToken = badToken,
            manual = false,
        )
        assertTrue(autoResult is CheckResult.UpdateAvailable)
        assertEquals(1, pageHits.get())
    }
}
