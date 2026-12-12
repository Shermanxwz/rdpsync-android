// SPDX-License-Identifier: GPL-3.0-only
using System;
using System.Globalization;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;

namespace _1RM.Service.Ssh;

/// <summary>First use or key change. Nothing is saved by the dialog itself.</summary>
internal static class SshFingerprintDialog
{
    internal static Task<string?> AskAsync(Window owner, SshHostKeyChallenge challenge, CancellationToken ct) =>
        owner.Dispatcher.InvokeAsync(() => Show(owner, challenge, ct), DispatcherPriority.Normal, ct).Task;

    internal static Task<string?> AskMainWindowAsync(SshHostKeyChallenge challenge, CancellationToken ct)
    {
        var app = Application.Current;
        if (app == null) return Task.FromResult<string?>(null);
        return app.Dispatcher.InvokeAsync(() => app.MainWindow is { } owner ? Show(owner, challenge, ct) : null,
            DispatcherPriority.Normal, ct).Task;
    }

    private static string? Show(Window owner, SshHostKeyChallenge challenge, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        if (!owner.IsVisible) return null;
        var dialog = Create(owner, challenge, ct);
        using var registration = ct.Register(() =>
        {
            _ = owner.Dispatcher.BeginInvoke(DispatcherPriority.Send, new Action(() =>
            {
                if (dialog.IsVisible) dialog.Close();
            }));
        });
        ct.ThrowIfCancellationRequested();
        var accepted = dialog.ShowDialog() == true;
        ct.ThrowIfCancellationRequested();
        if (!accepted) throw new OperationCanceledException(ct);
        return challenge.Fingerprint;
    }

    internal static Window Create(Window owner, SshHostKeyChallenge challenge, CancellationToken ct)
    {
        var zh = string.Equals(CultureInfo.CurrentUICulture.TwoLetterISOLanguageName, "zh", StringComparison.Ordinal);
        string Loc(string en, string chinese) => zh ? chinese : en;
        var changed = challenge.PreviousFingerprint != null;
        var dialog = new Window
        {
            Owner = owner, WindowStartupLocation = WindowStartupLocation.CenterOwner, ShowInTaskbar = false,
            ResizeMode = ResizeMode.NoResize, SizeToContent = SizeToContent.Height, Width = 504,
            FontFamily = new FontFamily("Segoe UI, Microsoft YaHei UI"), FontSize = 14,
            Title = changed ? Loc("SSH host key changed", "SSH 主机密钥已变更") : Loc("Trust SSH host?", "信任此 SSH 主机？")
        };
        dialog.SetResourceReference(Control.BackgroundProperty, "RsBackgroundBrush");
        dialog.SetResourceReference(Control.ForegroundProperty, "RsTextPrimaryBrush");
        var rows = new StackPanel { Margin = new Thickness(24) };
        var host = new TextBlock { Text = challenge.Endpoint.Label, TextWrapping = TextWrapping.Wrap,
            FontSize = 18, FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 0, 0, 14) };
        rows.Children.Add(host);
        void Fingerprint(string caption, string fingerprint)
        {
            var label = new TextBlock { Text = caption, FontSize = 13, Margin = new Thickness(0, 2, 0, 5) };
            label.SetResourceReference(TextBlock.ForegroundProperty, "RsTextSecondaryBrush");
            rows.Children.Add(label);
            rows.Children.Add(new TextBlock { Text = fingerprint, FontFamily = new FontFamily("Consolas"),
                TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 0, 0, 10) });
        }
        if (challenge.PreviousFingerprint is { } previous)
            Fingerprint(Loc("Saved key", "原指纹"), previous);
        Fingerprint(changed ? Loc("New key", "新指纹") : Loc("Host key", "主机指纹") + " · " + challenge.Algorithm,
            challenge.Fingerprint);
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 16, 0, 0) };
        var cancel = new Button { Content = Loc("Cancel", "取消"), IsCancel = true, MinWidth = 90, MinHeight = 30 };
        var accept = new Button
        {
            Content = changed ? Loc("Replace and connect", "替换并连接") : Loc("Trust and connect", "信任并连接"),
            MinWidth = 120, MinHeight = 30, Margin = new Thickness(8, 0, 0, 0)
        };
        cancel.SetResourceReference(FrameworkElement.StyleProperty, "TopPillButtonStyle");
        accept.SetResourceReference(FrameworkElement.StyleProperty, "TopPrimaryPillButtonStyle");
        accept.Click += (_, _) => { if (!ct.IsCancellationRequested) dialog.DialogResult = true; };
        dialog.Loaded += (_, _) => cancel.Focus();
        buttons.Children.Add(cancel);
        buttons.Children.Add(accept);
        rows.Children.Add(buttons);
        dialog.Content = rows;
        return dialog;
    }
}
