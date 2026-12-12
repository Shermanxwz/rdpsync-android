// SPDX-License-Identifier: MIT
package com.rdp.sync.network.ssh

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject

internal enum class SshPasswordSyncMode { MERGE, UPLOAD, DOWNLOAD }

/** Separate, opt-in wire document. Never a data class, local catalog or sync ancestor. */
internal class SshDeviceDocument(
    val profiles: List<SshProfileWire>,
    val passwords: Map<String, String>,
) {
    private fun checkPasswords() {
        val ids = profiles.mapTo(hashSetOf()) { it.id }
        passwords.forEach { (id, value) ->
            require(id in ids && value.encodeToByteArray(throwOnInvalidSequence = true).size in 1..4096)
        }
    }

    fun encode(): String {
        val root = JSONObject(SshProfileCodec.encode(profiles))
        checkPasswords()
        val values = JSONObject()
        profiles.forEach { row -> passwords[row.id]?.let { values.put(row.id, it) } }
        return root.put("format", FORMAT).put("passwords", values).toString()
            .also { require(it.toByteArray().size <= MAX_BYTES) }
    }

    // The caller validates UUID history before combining lists. Missing passwords never erase local ones.
    fun combine(remote: SshDeviceDocument, mode: SshPasswordSyncMode): SshDeviceDocument {
        if (mode == SshPasswordSyncMode.UPLOAD) return this
        val preferred = if (mode == SshPasswordSyncMode.DOWNLOAD) remote else this
        val other = if (mode == SshPasswordSyncMode.DOWNLOAD) this else remote
        val rows = (preferred.profiles + other.profiles).distinctBy { it.id }
            .sortedWith(compareBy({ it.sortOrder }, { it.id }))
        return SshDeviceDocument(rows, other.passwords + preferred.passwords)
    }

    companion object {
        const val FILE_NAME = "rdpsync_ssh_devices.json"
        const val MAX_BYTES = 4_194_304L
        private const val FORMAT = "rdpsync-ssh-devices"

        fun decode(payload: String): SshDeviceDocument = try {
            require(payload.toByteArray().size <= MAX_BYTES)
            // Android's JSONObject silently accepts duplicate keys. Reject ambiguous documents first.
            JsonReader(payload.reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                checkKeys(reader, 0)
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            val root = JSONObject(payload)
            require(root.get("format") == FORMAT)
            val values = root.remove("passwords") as JSONObject
            require(values.length() <= 500)
            val rows = SshProfileCodec.decode(root.put("format", SshProfileCodec.PROTOCOL).toString())
            val passwords = values.keys().asSequence().associateWith { values.get(it) as String }
            SshDeviceDocument(rows, passwords).also { it.checkPasswords() }
        } catch (_: Exception) {
            // Never relay parser details that may quote a password.
            throw IllegalArgumentException("Invalid SSH password document")
        }

        private fun checkKeys(reader: JsonReader, depth: Int) {
            require(depth <= 8)
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val seen = hashSetOf<String>()
                    while (reader.hasNext()) {
                        require(seen.add(reader.nextName()) && seen.size <= 500)
                        checkKeys(reader, depth + 1)
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) checkKeys(reader, depth + 1)
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
    }
}
