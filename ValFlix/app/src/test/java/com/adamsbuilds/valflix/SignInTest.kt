package com.adamsbuilds.valflix

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.adamsbuilds.valflix.accounts.SignIn
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.Prefs
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Sign-in renewals: saved at once, each code sent once, a gone sign-in stops all requests. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SignInTest {
    private lateinit var prefs: Prefs
    private val sent = mutableListOf<String>()
    private var answer: (String) -> HttpResult = { HttpResult(-1, "") }

    private var unlinked = 0

    private fun keeper(retries: Int = 0) = SignIn(
        prefs, "svc", "Service", "svc.token", "svc.refresh", "svc.expires",
        earlySec = 120, quickRetries = retries,
        send = { code -> sent += code; answer(code) },
        values = { o ->
            buildMap {
                put("svc.token", o.optString("access_token"))
                put("svc.refresh", o.optString("refresh_token"))
                put("svc.expires", System.currentTimeMillis() / 1000 + o.optLong("expires_in", 3600))
            }
        },
        onGone = { unlinked++; prefs.remove("svc.token", "svc.refresh", "svc.expires") },
    )

    private fun pair(n: Int) = HttpResult(200, JSONObject().put("access_token", "a$n").put("refresh_token", "r$n").put("expires_in", 3600).toString())

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("valflix", 0).edit().clear().commit()
        prefs = Prefs(context)
        sent.clear()
        unlinked = 0
    }

    private fun linkedExpired() {
        prefs.setNow(mapOf("svc.token" to "a0", "svc.refresh" to "r0", "svc.expires" to System.currentTimeMillis() / 1000 - 10))
    }

    @Test fun renewsOnceAndSavesTheNewPair() = runBlocking {
        linkedExpired()
        answer = { pair(1) }
        val s = keeper()
        assertEquals(SignIn.Renewal.RENEWED, s.ensureFresh())
        assertEquals("a1", prefs.str("svc.token"))
        assertEquals("r1", prefs.str("svc.refresh"))
        // Not due again: the new code isn't sent, and the old one never is.
        assertEquals(SignIn.Renewal.NOT_DUE, s.ensureFresh())
        assertEquals(listOf("r0"), sent)
    }

    @Test fun aSpentCodeUnlinksOnceWithOneNote() = runBlocking {
        linkedExpired()
        SignIn.alerts.value = emptySet()
        answer = { HttpResult(401, """{"error":"invalid_grant","message":"Refresh token is invalid."}""") }
        val s = keeper()
        var requests = 0
        val r = s.call { requests++; HttpResult(200, "{}") }
        assertEquals(401, r.code)
        assertEquals(0, requests)
        assertEquals(1, unlinked)
        assertEquals("", prefs.str("svc.refresh"))
        assertFalse(s.rejected)
        assertTrue("Service" in SignIn.alerts.value)
        // The history says what was sent and what came back.
        assertTrue(SignIn.historyLines(prefs).last().contains("ended by Service"))
        // Linking again works as normal and is recorded.
        s.save(JSONObject(pair(2).body))
        assertEquals("r2", prefs.str("svc.refresh"))
        assertTrue(SignIn.historyLines(prefs).last().contains("linked"))
    }

    @Test fun refusedBeforeThisVersionIsUnlinkedOnFirstUse() = runBlocking {
        prefs.setNow(mapOf("svc.token" to "a0", "svc.refresh" to "r0", "svc.expires" to System.currentTimeMillis() / 1000 + 3000, "svc.rejected" to true))
        val s = keeper()
        var requests = 0
        s.call { requests++; HttpResult(200, "{}") }
        assertEquals(0, requests)
        assertEquals(1, unlinked)
        assertTrue(sent.isEmpty())
    }

    @Test fun aRefusedRequestRenewsOnceAndTriesAgain() = runBlocking {
        prefs.setNow(mapOf("svc.token" to "a0", "svc.refresh" to "r0", "svc.expires" to System.currentTimeMillis() / 1000 + 3000))
        answer = { pair(1) }
        val s = keeper()
        val r = s.call { if (prefs.str("svc.token") == "a1") HttpResult(200, "{}") else HttpResult(401, "{}") }
        assertEquals(200, r.code)
        assertEquals(listOf("r0"), sent)
    }

    @Test fun noAnswerResendsTheSameCodeInTheWindowThenWaits() = runBlocking {
        linkedExpired()
        var tries = 0
        answer = { if (++tries < 2) HttpResult(-1, "timeout") else pair(1) }
        val s = keeper(retries = 1)
        assertEquals(SignIn.Renewal.RENEWED, s.ensureFresh())
        assertEquals(listOf("r0", "r0"), sent)
        assertEquals("r1", prefs.str("svc.refresh"))

        // Never answering: one attempt (no quick retries here), then a minute's pause with nothing sent.
        linkedExpired(); sent.clear()
        answer = { HttpResult(-1, "timeout") }
        val quiet = keeper()
        assertEquals(SignIn.Renewal.NO_ANSWER, quiet.ensureFresh())
        assertEquals(SignIn.Renewal.NO_ANSWER, quiet.ensureFresh())
        assertEquals(1, sent.size)
        assertFalse(quiet.rejected)
    }

    @Test fun leavingThePageDoesNotLoseARenewal() = runBlocking {
        linkedExpired()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        answer = { pair(1) }
        val s = SignIn(
            prefs, "svc", "Service", "svc.token", "svc.refresh", "svc.expires", earlySec = 120,
            // The service is still answering when the page that asked for the renewal is left.
            send = { code -> sent += code; started.complete(Unit); kotlinx.coroutines.delay(300); answer(code) },
            values = { o -> mapOf("svc.token" to o.optString("access_token"), "svc.refresh" to o.optString("refresh_token"), "svc.expires" to System.currentTimeMillis() / 1000 + 3600) },
        )
        val page = launch(kotlinx.coroutines.Dispatchers.Default) { s.ensureFresh() }
        started.await()
        page.cancel()
        s.await()
        // The answer was still saved: the spent code r0 is never held (or sent) again.
        assertEquals("r1", prefs.str("svc.refresh"))
        assertEquals(listOf("r0"), sent)
    }

    @Test fun newInstallsStartWithRogerEbertAndMyAnimeListOff() {
        assertFalse(prefs.bool("ratings.src.rogerebert", true))
        assertFalse(prefs.bool("ratings.src.myanimelist", true))
        assertTrue(prefs.bool("ratings.src.imdb", true))
    }
}
