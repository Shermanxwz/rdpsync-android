// SPDX-License-Identifier: GPL-3.0-only
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using _1RM.Service.Ssh;
using Microsoft.VisualStudio.TestTools.UnitTesting;

namespace RdpSync.Tests;

[TestClass]
public sealed class SshTrustCoordinatorTests
{
    private static readonly SshEndpoint Endpoint = SshEndpoint.Parse("localhost", 2222);
    private static readonly string Candidate = SshHostFingerprint.Calculate(new byte[] { 1, 2, 3 });
    private static readonly string Other = SshHostFingerprint.Calculate(new byte[] { 4, 5, 6 });

    [TestMethod]
    public async Task KnownHostDoesNotProbeOrPrompt()
    {
        var pins = new FakePins();
        pins.SaveFirst(Endpoint, Candidate);
        var service = new SshTrustCoordinator(pins, (_, _) => throw new InvalidOperationException("Unexpected probe."));
        var resolved = await service.ResolvePinAsync(Endpoint,
            (_, _) => throw new InvalidOperationException("Unexpected prompt."), CancellationToken.None);
        Assert.AreEqual(Candidate, resolved);
        Assert.AreEqual(1, pins.Saves);
    }
    [TestMethod]
    public async Task FirstConnectionPersistsTheDisplayedFingerprintOnApproval()
    {
        var pins = new FakePins();
        var service = new SshTrustCoordinator(pins, Probe);
        var resolved = await service.ResolvePinAsync(Endpoint, (challenge, _) =>
        {
            Assert.AreEqual(Endpoint, challenge.Endpoint);
            Assert.AreEqual(Candidate, challenge.Fingerprint);
            Assert.IsNull(pins.Read(Endpoint));
            return Task.FromResult<string?>(Candidate);
        }, CancellationToken.None);
        Assert.AreEqual(Candidate, resolved);
        Assert.AreEqual(Candidate, pins.Read(Endpoint));
        Assert.IsNull(pins.Read(SshEndpoint.Parse("localhost", 22)));
    }
    [TestMethod]
    public async Task DeclineOrWrongFingerprintDoesNotSaveOrConstructCredentials()
    {
        foreach (string? response in new[] { null, Other, "yes" })
        {
            var pins = new FakePins();
            var service = new SshTrustCoordinator(pins, Probe);
            var authCreated = false;
            await Assert.ThrowsExceptionAsync<SshHostTrustException>(() => service.ConnectAfterTrustAsync<NativeSshSession>(Endpoint,
                (_, _) => Task.FromResult(response), (_, _) =>
                {
                    authCreated = true;
                    throw new InvalidOperationException("Unexpected auth factory call.");
                }, CancellationToken.None));
            Assert.IsFalse(authCreated);
            Assert.AreEqual(0, pins.Saves);
        }
    }
    [TestMethod]
    public async Task ChangeRequiresOneReviewAndResumesTheOriginalOperationOnce()
    {
        var pins = new FakePins();
        pins.SaveFirst(Endpoint, Candidate);
        var reviewed = 0;
        var calls = 0;
        var service = new SshTrustCoordinator(pins, (_, _) => throw new InvalidOperationException());
        var result = await service.ConnectAfterTrustAsync(Endpoint, (shown, _) =>
        {
            reviewed++;
            Assert.AreEqual(Endpoint, shown.Endpoint);
            Assert.AreEqual(Candidate, shown.PreviousFingerprint);
            Assert.AreEqual(Candidate, pins.Read(Endpoint));
            Assert.AreEqual(Other, shown.Fingerprint);
            return Task.FromResult<string?>(shown.Fingerprint);
        }, (pin, _) =>
        {
            calls++;
            if (pin == Candidate) throw new SshFingerprintRequired(Other, pin);
            Assert.AreEqual(Other, pin);
            return Task.FromResult("connected");
        }, CancellationToken.None);
        Assert.AreEqual("connected", result);
        Assert.AreEqual(1, reviewed);
        Assert.AreEqual(2, calls);
        Assert.AreEqual(Other, pins.Read(Endpoint));
    }

    [TestMethod]
    public async Task DeclineOrConcurrentChangeDoesNotAuthorizeReplacementOrRetry()
    {
        foreach (var concurrent in new[] { false, true })
        {
            var pins = new FakePins();
            pins.SaveFirst(Endpoint, Candidate);
            int calls = 0;
            var service = new SshTrustCoordinator(pins, Probe);
            var third = SshHostFingerprint.Calculate(new byte[] { 7 });
            await Assert.ThrowsExceptionAsync<SshHostTrustException>(() => service.ConnectAfterTrustAsync<int>(Endpoint,
                (shown, _) =>
                {
                    if (concurrent) pins.Replace(Endpoint, Candidate, third);
                    return Task.FromResult(concurrent ? shown.Fingerprint : null);
                }, (pin, _) =>
                {
                    calls++;
                    throw new SshFingerprintRequired(Other, pin);
                }, CancellationToken.None));
            Assert.AreEqual(1, calls);
            Assert.AreEqual(concurrent ? third : Candidate, pins.Read(Endpoint));
        }
    }

