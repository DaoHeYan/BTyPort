using System.Drawing;
using System.Windows.Forms;

namespace BTyPortHelper.App;

internal sealed class TrayApp : ApplicationContext
{
    private readonly NotifyIcon _icon;
    private readonly MainForm _form;
    private readonly ToolStripMenuItem _statusItem;
    private readonly ToolStripMenuItem _openMainItem;
    private readonly ToolStripMenuItem _restartItem;
    private readonly ToolStripMenuItem _exitItem;
    private Func<HelperText, string> _statusProvider = t => t.StatusStarting;
    private StatusTone _statusTone = StatusTone.Busy;
    private readonly int _uiThreadId = Environment.CurrentManagedThreadId;
    private int _exiting;

    public MainForm Form => _form;

    public TrayApp()
    {
        var t = HelperStrings.Current;
        _form = new MainForm();
        // Helper 平時不顯示主視窗，若不先建立 handle，背景 thread 第一次呼叫
        // InvokeRequired 可能誤判為 false。先在 UI thread 建 handle，後續才能可靠 marshal。
        _ = _form.Handle;

        var menu = new ContextMenuStrip
        {
            ShowImageMargin = false,
            Renderer = new ModernMenuRenderer(),
            BackColor = ModernUi.Surface,
            Padding = new Padding(4, 6, 4, 6),
        };
        menu.HandleCreated += (_, _) => ModernUi.ApplyRoundedCorners(menu.Handle, small: true);
        menu.Opening += (_, _) => ModernUi.ApplyRoundedCorners(menu.Handle, small: true);

        _statusItem = new ToolStripMenuItem(string.Format(t.StatusPrefixFmt, t.StatusStarting))
        {
            Enabled = false,
            Padding = new Padding(10, 5, 14, 5),
        };
        menu.Items.Add(_statusItem);
        menu.Items.Add(new ToolStripSeparator());
        _openMainItem = new ToolStripMenuItem(t.TrayOpenMain, null, (_, _) => _form.ShowAndFocus())
        {
            Padding = new Padding(10, 5, 14, 5),
        };
        menu.Items.Add(_openMainItem);

        // 在執行期間 disable 按鈕：避免使用者連點造成 listener 反覆 stop/start，
        // 也把 RestartListenerAsync 可能拋的例外（shutdown 後 ObjectDisposedException
        // 之類）兜起來顯示給使用者，而不是變成 unobserved task exception 被吞掉。
        _restartItem = new ToolStripMenuItem(t.TrayRestartListener)
        {
            Padding = new Padding(10, 5, 14, 5),
        };
        _restartItem.Click += async (_, _) =>
        {
            _restartItem.Enabled = false;
            try { await Program.RestartListenerAsync(); }
            catch (Exception ex)
            {
                Logger.Error($"重啟監聽失敗: {ex.Message}");
                // ShowBalloon 在 ExitApp 已 dispose icon 之後也可能拋 ObjectDisposedException，
                // 包 try/catch 避免 unobserved task exception。
                try { ShowBalloon("BTyPort Helper", string.Format(HelperStrings.Current.BalloonRestartFailedFmt, ex.Message)); } catch { }
            }
            finally
            {
                // 若 await 期間使用者按下「結束」，continuation 回到 UI thread 時控制項
                // 可能已被 dispose，設 Enabled 會拋 ObjectDisposedException——吞掉即可，
                // 此時 menu 即將消失，重新 enable 也無意義。
                try { _restartItem.Enabled = true; } catch { }
            }
        };
        menu.Items.Add(_restartItem);

        menu.Items.Add(new ToolStripSeparator());
        _exitItem = new ToolStripMenuItem(t.TrayExit, null, (_, _) => ExitApp())
        {
            Padding = new Padding(10, 5, 14, 5),
        };
        menu.Items.Add(_exitItem);

        _icon = new NotifyIcon
        {
            Icon = LoadIcon(),
            Text = "BTyPort Helper",
            Visible = true,
            ContextMenuStrip = menu,
        };
        _icon.DoubleClick += (_, _) => _form.ShowAndFocus();
        _form.FormClosed += (_, _) => ExitApp(fromFormClosed: true);
        HelperStrings.LanguageChanged += OnLanguageChanged;
    }

    private bool TryMarshal(Action action)
    {
        if (Volatile.Read(ref _exiting) != 0 || _form.IsDisposed) return true;
        if (Environment.CurrentManagedThreadId != _uiThreadId)
        {
            if (!_form.IsHandleCreated) return true;
            try { _form.BeginInvoke(action); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
            return true;
        }
        return !_form.IsHandleCreated;
    }

    private void OnLanguageChanged()
    {
        if (TryMarshal(OnLanguageChanged)) return;
        try
        {
            var t = HelperStrings.Current;
            _openMainItem.Text = t.TrayOpenMain;
            _restartItem.Text = t.TrayRestartListener;
            _exitItem.Text = t.TrayExit;
            ApplyCurrentStatus();
        }
        catch (ObjectDisposedException) { }
    }

    public void SetStatus(Func<HelperText, string> statusProvider, StatusTone tone = StatusTone.Busy)
    {
        if (TryMarshal(() => SetStatus(statusProvider, tone))) return;
        _statusProvider = statusProvider;
        _statusTone = tone;
        ApplyCurrentStatus();
    }

    private void ApplyCurrentStatus()
    {
        if (Volatile.Read(ref _exiting) != 0 || _form.IsDisposed || !_form.IsHandleCreated) return;
        try
        {
            var t = HelperStrings.Current;
            var text = _statusProvider(t);
            _statusItem.Text = string.Format(t.StatusPrefixFmt, text);
            _form.SetStatus(text, _statusTone);
            var tip = "BTyPort Helper - " + text;
            _icon.Text = tip.Length > 63 ? tip[..63] : tip;
        }
        catch (ObjectDisposedException) { }
    }

    public void RefreshTrusted()
    {
        if (TryMarshal(RefreshTrusted)) return;
        try { _form.RefreshTrusted(); } catch (ObjectDisposedException) { }
    }

    public void ShowBalloon(string title, string text)
    {
        if (TryMarshal(() => ShowBalloon(title, text))) return;
        try
        {
            _icon.BalloonTipTitle = title;
            _icon.BalloonTipText = text;
            _icon.ShowBalloonTip(3000);
        }
        catch { }
    }

    private static Icon LoadIcon()
    {
        try
        {
            var exe = Environment.ProcessPath;
            if (!string.IsNullOrEmpty(exe))
            {
                var ico = Icon.ExtractAssociatedIcon(exe);
                if (ico != null) return ico;
            }
        }
        catch { }
        return SystemIcons.Application;
    }

    private void ExitApp(bool fromFormClosed = false)
    {
        if (Interlocked.Exchange(ref _exiting, 1) != 0) return;
        HelperStrings.LanguageChanged -= OnLanguageChanged;
        try { _icon.Visible = false; } catch { }
        try { _icon.Dispose(); } catch { }
        if (!fromFormClosed && !_form.IsDisposed)
        {
            try
            {
                _form.AllowExit();
                _form.Close();
            }
            catch (ObjectDisposedException) { }
        }
        Program.OnExit();
        ExitThread();
    }
}
