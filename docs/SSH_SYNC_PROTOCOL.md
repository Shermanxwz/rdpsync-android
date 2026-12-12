# SSH profile and password sync

The two clients share a directory with older RDP clients. RDP uses `rdpsync_profiles.json` or the legacy `rdpsync_devices.json`. SSH uses `rdpsync_ssh_profiles.json` by default and `rdpsync_ssh_devices.json` for explicit password transfers. A client that only understands RDP can keep updating RDP data without replacing SSH records.

## Metadata document

UTF-8 JSON, schema 1, at most 1 MiB and 500 profiles. The top-level keys must be exactly `schema`, `format` and `profiles`. The format is `rdpsync-ssh-profiles`. Each profile must contain exactly these keys.

| Fields | Meaning |
| --- | --- |
| `id` | Stable lowercase UUID generated on the client |
| `name`, `host`, `port`, `username` | Display name and login endpoint |
| `group`, `tags`, `icon`, `color` | Presentation metadata, up to 32 tags |
| `sortOrder` | Integer order with the ID as a deterministic tie-breaker |

[Android codec](../app/src/main/java/com/rdp/sync/network/ssh/SshProfileWire.kt) and [Windows codec](../windows/Ui/Service/Sync/SshProfileWire.cs) enforce field types and bounds. Keep secrets out of every text field. Authentication material, private-key references, host trust and file-sharing grants have no wire fields.

## Metadata-only sync

1. Confirm the displayed file URL and account. Android reconciles its local list with the confirmed account. Windows has a local-only catalog and separate account catalogs. Copy a local record into the intended catalog before syncing.
2. Fetch the file without following redirects. Identify the last accepted common snapshot by destination and account. A password rotation does not create a new identity.
3. Reconcile against the common snapshot. Reject conflicting changes, a missing previously observed document or reuse of a UUID for a different endpoint. To change a bound host, port or user, create a new profile.
4. Create with `If-None-Match: *` or update with `If-Match` and the strong ETag from that exact read. A conflict or an unavailable validator prevents a blind overwrite. If a write may have completed without a local commit, check the server and explicitly reconcile again.
5. Verify SSH host trust independently on each device. Unknown or changed keys require a user decision before authentication. Native terminals and directory listings use local credentials.

## Optional password sync in 1.5.1

The [Android](../app/src/main/java/com/rdp/sync/network/ssh/SshDeviceDocument.kt) and [Windows](../windows/Ui/Service/Sync/SshDeviceDocument.cs) codecs use a separate UTF-8 JSON document of up to 4 MiB. The fields are `schema` (integer 1), `format` (`rdpsync-ssh-devices`), `profiles` (the same array and limits as above), and `passwords` (a map from profile ID to **plaintext** login password). Each password must have a matching ID and contain 1 to 4096 UTF-8 bytes. Whitespace is significant. Omit the entry when a profile has no saved password. Private keys, their passphrases, key paths, host trust and WebDAV credentials have no fields.

Confirm the exact file, account and operation. Both clients validate immutable ID bindings and use the conditional write rules above. Each file has independent ETags. The metadata sync ancestor contains no passwords.

| Operation | Behavior |
| --- | --- |
| Merge | Combine the lists by UUID. Prefer local metadata and saved passwords, filling gaps from the other copy. |
| Upload | Replace the remote document with the selected catalog, including removal of remote-only entries. |
| Download | Update matching profiles and passwords and add new ones. Keep local-only hosts and credentials when no password is supplied. Never replace a local private key. |

A local deletion or a metadata-only sync leaves the password file untouched. To remove a remote password, clear it locally and explicitly upload the intended catalog. Merging while another copy still holds that password can restore it. Rotate any exposed credentials and check server version history and backups separately.

The Windows editor and downloads use current-user DPAPI even before a first connection. The pending record is bound to the catalog, profile ID, endpoint and username. After host verification and successful authentication the local record is bound to the verified host key. Android stores downloaded passwords with the existing Android Keystore credential store. Both clients require independent host verification before authenticating.

## Verification

[CrossClientLoopbackTest](../app/src/test/java/com/rdp/sync/network/ssh/CrossClientLoopbackTest.kt) uses production protocol sources in both runtimes. A disposable WebDAV peer accepts a Kotlin write, a .NET update and a Kotlin read. The .NET client authenticates with the downloaded password. Kotlin authenticates with the replacement from .NET. Tests also exercise stale writes, endpoint trust, terminal I/O, resize and read-only SFTP. The Windows desktop and Android instrumentation workflows separately exercise the installed client stacks. See [verification](VERIFICATION.md) for scope.
