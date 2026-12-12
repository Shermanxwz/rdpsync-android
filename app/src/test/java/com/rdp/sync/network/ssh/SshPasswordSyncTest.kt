// SPDX-License-Identifier: MIT
package com.rdp.sync.network.ssh

import java.io.IOException
import java.util.UUID
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SshPasswordSyncTest {
    private fun host() = SshProfileWire(UUID.randomUUID().toString(), "Fixture", "host.invalid", 22,
        "tester", "", emptyList(), "", "", 0)
    private val row = host()
    private val value = " 密码 🔐 \\\" " + UUID.randomUUID() + " "
    private fun doc(p: SshProfileWire = row, password: String = value) =
        SshDeviceDocument(listOf(p), mapOf(p.id to password))

    @Test fun strictFieldsLimitsNoPasswordInMetadataOrErrors() {
        val encoded = doc().encode()
        val decoded = SshDeviceDocument.decode(encoded)
        assertTrue(decoded.passwords[row.id] == value)
        assertFalse(decoded.toString().contains(value))
        assertThrows(IllegalArgumentException::class.java) { SshProfileCodec.decode(encoded) }
        assertThrows(IllegalArgumentException::class.java) { doc(password = "密".repeat(1366)).encode() }
        assertThrows(IllegalArgumentException::class.java) { doc(password = "").encode() }
        val marker = UUID.randomUUID().toString()
        val source = doc(password = marker).encode()
        val field = "\"passwords\":{"
        listOf(
            source.replace(field, field + "\"unknown\":\"bad\","),
            source.replace(field, field + "\"" + row.id + "\":\"duplicate\","),
            source.replace(field, "\"privateKey\":\"bad\"," + field),
            source.replace("\"$marker\"", "42"),
            source + "bad",
            SshProfileCodec.encode(listOf(row)),
        ).forEach { invalid ->
            val failure = assertThrows(IllegalArgumentException::class.java) { SshDeviceDocument.decode(invalid) }
            assertFalse(failure.toString().contains(marker))
            assertNull(failure.cause)
        }
    }

    @Test fun distinctSnapshotsTargetOnlyTheConfirmedFile() {
        val url = "https://example.invalid/path/rdpsync_ssh_devices.json"
        val target = checkNotNull(SshDavConfirmationTarget.from(url, "fixture"))
        assertEquals(url, target.passwordFileUrl)
        assertEquals("https://example.invalid/path/rdpsync_ssh_profiles.json", target.fileUrl)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setBody(doc().encode()).setHeader("ETag", "W/broken"))
            val dav = SshProfileDav(server.url("/path/").toString(), "test", "fixture")
            val meta = dav.load()
            assertThrows(SshDavReadOnly::class.java) { dav.saveDevices(doc(), meta) }
            val devices = dav.loadDevices()
            assertThrows(SshDavReadOnly::class.java) { dav.save(listOf(row), devices) }
            assertThrows(SshDavReadOnly::class.java) { dav.saveDevices(doc(), devices) }
            assertEquals(2, server.requestCount)
            assertEquals("/path/rdpsync_ssh_profiles.json", server.takeRequest().path)
            assertEquals("/path/rdpsync_ssh_devices.json", server.takeRequest().path)
        }
    }

    @Test fun repeatPasswordUploadRechecksTheExactDeviceFileIncludingPasswordOnlyEdits() {
        for (changed in listOf(false, true)) MockWebServer().use { server ->
            val original = doc().encode()
            val recheck = if (changed) doc(password = "changed-on-peer").encode() else original
            server.enqueue(MockResponse().setBody(original))
            server.enqueue(MockResponse().setBody(recheck))
            server.enqueue(MockResponse().setResponseCode(204))
            val dav = SshProfileDav(server.url("/").toString(), "test", "fixture")
            val snapshot = dav.loadDevices()
            val local = doc(password = "changed-here")
            if (changed) assertThrows(SshDavConflict::class.java) { dav.saveDevices(local, snapshot) }
            else dav.saveDevices(local, snapshot)
            assertEquals(if (changed) 2 else 3, server.requestCount)
            repeat(2) {
                val read = server.takeRequest()
                assertEquals("GET", read.method)
                assertEquals("/rdpsync_ssh_devices.json", read.path)
            }
            if (!changed) {
                val write = server.takeRequest()
                assertEquals("PUT", write.method)
                assertEquals("/rdpsync_ssh_devices.json", write.path)
                assertEquals("*", write.getHeader("If-Match"))
                assertTrue(write.body.readUtf8() == local.encode())
            }
        }
    }

    @Test fun uploadAndMergeNeverIncludeKeyMaterialOrOverwriteLocalKeys() {
        val keyRow = host()
        val missing = host()
        val keyId = UUID.fromString(keyRow.id)
        val otherId = UUID.fromString(missing.id)
        val key = UUID.randomUUID().toString()
        val phrase = UUID.randomUUID().toString()
        val remote = SshDeviceDocument(listOf(row, keyRow, missing),
            mapOf(row.id to "remote", keyRow.id to "ignored", missing.id to "other"))
        val local = SshLocalSyncState().withProfiles(listOf(row, keyRow))
        for (mode in SshSyncMode.entries) MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(remote.encode()).setHeader("ETag", "\"v1\""))
            server.enqueue(MockResponse().setResponseCode(204))
            val dav = SshProfileDav(server.url("/").toString(), "test", "fixture")
            val changes = mutableMapOf<UUID, String>()
            val batch = SshPasswordBatch({ id ->
                when (id) {
                    keyId -> SshAuth.PrivateKey(key.toByteArray(), phrase.toByteArray())
                    otherId -> null
                    else -> SshAuth.Password(value.toByteArray())
                }
            }, { id, auth -> changes[id] = (auth as SshAuth.Password).bytes.decodeToString() }, { error("delete") })
            val result = syncSshPasswords(local, dav, mode, batch) { bytes ->
                val catalog = bytes.decodeToString()
                assertFalse(listOf(key, phrase, value, "passwords").any { it in catalog })
                assertTrue(SshLocalStateCodec.decode(catalog).ancestors.isEmpty())
            }
            assertFalse(keyId in changes)
            assertEquals("GET", server.takeRequest().method)
            if (mode == SshSyncMode.DOWNLOAD) {
                assertEquals(1, server.requestCount)
                assertEquals("remote", changes[UUID.fromString(row.id)])
                assertEquals("other", changes[otherId])
                assertEquals(1, result.skippedKeys)
            } else {
                assertEquals(2, server.requestCount)
                val sent = server.takeRequest()
                assertEquals("\"v1\"", sent.getHeader("If-Match"))
                val payload = sent.body.readUtf8()
                assertFalse(key in payload || phrase in payload)
                val wire = SshDeviceDocument.decode(payload)
                assertTrue(wire.passwords[row.id] == value)
                if (mode == SshSyncMode.MERGE) {
                    assertEquals(mapOf(otherId to "other"), changes)
                    assertEquals("ignored", wire.passwords[keyRow.id])
                } else {
                    assertTrue(changes.isEmpty())
                    assertEquals(setOf(row.id), wire.passwords.keys)
                }
            }
        }
    }

    @Test fun rejectIdReuseMissingFileAndConcurrentWriteBeforePersistingCredentials() {
        val local = SshLocalSyncState().withProfiles(listOf(row)).removeRow(row.id)
        val batch = SshPasswordBatch({ null }, { _, _ -> error("write") }, { error("delete") })
        MockWebServer().use { server ->
            val dav = SshProfileDav(server.url("/").toString(), "test", "fixture")
            server.enqueue(MockResponse().setBody(doc(row.copy(host = "different.invalid")).encode()))
            assertThrows(SshProfileIdentityConflict::class.java) {
                syncSshPasswords(local, dav, SshSyncMode.MERGE, batch) { error("persist") }
            }
            server.enqueue(MockResponse().setResponseCode(404))
            assertThrows(SshPasswordFileMissing::class.java) {
                syncSshPasswords(local, dav, SshSyncMode.DOWNLOAD, batch) { error("persist") }
            }
            server.enqueue(MockResponse().setBody(doc().encode()).setHeader("ETag", "\"stale\""))
            server.enqueue(MockResponse().setResponseCode(412))
            assertThrows(SshDavConflict::class.java) {
                syncSshPasswords(local.withProfiles(listOf(host())), dav, SshSyncMode.MERGE, batch) { error("persist") }
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun localFailureRestoresExistingPasswordAndRemovesNewOne() {
        val old = UUID.fromString(row.id)
        val stored = mutableMapOf(old to value)
        val batch = SshPasswordBatch({ id -> stored[id]?.let { SshAuth.Password(it.toByteArray()) } },
            { id, auth -> stored[id] = (auth as SshAuth.Password).bytes.decodeToString() }, { stored.remove(it) })
        batch.stage(row.id, "changed", true)
        batch.stage(host().id, "new", true)
        assertThrows(IOException::class.java) { batch.commit { throw IOException() } }
        assertTrue(stored.size == 1 && stored[old] == value)
    }
}
