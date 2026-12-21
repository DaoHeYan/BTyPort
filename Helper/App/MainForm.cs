using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace BTyPortHelper.App;

internal sealed class MainForm : Form
{
    private readonly Font _sectionFont;
    private readonly Font _statusFont;
    private readonly Font _listBoldFont;

    private readonly Label _statusTitleLabel;
    private readonly StatusDot _statusDot;
    private readonly Label _statusLabel;
    private readonly CheckBox _autostartBox;
    private readonly Label _langLabel;
    private readonly ComboBox _langCombo;
    private readonly Label _trustedTitleLabel;
    private readonly ListBox _trustedList;
    private readonly RoundedButton _removeBtn;
    private readonly RoundedButton _refreshBtn;
    private readonly RoundedButton _openTxtBtn;
    private readonly RoundedButton _logBtn;
    private readonly RoundedButton _hideBtn;
    private bool _allowExit;
    // 程式回寫 _autostartBox.Checked 時抑制 CheckedChanged，避免又觸發一次 Enable/Disable。
    private bool _suppressAutostartEvent;
    private bool _suppressLanguageEvent;
    private readonly int _uiThreadId = Environment.CurrentManagedThreadId;

    private sealed record LangItem(string Tag, string Label)
    {
        public override string ToString() => Label;
    }

