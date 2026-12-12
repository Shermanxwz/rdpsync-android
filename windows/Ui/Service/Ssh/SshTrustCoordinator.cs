// SPDX-License-Identifier: GPL-3.0-only
using System;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;
using Renci.SshNet;
using Renci.SshNet.Common;
namespace _1RM.Service.Ssh;
internal sealed record SshHostKeyChallenge(SshEndpoint Endpoint, string Algorithm, string Fingerprint,
    string? PreviousFingerprint = null);
internal sealed class SshTrustCoordinator
{
    private readonly ISshHostPins _pins;
    private readonly Func<SshEndpoint, CancellationToken, Task<SshHostKeyChallenge>> _probe;
    internal SshTrustCoordinator(ISshHostPins pins) : this(pins, ProbeAsync) { }
    internal SshTrustCoordinator(ISshHostPins pins,
        Func<SshEndpoint, CancellationToken, Task<SshHostKeyChallenge>> probe) => (_pins, _probe) = (pins, probe);

    /// <summary>The dialog returns exactly the fingerprint the user accepted, or null on cancel.</summary>
    internal async Task<string> ResolvePinAsync(SshEndpoint endpoint,
        Func<SshHostKeyChallenge, CancellationToken, Task<string?>> review, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var pin = _pins.Read(endpoint);
        if (pin is not null)
        {
            if (!IsFingerprint(pin)) throw new SshHostTrustException("The SSH host pin is invalid.");
            return pin;
        }
        var challenge = await _probe(endpoint, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (challenge.Endpoint != endpoint || !IsFingerprint(challenge.Fingerprint))
            throw new SshHostTrustException("The SSH host presented an invalid key.");
        var verified = await review(challenge, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (!SameFingerprint(verified?.Trim(), challenge.Fingerprint))
            throw new SshHostTrustException("SSH host key was not verified. No authentication was attempted.");
        _pins.SaveFirst(endpoint, challenge.Fingerprint);
        return challenge.Fingerprint;
    }
    private static bool IsFingerprint(string? value)
    {
        Span<byte> hash = stackalloc byte[32];
        return SshHostFingerprint.TryDecode(value, hash);
    }
    private static bool SameFingerprint(string? left, string? right)
    {
        Span<byte> l = stackalloc byte[32];
        Span<byte> r = stackalloc byte[32];
        return SshHostFingerprint.TryDecode(left, l) && SshHostFingerprint.TryDecode(right, r)
            && CryptographicOperations.FixedTimeEquals(l, r);
    }
    // Separate credential-free probe; its sole security callback always refuses the received key.
    private static async Task<SshHostKeyChallenge> ProbeAsync(SshEndpoint endpoint, CancellationToken ct)
    {
        const string unused = "rdpsync-hostkey-probe";
        var info = new ConnectionInfo(endpoint.Host, endpoint.Port, unused,
            new PasswordAuthenticationMethod(unused, string.Empty)) { Timeout = TimeSpan.FromSeconds(12) };
        using var client = new SshClient(info);
        SshHostKeyChallenge? captured = null;
        client.HostKeyReceived += (_, e) =>
        {
            e.CanTrust = false;
            if (e.HostKey.Length is > 0 and <= 16 * 1024)
                Interlocked.CompareExchange(ref captured, new SshHostKeyChallenge(endpoint, SafeAlgorithm(e.HostKeyName),
                    SshHostFingerprint.Calculate(e.HostKey)), null);
        };
        try { await client.ConnectAsync(ct).ConfigureAwait(false); }
        catch (SshConnectionException) when (captured is not null)
        {
            ct.ThrowIfCancellationRequested();
            return captured!;
        }
        throw new SshHostTrustException("Unable to obtain an SSH host key without authenticating.");
    }
    /// <summary>Run the selected native transport only after a valid local pin is available.</summary>
    internal async Task<T> ConnectAfterTrustAsync<T>(SshEndpoint endpoint,
        Func<SshHostKeyChallenge, CancellationToken, Task<string?>> review,
        Func<string, CancellationToken, Task<T>> openPinnedTransport, CancellationToken ct)
    {
        var pin = await ResolvePinAsync(endpoint, review, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        try { return await openPinnedTransport(pin, ct).ConfigureAwait(false); }
        catch (SshFingerprintRequired changed) when (_pins is IReplaceableSshHostPins writable &&
            SameFingerprint(changed.PreviouslyExpected, pin) && IsFingerprint(changed.Presented) &&
            !SameFingerprint(changed.Presented, pin))
        {
            ct.ThrowIfCancellationRequested();
            var next = new SshHostKeyChallenge(endpoint, "SSH", changed.Presented, pin);
            var accepted = await review(next, ct).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();
            if (!SameFingerprint(accepted, next.Fingerprint))
                throw new SshHostTrustException("SSH host key change declined.");
            writable.Replace(endpoint, pin, next.Fingerprint);
            ct.ThrowIfCancellationRequested();
            // The retry must negotiate this exact key. A second change ends the request.
            return await openPinnedTransport(next.Fingerprint, ct).ConfigureAwait(false);
        }
    }
    private static string SafeAlgorithm(string value)
    {
        if (value.Length is < 1 or > 64) return "SSH";
        foreach (var c in value) if (c is < '!' or > '~') return "SSH";
        return value;
    }
}