    [TestMethod]
    public async Task ChangingAgainDuringRetryCannotCauseAnApprovalLoop()
    {
        var pins = new FakePins();
        pins.SaveFirst(Endpoint, Candidate);
        var service = new SshTrustCoordinator(pins, Probe);
        var prompts = 0;
        await Assert.ThrowsExceptionAsync<SshFingerprintRequired>(() => service.ConnectAfterTrustAsync<int>(Endpoint,
            (shown, _) => { prompts++; return Task.FromResult<string?>(shown.Fingerprint); },
            (pin, _) => throw new SshFingerprintRequired(pin == Candidate ? Other : Candidate, pin),
            CancellationToken.None));
        Assert.AreEqual(1, prompts);
        Assert.AreEqual(Other, pins.Read(Endpoint));
    }

    [TestMethod]
    public async Task CancelBeforeSaveDoesNotPersistEvenCorrectFingerprint()
    {
        using var cts = new CancellationTokenSource();
        var pins = new FakePins();
        var service = new SshTrustCoordinator(pins, Probe);
        await Assert.ThrowsExceptionAsync<OperationCanceledException>(() => service.ResolvePinAsync(Endpoint,
            (_, _) =>
            {
                cts.Cancel();
                return Task.FromResult<string?>(Candidate);
            }, cts.Token));
        Assert.AreEqual(0, pins.Saves);
    }
    [TestMethod]
    public async Task ProbeForAnotherPortCannotBeApproved()
    {
        var pins = new FakePins();
        var service = new SshTrustCoordinator(pins, (_, _) => Probe(SshEndpoint.Parse("localhost", 22), CancellationToken.None));
        await Assert.ThrowsExceptionAsync<SshHostTrustException>(() => service.ResolvePinAsync(Endpoint,
            (_, _) => throw new InvalidOperationException("Unexpected prompt."), CancellationToken.None));
        Assert.AreEqual(0, pins.Saves);
    }
    [TestMethod]
    public void EndpointNormalizationPreservesPortAndDnsSearchBoundary()
    {
        Assert.AreEqual(SshEndpoint.Parse("Example.COM", 22), SshEndpoint.Parse("example.com", 22));
        Assert.AreNotEqual(SshEndpoint.Parse("example.com.", 22), SshEndpoint.Parse("example.com", 22));
        Assert.AreNotEqual(SshEndpoint.Parse("example.com", 2222), SshEndpoint.Parse("example.com", 22));
        Assert.AreEqual(SshEndpoint.Parse("[2001:0db8::1]", 22), SshEndpoint.Parse("2001:db8::1", 22));
        Assert.ThrowsException<ArgumentException>(() => SshEndpoint.Parse("[example.com]", 22));
        Assert.ThrowsException<ArgumentException>(() => SshEndpoint.Parse("host\r\nname", 22));
        Assert.ThrowsException<ArgumentException>(() => SshEndpoint.Parse("127.1", 22));
        Assert.ThrowsException<ArgumentException>(() => SshEndpoint.Parse("host", 0));
    }
    [TestMethod]
    public void DpapiPinsAreEndpointBoundAndExistingPinIsNotOverwritten()
    {
        var root = Path.Combine(Path.GetTempPath(), "rdpsync-pin-fixture-" + Guid.NewGuid().ToString("N"));
        try
        {
            var pins = new SshLocalHostPins(root);
            var alternate = SshEndpoint.Parse("localhost", 2223);
            Assert.IsNull(pins.Read(Endpoint));
            pins.SaveFirst(Endpoint, Candidate);
            pins.SaveFirst(Endpoint, Candidate);
            Assert.ThrowsException<SshHostTrustException>(() => pins.SaveFirst(Endpoint, Other));
            var original = Directory.GetFiles(root, "*.pin").Single();
            Assert.IsFalse(File.ReadAllBytes(original).AsSpan().SequenceEqual(System.Text.Encoding.UTF8.GetBytes(Candidate)));
            Assert.IsNull(pins.Read(alternate));
            pins.SaveFirst(alternate, Other);
            var different = Directory.GetFiles(root, "*.pin").Single(f => f != original);
            File.Copy(original, different, overwrite: true);
            Assert.ThrowsException<SshHostTrustException>(() => pins.Read(alternate));
            Assert.AreEqual(Candidate, pins.Read(Endpoint));
            pins.Replace(Endpoint, Candidate, Other);
            Assert.AreEqual(Other, new SshLocalHostPins(root).Read(Endpoint));
            Assert.ThrowsException<SshHostTrustException>(() => pins.Replace(Endpoint, Candidate, Candidate));
            Assert.AreEqual(Other, pins.Read(Endpoint));
            Assert.AreEqual(0, Directory.GetFiles(root, "*.tmp").Length);
        }
        finally { if (Directory.Exists(root)) Directory.Delete(root, recursive: true); }
    }
    private static Task<SshHostKeyChallenge> Probe(SshEndpoint endpoint, CancellationToken ct) =>
        Task.FromResult(new SshHostKeyChallenge(endpoint, "ssh-ed25519", Candidate));
    private sealed class FakePins : IReplaceableSshHostPins
    {
        private readonly Dictionary<SshEndpoint, string> _pins = new();
        public void Replace(SshEndpoint endpoint, string expected, string replacement)
        {
            if (Read(endpoint) != expected) throw new SshHostTrustException("Stale review.");
            _pins[endpoint] = replacement;
            Saves++;
        }
        internal int Saves { get; private set; }
        public string? Read(SshEndpoint endpoint) => _pins.TryGetValue(endpoint, out var value) ? value : null;
        public void SaveFirst(SshEndpoint endpoint, string fingerprint) { _pins.Add(endpoint, fingerprint); Saves++; }
    }
}