    public MainForm()
    {
        var t = HelperStrings.Current;
        Text = "BTyPort Helper";
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(500, 480);
        MinimumSize = new Size(440, 420);
        BackColor = ModernUi.BgApp;
        ForeColor = ModernUi.TextPrimary;
        try { Icon = Icon.ExtractAssociatedIcon(Environment.ProcessPath ?? "") ?? SystemIcons.Application; }
        catch { Icon = SystemIcons.Application; }

        _sectionFont = new Font(Font.FontFamily, 8.5f, FontStyle.Bold);
        _statusFont = new Font(Font.FontFamily, 10.5f, FontStyle.Bold);
        _listBoldFont = new Font(Font, FontStyle.Bold);

        var root = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 4,
            BackColor = ModernUi.BgApp,
            Padding = new Padding(16, 12, 16, 14),
        };
        root.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        root.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
        root.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        // 1. 狀態卡片
        var statusCard = new RoundedCardPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Padding = new Padding(14, 12, 14, 12),
            Margin = new Padding(0, 0, 0, 10),
        };
        var statusLayout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            ColumnCount = 1,
            RowCount = 2,
            BackColor = ModernUi.Surface,
            Margin = Padding.Empty,
        };
        statusLayout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        statusLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        statusLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        _statusTitleLabel = new Label
        {
            Text = t.StatusGroupTitle,
            AutoSize = true,
            Font = _sectionFont,
            ForeColor = ModernUi.TextTertiary,
            Margin = new Padding(0, 0, 0, 6),
        };

        var statusRow = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            ColumnCount = 2,
            RowCount = 1,
            BackColor = ModernUi.Surface,
            Margin = Padding.Empty,
        };
        statusRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        statusRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        statusRow.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        _statusDot = new StatusDot
        {
            Size = new Size(12, 12),
            DotColor = ModernUi.StatusBusy,
            Anchor = AnchorStyles.Left,
            Margin = new Padding(0, 0, 8, 0),
        };
        _statusLabel = new Label
        {
            Text = t.StatusStarting,
            AutoSize = true,
            Font = _statusFont,
            ForeColor = ModernUi.TextPrimary,
            Anchor = AnchorStyles.Left,
            Margin = Padding.Empty,
        };
        statusRow.Controls.Add(_statusDot, 0, 0);
        statusRow.Controls.Add(_statusLabel, 1, 0);

        statusLayout.Controls.Add(_statusTitleLabel, 0, 0);
        statusLayout.Controls.Add(statusRow, 0, 1);
        statusCard.Controls.Add(statusLayout);

        // 2. 一般設定卡片（開機自啟 + 語言）
        var settingsCard = new RoundedCardPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Padding = new Padding(14, 10, 14, 12),
            Margin = new Padding(0, 0, 0, 10),
        };
        var settingsLayout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            ColumnCount = 1,
            RowCount = 2,
            BackColor = ModernUi.Surface,
            Margin = Padding.Empty,
        };
        settingsLayout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        settingsLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        settingsLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        // 狀態查詢（schtasks /query）與切換（含 UAC 的 schtasks /create）都是會阻塞的
        // 外部行程，一律丟背景執行緒：建構時不查（不拖慢 tray 圖示出現——開機自啟改工作
        // 排程器就是為了它快），首次顯示視窗時才載入；載入完成前停用避免操作未知狀態。
        _autostartBox = new CheckBox
        {
            Text = t.AutostartCheck,
            AutoSize = true,
            ForeColor = ModernUi.TextPrimary,
            BackColor = ModernUi.Surface,
            Margin = new Padding(0, 2, 0, 10),
            Enabled = false,
        };
        _autostartBox.CheckedChanged += (_, _) => OnAutostartToggled();

        var langPanel = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            FlowDirection = FlowDirection.LeftToRight,
            WrapContents = false,
            BackColor = ModernUi.Surface,
            Margin = Padding.Empty,
            Padding = Padding.Empty,
        };
        _langLabel = new Label
        {
            Text = t.LanguageLabel,
            AutoSize = true,
            ForeColor = ModernUi.TextSecondary,
            Margin = new Padding(0, 5, 10, 0),
        };
        _langCombo = new ComboBox
        {
            DropDownStyle = ComboBoxStyle.DropDownList,
            FlatStyle = FlatStyle.System,
            Width = 210,
            Margin = Padding.Empty,
        };
        PopulateLanguageCombo();
        _langCombo.SelectedIndexChanged += (_, _) =>
        {
            if (_suppressLanguageEvent) return;
            if (_langCombo.SelectedItem is LangItem item)
                HelperStrings.SetSavedTag(item.Tag);
        };
        langPanel.Controls.Add(_langLabel);
        langPanel.Controls.Add(_langCombo);

        settingsLayout.Controls.Add(_autostartBox, 0, 0);
        settingsLayout.Controls.Add(langPanel, 0, 1);
        settingsCard.Controls.Add(settingsLayout);

        // 3. 已信任裝置卡片
        var trustedCard = new RoundedCardPanel
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(14, 12, 14, 12),
            Margin = new Padding(0, 0, 0, 12),
        };
        var trustedLayout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 3,
            BackColor = ModernUi.Surface,
            Margin = Padding.Empty,
        };
        trustedLayout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        trustedLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        trustedLayout.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
        trustedLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        _trustedTitleLabel = new Label
        {
            Text = t.TrustedDevicesGroup,
            AutoSize = true,
            Font = _sectionFont,
            ForeColor = ModernUi.TextTertiary,
            Margin = new Padding(0, 0, 0, 8),
        };

        var listFrame = new RoundedCardPanel
        {
            Dock = DockStyle.Fill,
            FillColor = ModernUi.SurfaceMuted,
            BorderColor = ModernUi.BorderSubtle,
            CornerRadius = 4f,
            Padding = new Padding(6),
            Margin = new Padding(0, 0, 0, 10),
        };
        _trustedList = new ListBox
        {
            Dock = DockStyle.Fill,
            BorderStyle = BorderStyle.None,
            BackColor = ModernUi.SurfaceMuted,
            ForeColor = ModernUi.TextPrimary,
            IntegralHeight = false,
            DrawMode = DrawMode.OwnerDrawFixed,
            ItemHeight = (int)Math.Round(30 * (DeviceDpi / 96f)),
        };
        _trustedList.DrawItem += OnDrawTrustedItem;
        listFrame.Controls.Add(_trustedList);

        var btnRow = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            FlowDirection = FlowDirection.RightToLeft,
            WrapContents = false,
            BackColor = ModernUi.Surface,
            Margin = Padding.Empty,
            Padding = Padding.Empty,
        };
        _removeBtn = MakeButton(t.RemoveSelectedBtn, ButtonVariant.Danger);
        _removeBtn.Enabled = false;
        _removeBtn.Click += (_, _) => RemoveSelected();
        _trustedList.SelectedIndexChanged += (_, _) => _removeBtn.Enabled = _trustedList.SelectedIndex >= 0;
        _refreshBtn = MakeButton(t.RefreshBtn, ButtonVariant.Secondary);
        _refreshBtn.Click += (_, _) => RefreshTrusted();
        _openTxtBtn = MakeButton(t.OpenTxtBtn, ButtonVariant.Secondary);
        _openTxtBtn.Click += (_, _) => OpenAllowedTxt();
        btnRow.Controls.Add(_removeBtn);
        btnRow.Controls.Add(_refreshBtn);
        btnRow.Controls.Add(_openTxtBtn);

        trustedLayout.Controls.Add(_trustedTitleLabel, 0, 0);
        trustedLayout.Controls.Add(listFrame, 0, 1);
        trustedLayout.Controls.Add(btnRow, 0, 2);
        trustedCard.Controls.Add(trustedLayout);

        // 4. 底部操作列
        var bottomRow = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            AutoSize = true,
            FlowDirection = FlowDirection.RightToLeft,
            WrapContents = false,
            BackColor = ModernUi.BgApp,
            Margin = Padding.Empty,
            Padding = Padding.Empty,
        };
        _hideBtn = MakeButton(t.MinimizeToTrayBtn, ButtonVariant.Primary);
        _hideBtn.Click += (_, _) => Hide();
        _logBtn = MakeButton(t.ViewLogBtn, ButtonVariant.Secondary);
        _logBtn.Click += (_, _) => OpenLog();
        bottomRow.Controls.Add(_hideBtn);
        bottomRow.Controls.Add(_logBtn);

        root.Controls.Add(statusCard, 0, 0);
        root.Controls.Add(settingsCard, 0, 1);
        root.Controls.Add(trustedCard, 0, 2);
        root.Controls.Add(bottomRow, 0, 3);
        Controls.Add(root);

        HelperStrings.LanguageChanged += OnLanguageChanged;
        FormClosing += OnFormClosing;
        FormClosed += (_, _) => HelperStrings.LanguageChanged -= OnLanguageChanged;
        Shown += (_, _) =>
        {
            RefreshTrusted();
            LoadAutostartStateAsync();
        };
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        ModernUi.ApplyWindowChrome(Handle);
    }

    protected override void OnDpiChanged(DpiChangedEventArgs e)
    {
        base.OnDpiChanged(e);
        _trustedList.ItemHeight = (int)Math.Round(30 * (DeviceDpi / 96f));
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            HelperStrings.LanguageChanged -= OnLanguageChanged;
            _sectionFont.Dispose();
            _statusFont.Dispose();
            _listBoldFont.Dispose();
        }
        base.Dispose(disposing);
    }

    private static RoundedButton MakeButton(string label, ButtonVariant variant) => new()
    {
        Text = label,
        Variant = variant,
        AutoSize = true,
        AutoSizeMode = AutoSizeMode.GrowAndShrink,
        MinimumSize = new Size(92, 32),
        Margin = new Padding(10, 2, 0, 2),
    };

    private void OnDrawTrustedItem(object? sender, DrawItemEventArgs e)
    {
        if (e.Index < 0 || e.Index >= _trustedList.Items.Count) return;

        var g = e.Graphics;
        using (var bg = new SolidBrush(ModernUi.SurfaceMuted))
            g.FillRectangle(bg, e.Bounds);

        bool selected = (e.State & DrawItemState.Selected) != 0;
        if (selected)
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            float scale = DeviceDpi / 96f;
            var pillRect = new RectangleF(
                e.Bounds.X + 2f,
                e.Bounds.Y + 2f,
                Math.Max(0, e.Bounds.Width - 4f),
                Math.Max(0, e.Bounds.Height - 4f));
            using var path = ModernUi.CreateRoundedRect(pillRect, 4f * scale);
            using var fill = new SolidBrush(ModernUi.AccentContainer);
            g.FillPath(fill, path);
        }

        var text = _trustedList.Items[e.Index]?.ToString() ?? "";
        var textBounds = new Rectangle(
            e.Bounds.X + 10,
            e.Bounds.Y,
            Math.Max(0, e.Bounds.Width - 20),
            e.Bounds.Height);
        TextRenderer.DrawText(
            g,
            text,
            selected ? _listBoldFont : Font,
            textBounds,
            selected ? ModernUi.OnAccentContainer : ModernUi.TextPrimary,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
    }

    private void PopulateLanguageCombo()
    {
        _suppressLanguageEvent = true;
        var saved = HelperStrings.GetSavedTag();
        _langCombo.BeginUpdate();
        _langCombo.Items.Clear();
        _langCombo.Items.Add(new LangItem("", HelperStrings.Current.LanguageFollowSystem));
        int selectedIdx = 0;
        for (int i = 0; i < HelperStrings.SupportedLanguages.Length; i++)
        {
            var (tag, endonym) = HelperStrings.SupportedLanguages[i];
            _langCombo.Items.Add(new LangItem(tag, endonym));
            if (string.Equals(tag, saved, StringComparison.OrdinalIgnoreCase))
                selectedIdx = i + 1;
        }
        _langCombo.SelectedIndex = selectedIdx;
        _langCombo.EndUpdate();
        _suppressLanguageEvent = false;
    }

    private void OnLanguageChanged()
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (Environment.CurrentManagedThreadId != _uiThreadId)
        {
            try { BeginInvoke(new Action(OnLanguageChanged)); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
            return;
        }
        var t = HelperStrings.Current;
        _statusTitleLabel.Text = t.StatusGroupTitle;
        _autostartBox.Text = t.AutostartCheck;
        _langLabel.Text = t.LanguageLabel;
        _trustedTitleLabel.Text = t.TrustedDevicesGroup;
        _removeBtn.Text = t.RemoveSelectedBtn;
        _refreshBtn.Text = t.RefreshBtn;
        _openTxtBtn.Text = t.OpenTxtBtn;
        _logBtn.Text = t.ViewLogBtn;
        _hideBtn.Text = t.MinimizeToTrayBtn;
        PopulateLanguageCombo();
    }

    private async void LoadAutostartStateAsync()
    {
        try
        {
            var enabled = await Task.Run(Autostart.IsEnabled);
            if (IsDisposed || !IsHandleCreated) return;
            _suppressAutostartEvent = true;
            _autostartBox.Checked = enabled;
            _suppressAutostartEvent = false;
            _autostartBox.Enabled = true;
        }
        catch (ObjectDisposedException) { }
        catch (Exception ex) { Logger.Warn($"讀取開機啟動狀態失敗: {ex.Message}"); }
    }

    private async void OnAutostartToggled()
    {
        if (_suppressAutostartEvent || IsDisposed || !IsHandleCreated) return;
        var desired = _autostartBox.Checked;
        _autostartBox.Enabled = false; // 操作期間（含 UAC 等待）擋重入
        try
        {
            var actual = await Task.Run(() =>
            {
                if (desired) Autostart.Enable();
                else Autostart.Disable();
                // 以實際結果回寫：UAC 被取消（如 Disable 刪不掉提權建立的任務）時勾選會還原，
                // 不讓 UI 顯示一個沒生效的狀態。
                return Autostart.IsEnabled();
            });
            if (IsDisposed || !IsHandleCreated) return;
            _suppressAutostartEvent = true;
            _autostartBox.Checked = actual;
            _suppressAutostartEvent = false;
        }
        catch (ObjectDisposedException) { }
        catch (Exception ex) { Logger.Warn($"切換開機啟動失敗: {ex.Message}"); }
        finally
        {
            if (!IsDisposed && IsHandleCreated)
            {
                try { _autostartBox.Enabled = true; }
                catch (ObjectDisposedException) { }
            }
        }
    }

    public void SetStatus(string text, StatusTone tone = StatusTone.Busy)
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (Environment.CurrentManagedThreadId != _uiThreadId)
        {
            try { BeginInvoke(new Action(() => SetStatus(text, tone))); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
            return;
        }
        _statusLabel.Text = text;
        _statusDot.DotColor = ModernUi.ColorForTone(tone);
    }

    public void RefreshTrusted()
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (Environment.CurrentManagedThreadId != _uiThreadId)
        {
            try { BeginInvoke(new Action(RefreshTrusted)); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
            return;
        }
        AllowList.Reload();
        _trustedList.BeginUpdate();
        _trustedList.Items.Clear();
        foreach (var mac in AllowList.LoadList())
            _trustedList.Items.Add(AllowList.Format(mac));
        _trustedList.EndUpdate();
        _removeBtn.Enabled = _trustedList.SelectedIndex >= 0;
    }

    public void AllowExit() => _allowExit = true;

    public void ShowAndFocus()
    {
        if (IsDisposed || !IsHandleCreated) return;
        if (Environment.CurrentManagedThreadId != _uiThreadId)
        {
            try { BeginInvoke(new Action(ShowAndFocus)); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
            return;
        }
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
        BringToFront();
    }

    private void OnFormClosing(object? sender, FormClosingEventArgs e)
    {
        if (_allowExit) return;
        if (e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
        }
    }

    private void RemoveSelected()
    {
        if (_trustedList.SelectedItem is not string s) return;
        var t = HelperStrings.Current;
        var confirmed = ModernDialogs.ShowConfirm(
            this,
            t.ConfirmTitle,
            string.Format(t.ConfirmRemoveTrustFmt, s),
            defaultToNo: true);
        if (!confirmed) return;
        Program.RevokeTrust(AllowList.Normalize(s));
        RefreshTrusted();
    }

    private void OpenAllowedTxt()
    {
        try
        {
            Directory.CreateDirectory(Paths.AppDataDir);
            if (!File.Exists(Paths.AllowedFile))
                File.WriteAllText(Paths.AllowedFile, HelperStrings.Current.AllowedFileComment + Environment.NewLine);
            Process.Start(new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "notepad.exe"), $"\"{Paths.AllowedFile}\"") { UseShellExecute = true });
        }
        catch (Exception ex) { Logger.Error($"開啟 allowed.txt 失敗: {ex.Message}"); }
    }

    private void OpenLog()
    {
        try
        {
            if (File.Exists(Logger.LogPath))
                Process.Start(new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "notepad.exe"), $"\"{Logger.LogPath}\"") { UseShellExecute = true });
        }
        catch (Exception ex) { Logger.Error($"開啟 log 失敗: {ex.Message}"); }
    }
}
