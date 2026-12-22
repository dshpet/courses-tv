package io.github.dshpet.coursestv

import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** The catalog against a made-up service: [answer] gives each request's status and body, or throws when offline. */
class CatalogTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val answered = CopyOnWriteArrayList<String>()
    @Volatile private var answer: (Request) -> Pair<Int, String> = { 200 to "{}" }

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val (code, body) = try {
            answer(request)
        } finally {
            answered += "${request.method} ${request.url.encodedPath}"
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val unused = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, _ -> error(method.name) } as SharedPreferences

    /** The app as just started: nothing in memory, what the TV kept in [folder]. */
    private fun started() = Catalog(Api(http, token = { "token" }, writes = true), scope, unused, Stash(folder.root), retryAfterMillis = listOf(1, 1))

    private val lecture = Lecture(1, "ZV1001-L01", "First", "", 1800, "", "")
    private val course = Course(1001, 5001, "Markets and Lighthouses", "", "", 1.0, listOf(lecture))

    private fun named(name: String) = """{"course_id":1001,"course_name":"$name"}"""

    private suspend fun until(condition: () -> Boolean) = withTimeout(2000) { while (!condition()) delay(5) }

    /** Reads the course once, so that the TV keeps "Kept". */
    private suspend fun keepCourse() {
        answer = { 200 to named("Kept") }
        started().details(1001)
        until { folder.root.listFiles().orEmpty().any { it.extension != "tmp" } }
    }

    @After
    fun stop() = scope.cancel()

    @Test
    fun `a change completes though its screen closes halfway`() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        answer = { request ->
            if (request.url.encodedPath.startsWith("/customer")) {
                asked.complete(Unit)
                closed.await()
            }
            200 to """{"customer":{"id":"7"}}"""
        }
        val catalog = started()
        val screen = launch(Dispatchers.Default) { catalog.addToList(course) }
        asked.await()
        screen.cancel()
        closed.countDown()
        until { "POST /rest/V1/watchlist/mine/items" in answered }
    }

    @Test
    fun `offline, a fresh read gives what the TV kept and an exact one fails`() = runBlocking {
        keepCourse()
        answer = { throw IOException("offline") }
        assertEquals("Kept", started().details(1001).title)
        assertTrue(attempt { started().details(1001, Source.Exact) }.exceptionOrNull() is IOException)
    }

    @Test
    fun `a damaged answer gives what the TV kept, and doesn't replace it`() = runBlocking {
        keepCourse()
        answer = { 200 to """{"course_id":10""" }
        assertEquals("Kept", started().details(1001).title)
        delay(50) // a write would be under way
        assertEquals("Kept", started().details(1001, Source.Kept).title)
    }

    @Test
    fun `an ended session is reported, not covered by what the TV kept`() = runBlocking {
        keepCourse()
        answer = { 401 to "" }
        assertTrue(attempt { started().details(1001) }.exceptionOrNull() is SignedOutException)
    }

    @Test
    fun `progress is read after the save under way`() = runBlocking {
        val save = CountDownLatch(1)
        answer = { request ->
            if (request.method == "POST") save.await()
            200 to named("Markets")
        }
        val catalog = started()
        catalog.saveProgress(course, lecture, 600)
        val read = async { catalog.course(1001, Source.Exact) }
        delay(50)
        save.countDown()
        read.await()
        assertEquals(listOf("POST", "GET"), answered.filter { it.endsWith("/lectureprogress/mine") }.map { it.substringBefore(' ') })
    }

    private fun saves() = answered.count { it == "POST /rest/V1/lectureprogress/mine" }

    @Test
    fun `a progress save that fails is tried again`() = runBlocking {
        answer = { if (saves() < 2) throw IOException("offline") else 200 to "{}" }
        started().saveProgress(course, lecture, 600)
        until { saves() == 3 }
        delay(50)
        assertEquals("not after it succeeds", 3, saves())
    }

    @Test
    fun `a progress save isn't tried again forever, nor without a session`() = runBlocking {
        answer = { throw IOException("offline") }
        started().saveProgress(course, lecture, 600)
        until { saves() == 3 }
        delay(50)
        assertEquals(3, saves())

        answered.clear()
        answer = { 401 to "" }
        started().saveProgress(course, lecture, 600)
        until { saves() == 1 }
        delay(50)
        assertEquals(1, saves())
    }
}
