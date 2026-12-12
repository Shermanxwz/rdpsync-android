// SPDX-License-Identifier: GPL-3.0-only
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using _1RM.Service.Sync;

namespace _1RM.Service.Ssh;

internal sealed class SshKeyAlreadySaved : InvalidOperationException { }

internal sealed partial class SshProfileSyncCoordinator
{
    internal string? PasswordDestination => _dav?.PasswordDestination;

    private SshPasswordBatch Credentials() => new(_directory, _scope, new SshLocalHostPins());

    // A local connection card has its own stable ID. Never key credentials by hostname alone.
    internal static string CardProfileId(string cardId, SshEndpoint endpoint, string username)
    {
        var binding = string.Join("\0", "RdpSync SSH card v1", cardId, endpoint.Label, username);
        var hash = System.Security.Cryptography.SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(binding));
        return new Guid(hash.AsSpan(0, 16)).ToString("D");
    }

    internal void RememberCardPassword(SshProfileWire row, string password, string verifiedPin)
    {
        if (_dav != null) throw new InvalidOperationException();
        using var lease = Lock();
        var before = Read();
        var history = Extend(before.History, new[] { row });
        var local = Canonical(before.Local.Append(row).DistinctBy(p => p.Id).ToArray());
        var prepared = Encode(before with { Local = local, History = history });
        var batch = Credentials();
        batch.Stage(row, password, replacePassword: true, verifiedPin: verifiedPin);
        if (batch.SkippedKeys != 0) throw new SshKeyAlreadySaved();
        batch.Commit(() => PersistBytes(prepared));
    }

    // Explicitly copy to the account's local store. No networking or replacement of keys.
    internal (int Added, int Passwords) ImportLocal(IReadOnlyList<SshProfileWire> expected,
        IReadOnlyList<SshProfileWire> confirmed, bool includePasswords)
    {
        if (_dav == null) throw WebDavSyncException.ConfigurationRequired();
        var source = LocalOnly(_directory);
        using var sourceLease = source.Lock();
        using var lease = Lock();
        var rows = source.Read().Local;
        var before = Read();
        if (SshProfileCodec.Encode(confirmed) != SshProfileCodec.Encode(rows) ||
            SshProfileCodec.Encode(expected) != SshProfileCodec.Encode(before.Local))
            throw new SshProfileMergeConflict(1);

        var history = Extend(before.History, rows);
        var local = Canonical(before.Local.Concat(rows).DistinctBy(row => row.Id).ToArray());
        var prepared = Encode(before with { Local = local, History = history });
        var batch = Credentials();
        if (includePasswords)
        {
            var passwords = source.Credentials().ReadPasswords(rows);
            foreach (var row in local)
                if (passwords.TryGetValue(row.Id, out var password)) batch.Stage(row, password, replacePassword: true);
        }
        batch.Commit(() => PersistBytes(prepared));
        return (local.Count - before.Local.Count, batch.Changed);
    }

    internal async Task<(int Hosts, int Passwords, int Changed, int SkippedKeys)> SyncPasswordsAsync(
        SshPasswordSyncMode mode, IReadOnlyList<SshProfileWire> expected, CancellationToken ct = default)
    {
        ct.ThrowIfCancellationRequested();
        if (_dav == null) throw WebDavSyncException.ConfigurationRequired();
        if (!Enum.IsDefined(mode)) throw new ArgumentOutOfRangeException(nameof(mode));
        using var lease = Lock();
        var before = Read();
        if (SshProfileCodec.Encode(expected) != SshProfileCodec.Encode(before.Local))
            throw new SshProfileMergeConflict(1);

        var snapshot = await _dav.DownloadDevicesAsync(ct).ConfigureAwait(false);
        if (snapshot.Exists == false && mode == SshPasswordSyncMode.Download)
            throw new WebDavSyncException("WebDAV 上还没有 SSH 含密码文件，请先从已有密码的设备上传。");
        var history = Extend(before.History, snapshot.Profiles);
        var remote = new SshDeviceDocument(snapshot.Profiles, snapshot.Passwords);
        var batch = Credentials();
        var passwords = mode == SshPasswordSyncMode.Download
            ? new Dictionary<string, string>() : batch.ReadPasswords(before.Local);
        var combined = new SshDeviceDocument(before.Local, passwords).Combine(remote, mode);
        // Do not mix password-mode state into the metadata file's three-way merge base.
        var prepared = Encode(before with { Local = Canonical(combined.Profiles), History = history });
        if (mode != SshPasswordSyncMode.Upload)
        {
            foreach (var row in combined.Profiles)
                if (remote.Passwords.TryGetValue(row.Id, out var password))
                    batch.Stage(row, password, replacePassword: mode == SshPasswordSyncMode.Download);
        }
        var upload = mode != SshPasswordSyncMode.Download &&
            (combined.Encode() != remote.Encode() || !snapshot.Exists && combined.Profiles.Count > 0);
        if (upload && !snapshot.CanUpdate)
            throw new WebDavSyncException("WebDAV 未提供强 ETag，未覆盖 SSH 含密码文件。");
        ct.ThrowIfCancellationRequested();
        if (upload)
        {
            try { await _dav.UploadDevicesAsync(snapshot, combined, ct).ConfigureAwait(false); }
            catch (WebDavSyncException e) when (e.StatusCode is 409 or 412 or 428) { throw; }
            catch (Exception e) when (e is IOException or System.Net.Http.HttpRequestException
                                        or WebDavSyncException or OperationCanceledException)
            { throw new SshProfileSyncWriteUncertain(); }
        }
        try { batch.Commit(() => PersistBytes(prepared)); }
        catch (Exception) when (upload) { throw new SshProfileSyncWriteUncertain(); }
        return (combined.Profiles.Count, combined.Passwords.Count, batch.Changed, batch.SkippedKeys);
    }
}
