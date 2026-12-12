// SPDX-License-Identifier: MIT
package com.rdp.sync.network.ssh

import java.io.IOException
import java.util.UUID

internal class SshPasswordFileMissing : IOException("No SSH password file exists yet")
internal class SshKeyAlreadySaved : IOException("This host already uses a local private key")

/** One operation under the local credential lock. Never project a private key or its passphrase as a password. */
internal class SshPasswordBatch(
    private val load: (UUID) -> SshAuth?,
    private val save: (UUID, SshAuth) -> Unit,
    private val forget: (UUID) -> Unit,
) {
    private val originals = mutableMapOf<String, String?>()
    private val keys = mutableSetOf<String>()
    private val pending = mutableMapOf<String, String>()
    val changed get() = pending.size
    var skippedKeys = 0
        private set

    private fun inspect(id: String): String? {
        if (id in originals) return originals[id]
        val value = when (val auth = load(UUID.fromString(id))) {
            is SshAuth.Password -> try {
                auth.bytes.decodeToString(throwOnInvalidSequence = true)
            } finally { auth.bytes.fill(0) }
            is SshAuth.PrivateKey -> {
                auth.encoded.fill(0)
                auth.passphrase?.fill(0)
                keys.add(id)
                null
            }
            null -> null
        }
        originals[id] = value
        return value
    }

    fun readPasswords(rows: List<SshProfileWire>): Map<String, String> = buildMap {
        rows.forEach { row -> inspect(row.id)?.let { put(row.id, it) } }
    }

    fun stage(id: String, password: String, replacePassword: Boolean) {
        val previous = inspect(id)
        if (id in keys) { skippedKeys++; return }
        if (previous == password || (!replacePassword && previous != null)) return
        require(password.encodeToByteArray(throwOnInvalidSequence = true).size in 1..4096)
        pending[id] = password
    }

    private fun write(id: String, value: String?) {
        val uuid = UUID.fromString(id)
        if (value == null) return forget(uuid)
        val bytes = value.toByteArray()
        try { save(uuid, SshAuth.Password(bytes)) } finally { bytes.fill(0) }
    }

    fun commit(persistMetadata: () -> Unit) {
        val written = mutableListOf<String>()
        try {
            pending.forEach { (id, value) ->
                write(id, value)
                written.add(id)
            }
            persistMetadata()
        } catch (failure: Exception) {
            var failed = false
            written.asReversed().forEach { id ->
                try { write(id, originals[id]) } catch (_: Exception) { failed = true }
            }
            if (failed) throw SshCredentialUnavailable()
            throw failure
        }
    }
}

internal fun syncSshPasswords(
    current: SshLocalSyncState,
    dav: SshProfileDav,
    mode: SshPasswordSyncMode,
    batch: SshPasswordBatch,
    persist: (ByteArray) -> Unit,
): SshManualSyncResult {
    val snapshot = dav.loadDevices()
    if (snapshot.missing && mode == SshPasswordSyncMode.DOWNLOAD) throw SshPasswordFileMissing()
    // Detect redirected IDs, including previously deleted rows, before loading credentials or writing anything.
    val bound = current.withProfiles(current.profiles).withProfiles(snapshot.profiles)
    val remote = SshDeviceDocument(snapshot.profiles, snapshot.passwords)
    val local = if (mode == SshPasswordSyncMode.DOWNLOAD) emptyMap() else batch.readPasswords(current.profiles)
    val combined = SshDeviceDocument(current.profiles, local).combine(remote, mode)
    // The metadata-only file keeps its own independent ancestor.
    val encoded = SshLocalStateCodec.encode(bound.withProfiles(combined.profiles))
    if (mode != SshPasswordSyncMode.UPLOAD) {
        remote.passwords.forEach { (id, password) ->
            batch.stage(id, password, replacePassword = mode == SshPasswordSyncMode.DOWNLOAD)
        }
    }
    val push = mode != SshPasswordSyncMode.DOWNLOAD &&
        (combined.encode() != remote.encode() || snapshot.missing && combined.profiles.isNotEmpty())
    if (push) {
        try { dav.saveDevices(combined, snapshot) }
        catch (_: SshDavFailure) { throw SshManualSyncWriteUncertain() }
    }
    try { batch.commit { persist(encoded) } }
    catch (failure: Exception) {
        if (push) throw SshManualSyncWriteUncertain()
        throw failure
    }
    return SshManualSyncResult(combined.profiles, push, combined.passwords.size, batch.changed, batch.skippedKeys)
}
