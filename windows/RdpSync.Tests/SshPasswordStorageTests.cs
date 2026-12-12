// SPDX-License-Identifier: GPL-3.0-only
using System;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using _1RM.Service.Ssh;
using _1RM.Service.Sync;
using Microsoft.VisualStudio.TestTools.UnitTesting;
using static RdpSync.Tests.SshPasswordSyncTests;

namespace RdpSync.Tests;

[TestClass]
public sealed class SshPasswordStorageTests
{
    [TestMethod]
    public async Task SaveBeforeLoginCopyUploadAndReopenOnAnotherDevice()
    {
        var first = Directory.CreateTempSubdirectory();
        var second = Directory.CreateTempSubdirectory();
        using var server = new SshPasswordDavFixture();
        using var client = new HttpClient(server);
        try
        {
            var row = Row();
            var secret = " 密码 🔑 " + Guid.NewGuid() + " ";
            var local = SshProfileSyncCoordinator.LocalOnly(first.FullName);
            local.ReplaceLocalMetadata(new[] { row }, passwordId: row.Id, newPassword: secret);
            var cloud = SshPasswordDavFixture.Open(first, client);
            var localRows = local.ReadLocalMetadata();
            Assert.AreEqual((1, 0), cloud.ImportLocal(cloud.ReadLocalMetadata(), localRows, false));
            Assert.AreEqual((0, 1), cloud.ImportLocal(cloud.ReadLocalMetadata(), localRows, true));
            Assert.AreEqual(0, server.Writes);
            var pushed = await cloud.SyncPasswordsAsync(SshPasswordSyncMode.Upload, cloud.ReadLocalMetadata());
            Assert.AreEqual(1, pushed.Passwords);
            Assert.IsTrue(SshDeviceDocument.Decode(server.Data!).Passwords[row.Id] == secret);

            var receiver = SshPasswordDavFixture.Open(second, client);
            var received = await receiver.SyncPasswordsAsync(SshPasswordSyncMode.Download, receiver.ReadLocalMetadata());
            Assert.AreEqual(1, received.Changed);
            Assert.AreEqual(1, server.Writes);
            foreach (var dir in new[] { first, second })
                foreach (var file in dir.GetFiles())
                    Assert.IsFalse(Encoding.UTF8.GetString(File.ReadAllBytes(file.FullName)).Contains(secret));

            var reopened = SshPasswordDavFixture.Open(second, client);
            var stored = new SshDeviceCredentials(second.FullName, reopened.Scope, reopened.ReadLocalMetadata().Single());
            Assert.ThrowsException<SshHostTrustException>(() => stored.Load("unverified"));
            var pin = SshHostFingerprint.Calculate(new byte[] { 10, 15 });
            var wrong = SshHostFingerprint.Calculate(new byte[] { 11 });
            using var pending = stored.Load(pin);
            Assert.IsTrue(pending.Password == secret);
            await Assert.ThrowsExceptionAsync<IOException>(() => pending.AuthenticateAsync<int>(pin,
                () => Task.FromException<int>(new IOException()), CancellationToken.None));
            using (var retry = stored.ReadForTransfer(stored.Capture()!, null)) Assert.IsTrue(retry.Password == secret);
            await pending.AuthenticateAsync(pin, () => Task.FromResult(true), CancellationToken.None);
            using var saved = stored.Load(pin);
            Assert.IsTrue(saved.Password == secret);
            Assert.ThrowsException<CryptographicException>(() => stored.Load(wrong));
            Assert.ThrowsException<SshHostTrustException>(() => stored.ReadForTransfer(stored.Capture()!, null));
        }
        finally { first.Delete(true); second.Delete(true); }
    }

    [TestMethod]
    public void AKeyNeverBecomesAPasswordAndCatalogFailureRollsBack()
    {
        var dir = Directory.CreateTempSubdirectory();
        try
        {
            var row = Row();
            var keyRow = Row();
            var pins = new SshLocalHostPins(Path.Combine(dir.FullName, "pins"));
            var pin = SshHostFingerprint.Calculate(new byte[] { 10, 20 });
            pins.SaveFirst(SshEndpoint.Parse(row.Host, row.Port), pin);
            var password = new SshDeviceCredentials(dir.FullName, "fixture", row);
            var key = new SshDeviceCredentials(dir.FullName, "fixture", keyRow);
            using var old = new SshLogin(Guid.NewGuid().ToString());
            using var privateKey = new SshLogin(Guid.NewGuid().ToString(), new byte[] { 1, 2, 3 });
            password.Save(old, pin);
            key.Save(privateKey, pin);
            var batch = new SshPasswordBatch(dir.FullName, "fixture", pins);
            var exported = batch.ReadPasswords(new[] { row, keyRow });
            Assert.IsTrue(exported.Count == 1 && exported[row.Id] == old.Password);
            batch.Stage(keyRow, "incoming", replacePassword: true);
            batch.Stage(row, "updated", replacePassword: true);
            Assert.AreEqual(1, batch.SkippedKeys);
            Assert.ThrowsException<IOException>(() => batch.Commit(() => throw new IOException()));
            using var original = password.Load(pin);
            using var untouched = key.Load(pin);
            Assert.IsTrue(original.Password == old.Password);
            CollectionAssert.AreEqual(privateKey.Key!, untouched.Key!);
        }
        finally { dir.Delete(true); }
    }

    [TestMethod]
    public async Task CardPasswordIsRememberedOnlyAfterSuccessfulLogin()
    {
        var endpoint = SshEndpoint.Parse("host.invalid", 22);
        var id = SshProfileSyncCoordinator.CardProfileId("card", endpoint, "user");
        Assert.AreEqual(id, SshProfileSyncCoordinator.CardProfileId("card", endpoint, "user"));
        Assert.AreNotEqual(id, SshProfileSyncCoordinator.CardProfileId("other", endpoint, "user"));
        Assert.AreNotEqual(id, SshProfileSyncCoordinator.CardProfileId("card", endpoint, "other"));
        var pin = SshHostFingerprint.Calculate(new byte[] { 91 });
        var secret = Guid.NewGuid().ToString();
        int saved = 0;
        using var login = new SshLogin(secret, rememberCardPassword: (value, verified) =>
        {
            Assert.IsTrue(value == secret && verified == pin);
            saved++;
        });
        await Assert.ThrowsExceptionAsync<IOException>(() => login.AuthenticateAsync<int>(pin,
            () => Task.FromException<int>(new IOException()), CancellationToken.None));
        Assert.AreEqual(0, saved);
        await login.AuthenticateAsync(pin, () => Task.FromResult(true), CancellationToken.None);
        Assert.AreEqual(1, saved);
    }
}
