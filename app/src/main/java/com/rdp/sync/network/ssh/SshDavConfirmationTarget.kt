// SPDX-License-Identifier: MIT
package com.rdp.sync.network.ssh

/** Non-secret endpoint/account snapshot shown and confirmed before manual SSH sync. */
internal data class SshDavConfirmationTarget private constructor(
    val fileUrl: String, val username: String, val passwordFileUrl: String,
) {
    companion object {
        fun from(baseUrl: String, username: String): SshDavConfirmationTarget? {
            if (baseUrl.isBlank() || username.isBlank() || username.any { it == ':' || it.isISOControl() }) return null
            return try {
                val canonical = sshDavDocumentUrl(baseUrl)
                // Existing RDP transport permits loopback HTTP for controlled fixtures.
                // Production SSH sync confirmation never authorizes an HTTP destination.
                if (!canonical.isHttps) null else SshDavConfirmationTarget(
                    canonical.toString(), username, sshDavDocumentUrl(baseUrl, withPasswords = true).toString(),
                )
            } catch (_: Exception) { null }
        }
    }
}

internal class SshDavSettingsChanged : IllegalStateException("WebDAV settings must be reviewed again")
