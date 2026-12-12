// SPDX-License-Identifier: GPL-3.0-only
using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using Newtonsoft.Json;
using Newtonsoft.Json.Linq;

namespace _1RM.Service.Sync;

internal enum SshPasswordSyncMode { Merge, Upload, Download }

// Only used for an explicit password transfer. Never put this object in a catalog, log or merge ancestor.
internal sealed class SshDeviceDocument(IReadOnlyList<SshProfileWire> profiles,
    IReadOnlyDictionary<string, string> passwords)
{
    internal const string FileName = "rdpsync_ssh_devices.json";
    internal const int MaxBytes = 4 * 1024 * 1024;
    private const string Format = "rdpsync-ssh-devices";
    private static readonly Encoding Utf8 = new UTF8Encoding(false, true);

    internal IReadOnlyList<SshProfileWire> Profiles { get; } = profiles;
    internal IReadOnlyDictionary<string, string> Passwords { get; } = passwords;

    private static FormatException Bad() => new("Invalid SSH password document.");

    private void CheckPasswords()
    {
        var ids = Profiles.Select(p => p.Id).ToHashSet(StringComparer.Ordinal);
        foreach (var pair in Passwords)
            if (!ids.Contains(pair.Key) || string.IsNullOrEmpty(pair.Value) || Utf8.GetByteCount(pair.Value) > 4096)
                throw Bad();
    }

    internal string Encode()
    {
        var root = SshProfileCodec.ParseObject(SshProfileCodec.Encode(Profiles));
        CheckPasswords();
        root["format"] = Format;
        var values = new JObject();
        foreach (var row in Profiles)
            if (Passwords.TryGetValue(row.Id, out var password)) values[row.Id] = password;
        root["passwords"] = values;
        var payload = root.ToString(Formatting.None);
        return Utf8.GetByteCount(payload) <= MaxBytes ? payload : throw Bad();
    }

    internal static SshDeviceDocument Decode(string payload)
    {
        try
        {
            if (Utf8.GetByteCount(payload) > MaxBytes) throw Bad();
            var root = SshProfileCodec.ParseObject(payload);
            if (root["format"]?.Type != JTokenType.String || (string?)root["format"] != Format ||
                root["passwords"] is not JObject values || values.Count > 500) throw Bad();
            root.Remove("passwords");
            root["format"] = SshProfileCodec.Protocol;
            var rows = SshProfileCodec.Decode(root.ToString(Formatting.None));
            var secrets = values.Properties().ToDictionary(p => p.Name,
                p => p.Value.Type == JTokenType.String ? (string)p.Value! : throw Bad(), StringComparer.Ordinal);
            var document = new SshDeviceDocument(rows, secrets);
            document.CheckPasswords();
            return document;
        }
        catch (Exception e) when (e is JsonException or FormatException or ArgumentException or InvalidCastException)
        {
            // The parser's exception may quote a password.
            throw Bad();
        }
    }

    // The coordinator checks immutable UUID bindings (including deleted rows) before combining lists.
    // Download retains local-only hosts. A missing password never deletes a local credential.
    internal SshDeviceDocument Combine(SshDeviceDocument remote, SshPasswordSyncMode mode)
    {
        if (mode == SshPasswordSyncMode.Upload) return this;
        var preferred = mode == SshPasswordSyncMode.Download ? remote : this;
        var other = mode == SshPasswordSyncMode.Download ? this : remote;
        var rows = preferred.Profiles.Concat(other.Profiles).DistinctBy(p => p.Id)
            .OrderBy(p => p.SortOrder).ThenBy(p => p.Id, StringComparer.Ordinal).ToArray();
        var secrets = new Dictionary<string, string>(other.Passwords, StringComparer.Ordinal);
        foreach (var password in preferred.Passwords) secrets[password.Key] = password.Value;
        return new SshDeviceDocument(rows, secrets);
    }
}
