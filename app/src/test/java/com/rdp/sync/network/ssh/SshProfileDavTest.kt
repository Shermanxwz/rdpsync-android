package com.rdp.sync.network.ssh

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SshProfileDavTest {
    private val valid = SshProfileCodec.encode(emptyList())

    @Test fun missingFileUsesAtomicCreateAndTouchesOnlySshFile() {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(404))
            s.enqueue(MockResponse().setResponseCode(201))
            val dav = SshProfileDav(s.url("/profiles/").toString(), "fake", "synthetic")
            val snapshot = dav.load()
            assertTrue(snapshot.canUpdate)
            dav.save(emptyList(), snapshot)
            assertEquals("/profiles/rdpsync_ssh_profiles.json", s.takeRequest().path)
            val put = s.takeRequest()
            assertEquals("PUT", put.method)
            assertEquals("*", put.getHeader("If-None-Match"))
            assertNull(put.getHeader("If-Match"))
            assertEquals(valid, put.body.readUtf8())
        }
    }

    @Test fun concurrentEditIsNotReplayedAsUnconditionalWrite() {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setBody(valid).addHeader("ETag", "\"original\""))
            s.enqueue(MockResponse().setResponseCode(412))
            val dav = SshProfileDav(s.url("/").toString(), "fake", "synthetic")
            val snapshot = dav.load()
            assertThrows(SshDavConflict::class.java) { dav.save(emptyList(), snapshot) }
            s.takeRequest()
            assertEquals("\"original\"", s.takeRequest().getHeader("If-Match"))
            assertEquals(2, s.requestCount)
        }
    }

    @Test fun snapshotCannotBeUsedByAnotherAccountInstance() {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(404))
            val one = SshProfileDav(s.url("/").toString(), "one", "synthetic")
            val two = SshProfileDav(s.url("/").toString(), "two", "synthetic")
            val snapshot = one.load()
            assertThrows(SshDavReadOnly::class.java) { two.save(emptyList(), snapshot) }
            assertEquals(1, s.requestCount)
        }
    }

    @Test fun rechecksAnExistingFileWithoutAStrongTagAndUsesAnyFreshStrongTag() {
        for ((initial, latest, expected) in listOf(
            Triple(null, null, "*"), Triple("W/\"old\"", "W/\"new\"", "*"), Triple(null, "\"latest\"", "\"latest\""),
        )) MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody(valid).apply { initial?.let { addHeader("ETag", it) } })
            s.enqueue(MockResponse().setBody(valid).apply { latest?.let { addHeader("ETag", it) } })
            s.enqueue(MockResponse().setResponseCode(204))
            val dav = SshProfileDav(s.url("/").toString(), "fake", "synthetic")
            val snapshot = dav.load()
            assertTrue(snapshot.canUpdate)
            dav.save(emptyList(), snapshot)
            assertEquals(3, s.requestCount)
            repeat(2) {
                val read = s.takeRequest()
                assertEquals("GET", read.method)
                assertEquals("no-cache, no-store", read.getHeader("Cache-Control"))
                assertEquals("/rdpsync_ssh_profiles.json", read.path)
            }
            val put = s.takeRequest()
            assertEquals("PUT", put.method)
            assertEquals(expected, put.getHeader("If-Match"))
            assertNull(put.getHeader("If-None-Match"))
        }
    }

    @Test fun missingChangedOrInvalidRecheckCannotOverwriteTheOriginal() {
        for (response in listOf(
            MockResponse().setResponseCode(404),
            MockResponse().setBody(valid + "\n"),
            MockResponse().setBody(valid).addHeader("ETag", "invalid"),
        )) MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody(valid).addHeader("ETag", "W/\"weak\""))
            s.enqueue(response)
            s.enqueue(MockResponse().setResponseCode(204))
            val dav = SshProfileDav(s.url("/").toString(), "fake", "synthetic")
            val snapshot = dav.load()
            assertThrows(SshDavConflict::class.java) { dav.save(emptyList(), snapshot) }
            assertEquals(2, s.requestCount)
            repeat(2) { assertEquals("GET", s.takeRequest().method) }
        }
    }

    @Test fun recheckFailureIsReportedBeforeAnyWriteIsAttempted() {
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody(valid))
            s.enqueue(MockResponse().setResponseCode(503))
            val dav = SshProfileDav(s.url("/").toString(), "fake", "synthetic")
            val existing = dav.load()
            assertThrows(SshDavReadOnly::class.java) { dav.save(emptyList(), existing) }
            assertEquals(2, s.requestCount)
            repeat(2) { assertEquals("GET", s.takeRequest().method) }
        }
    }

    @Test fun malformedAndMultipleTagsNeverAuthorizeAWrite() {
        for (tags in listOf(listOf("W/invalid"), listOf("*"), listOf("\"a\"", "\"b\""))) MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody(valid).apply { tags.forEach { addHeader("ETag", it) } })
            val dav = SshProfileDav(s.url("/").toString(), "fake", "synthetic")
            val snapshot = dav.load()
            assertFalse(snapshot.canUpdate)
            assertThrows(SshDavReadOnly::class.java) { dav.save(emptyList(), snapshot) }
            assertEquals(1, s.requestCount)
        }
    }
}
