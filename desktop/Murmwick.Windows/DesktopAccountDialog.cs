using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Murmwick.Core;

namespace Murmwick.Windows;

public sealed partial class MainWindow
{
    private void UpdateAccountLabel() => DesktopAccountLabel.Text = accountProfile?.Name ??
        T(accountProfile is null ? "Sign in to Murmwick" : "Murmwick account");

    private async void DesktopAccountClicked(object sender, RoutedEventArgs args) => await TryAsync(ManageDesktopAccountAsync);

    private async Task ManageDesktopAccountAsync()
    {
        if (accountProfile is null)
        {
            await ConnectDesktopAccountAsync();
            return;
        }

        var original = accountProfile;
        var details = new StackPanel { Spacing = 8 };
        details.Children.Add(Label(original.Email));
        var profileName = Field(T("Display name on this PC"), original.DesktopDisplayName ?? original.Name ?? "", 120);
        AutomationProperties.SetAutomationId(profileName, "DesktopDisplayName");
        details.Children.Add(profileName);
        details.Children.Add(Label(T("Clear this field to use your website display name.")));
        var refresh = new Button { Content = T("Refresh from website") };
        details.Children.Add(refresh);
        details.Children.Add(Label(accountProfile.ApiKey is null
            ? T("Save an OpenAI key on the website, then refresh this connection.")
            : ModelName(accountProfile.Model)));
        details.Children.Add(Label(T("Conversations and files stay on this PC.")));
        if (original.DiagnosticsToken is not null)
            details.Children.Add(Label(T("This connection sends operation results to the Murmwick server for troubleshooting.")));
        var dialog = Dialog(accountProfile.Name ?? T("Murmwick account"), details);
        dialog.PrimaryButtonText = T("Save name");
        dialog.SecondaryButtonText = T("Disconnect account");
        bool refreshAccount = false;
        refresh.Click += (_, _) => { refreshAccount = true; dialog.Hide(); };
        var result = await dialog.ShowAsync();
        if (refreshAccount) await ConnectDesktopAccountAsync();
        if (result == ContentDialogResult.Primary)
        {
            var value = profileName.Text.Trim();
            var profile = original.WithDesktopName(original.DesktopDisplayName is null && value == original.Name ? null : value);
            desktopAccount.Save(profile);
            ApplyDesktopAccount(profile);
        }
        if (result == ContentDialogResult.Secondary)
        {
            desktopAccount.Disconnect();
            ApplyDesktopAccount(null);
            Say(T("Murmwick account disconnected."));
        }
    }

    private async Task ConnectDesktopAccountAsync(DesktopAccountProfile? expected = null)
    {
        using var cancellation = new CancellationTokenSource();
        var dialog = Dialog(T("Sign in to Murmwick"), Label(T("Finish connecting in your browser. Conversations and files stay on this PC.")));
        dialog.CloseButtonText = T("Cancel");
        var shown = dialog.ShowAsync().AsTask();
        var connect = new DesktopAccountClient().ConnectAsync(uri =>
        {
            using var process = Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
        }, cancellation.Token);
        try
        {
            if (await Task.WhenAny(connect, shown) == shown) cancellation.Cancel();
            var profile = await connect;
            cancellation.Token.ThrowIfCancellationRequested();
            if (expected is not null && (!expected.MatchesConnection(profile) || !profile.CanRestoreMemory))
                throw new MurmwickException(WorkText("请在官网确认当前桌面账号，再连接记忆。", "Confirm the current desktop account on the website to connect its memory."));
            profile = profile.WithDesktopName(string.Equals(profile.Email, accountProfile?.Email, StringComparison.OrdinalIgnoreCase)
                ? accountProfile?.DesktopDisplayName : null);
            desktopAccount.Save(profile);
            ApplyDesktopAccount(profile);
            Say(T(profile.ApiKey is null ? "Save an OpenAI key on the website, then refresh this connection." : "Murmwick account connected."));
        }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested) { }
        finally
        {
            if (!shown.IsCompleted) dialog.Hide();
            await shown;
        }
    }

    private void ApplyDesktopAccount(DesktopAccountProfile? profile)
    {
        if (accountProfile?.CacheOwner != profile?.CacheOwner) NewConversation();
        accountProfile = profile;
        ResumeMemoryConnection();
        using var diagnostic = DesktopDiagnostic.Start(profile, "desktop_connect");
        diagnostic?.Finish(TurnState.Completed);
        accountChoice = null;
        UpdateAccountLabel();
        loading = true;
        try { ReloadModelChoices(); }
        finally { loading = false; }
        UpdateReasoning();
        UpdateTools();
        UpdateRoute();
    }
}
