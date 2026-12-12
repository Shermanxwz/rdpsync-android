// SPDX-License-Identifier: MIT
package com.rdp.sync.network.ssh

import com.rdp.sync.network.WebDavSyncService
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

class SshDavConflict : IOException("The SSH profiles changed in WebDAV; reload before saving.")
class SshDavReadOnly : IOException("The WebDAV server did not provide a strong ETag; profiles cannot be overwritten safely.")
class SshDavFailure internal constructor() : IOException("SSH profile sync failed")

class SshDavSnapshot internal constructor(
    val profiles: List<SshProfileWire>,
    internal val scope: Any,
    internal val missing: Boolean,
    internal val strongTag: String?,
    internal val passwords: Map<String, String> = emptyMap(),
) {
    val canUpdate get() = missing || strongTag != null
}

/** Shared by the network request and user confirmation so a confirmed URL cannot drift. */
internal fun sshDavDocumentUrl(baseUrl: String, withPasswords: Boolean = false): HttpUrl {
    val trimmed = baseUrl.trim().trimEnd('/')
    val fileName = trimmed.substringAfterLast('/')
    val folder = when (fileName) {
        SshProfileCodec.FILE_NAME, SshDeviceDocument.FILE_NAME -> trimmed.dropLast(fileName.length)
        else -> trimmed
    }
    val target = if (withPasswords) SshDeviceDocument.FILE_NAME else SshProfileCodec.FILE_NAME
    return (WebDavSyncService.normalizeCollectionUrl(folder) + target).toHttpUrl()
}

/** The two SSH files have independent URLs and conditional write tokens. Call off the main thread. */
class SshProfileDav(baseUrl: String, davUsername: String, davPassword: String) {
    private val scope = Any()
    private val target = sshDavDocumentUrl(baseUrl)
    private val deviceScope = Any()
    private val deviceTarget = sshDavDocumentUrl(baseUrl, withPasswords = true)
    internal val ancestorScope = sshDavAncestorScope(target.toString(), davUsername)
    private val authorization: String

    init {
        require(davUsername.isNotBlank() && ':' !in davUsername && davPassword.isNotEmpty())
        authorization = Credentials.basic(davUsername, davPassword, Charsets.UTF_8)
    }

    fun load(): SshDavSnapshot = download(false)
    internal fun loadDevices(): SshDavSnapshot = download(true)

    private fun download(devices: Boolean): SshDavSnapshot = safe {
        val owner = if (devices) deviceScope else scope
        val limit = if (devices) SshDeviceDocument.MAX_BYTES else MaxSize
        client.newCall(request(devices).get().build()).execute().use { res ->
            if (res.code == 404) return@use SshDavSnapshot(emptyList(), owner, true, null)
            if (res.code != 200) throw SshDavFailure()
            if (res.header("Content-Encoding") != null || res.header("Content-Range") != null) throw SshDavFailure()
            val body = res.body ?: throw SshDavFailure()
            if (body.contentLength() > limit) throw SshDavFailure()
            val buffer = Buffer()
            while (buffer.size <= limit) {
                val count = body.source().read(buffer, limit + 1 - buffer.size)
                if (count < 0) break
            }
            if (buffer.size > limit) throw SshDavFailure()
            val bytes = buffer.readByteArray()
            val payload = try { bytes.decodeToString(throwOnInvalidSequence = true) } finally { bytes.fill(0) }
            val tag = res.headers.values("ETag").singleOrNull()?.takeIf(::isStrong)
            if (devices) {
                val document = SshDeviceDocument.decode(payload)
                SshDavSnapshot(document.profiles, owner, false, tag, document.passwords)
            } else SshDavSnapshot(SshProfileCodec.decode(payload), owner, false, tag)
        }
    }

    fun save(profiles: List<SshProfileWire>, from: SshDavSnapshot) =
        upload(from, false) { SshProfileCodec.encode(profiles) }

    internal fun saveDevices(document: SshDeviceDocument, from: SshDavSnapshot) =
        upload(from, true) { document.encode() }

    private fun upload(from: SshDavSnapshot, devices: Boolean, encode: () -> String) = safe {
        val owner = if (devices) deviceScope else scope
        if (from.scope !== owner || !from.canUpdate) throw SshDavReadOnly()
        val req = request(devices).put(encode().toRequestBody(media))
        if (from.missing) req.header("If-None-Match", "*")
        else req.header("If-Match", from.strongTag ?: throw SshDavReadOnly())
        client.newCall(req.build()).execute().use { response ->
            when (response.code) {
                200, 201, 204 -> Unit
                409, 412, 428 -> throw SshDavConflict()
                else -> throw SshDavFailure()
            }
        }
    }

    private fun request(devices: Boolean) = Request.Builder().url(if (devices) deviceTarget else target).header("Authorization", authorization)
        .header("Accept-Encoding", "identity")
        .header("Cache-Control", "no-cache, no-store")

    private inline fun <T> safe(block: () -> T): T = try { block() }
    catch (e: SshDavConflict) { throw e }
    catch (e: SshDavReadOnly) { throw e }
    catch (_: Exception) { throw SshDavFailure() }

    private companion object {
        const val MaxSize = 1_048_576L
        val media = "application/json; charset=utf-8".toMediaType()
        val etag = Regex("\"[!#-~]{0,128}\"")
        fun isStrong(tag: String) = etag.matches(tag)
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .build()
    }
}
