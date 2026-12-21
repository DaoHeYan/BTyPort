using System.Drawing;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace BTyPortHelper.App;

internal enum StatusTone
{
    Listening,
    Connected,
    Busy,
    Error,
}

internal enum ButtonVariant
{
    Primary,
    Secondary,
    Danger,
}

/// <summary>
/// BTyPort Helper 現代化 UI 主題 token、Windows 11 DWM 圓角與共用圓角控制項。
/// 色票與 Android 端（colors.xml）保持一致。
/// </summary>
internal static class ModernUi
{
    private const int DWMWA_WINDOW_CORNER_PREFERENCE = 33;
    private const int DWMWA_CAPTION_COLOR = 35;
    private const int DWMWA_TEXT_COLOR = 36;
    private const int DWMWCP_ROUND = 2;
    private const int DWMWCP_ROUNDSMALL = 3;

    public static readonly Color BgApp = Color.FromArgb(0xF0, 0xF4, 0xF9);
    public static readonly Color Surface = Color.FromArgb(0xFF, 0xFF, 0xFF);
    public static readonly Color SurfaceMuted = Color.FromArgb(0xEE, 0xF4, 0xFC);
    public static readonly Color BorderSubtle = Color.FromArgb(0xCF, 0xDC, 0xE8);
    public static readonly Color BorderControl = Color.FromArgb(0xAE, 0xBF, 0xD1);
    public static readonly Color BorderControlBottom = Color.FromArgb(0x8F, 0xA5, 0xBC);
    public static readonly Color ButtonSecondaryFill = Color.FromArgb(0xF1, 0xF5, 0xFA);
    public static readonly Color ButtonSecondaryHover = Color.FromArgb(0xE4, 0xEE, 0xF9);
    public static readonly Color Divider = Color.FromArgb(0xDC, 0xE6, 0xF0);

    public static readonly Color Accent = Color.FromArgb(0x0B, 0x74, 0xD1);
    public static readonly Color AccentBorder = Color.FromArgb(0x09, 0x5F, 0xA9);
    public static readonly Color AccentHover = Color.FromArgb(0x16, 0x82, 0xDF);
    public static readonly Color AccentPressed = Color.FromArgb(0x0A, 0x5C, 0xAB);
    public static readonly Color AccentSoft = Color.FromArgb(0xE8, 0xF1, 0xFE);
    public static readonly Color AccentContainer = Color.FromArgb(0xD3, 0xE3, 0xFF);
    public static readonly Color OnAccentContainer = Color.FromArgb(0x00, 0x1C, 0x3A);

    public static readonly Color TextPrimary = Color.FromArgb(0x16, 0x20, 0x2E);
    public static readonly Color TextSecondary = Color.FromArgb(0x3C, 0x4A, 0x5C);
    public static readonly Color TextTertiary = Color.FromArgb(0x59, 0x67, 0x7A);
    public static readonly Color TextDisabled = Color.FromArgb(0x8F, 0x9E, 0xB0);

    public static readonly Color Danger = Color.FromArgb(0xC2, 0x27, 0x1F);
    public static readonly Color DangerFill = Color.FromArgb(0xFF, 0xF5, 0xF5);
    public static readonly Color DangerBorder = Color.FromArgb(0xDF, 0x9E, 0x9A);
    public static readonly Color DangerHover = Color.FromArgb(0xFD, 0xE5, 0xE4);
    public static readonly Color DangerPressed = Color.FromArgb(0xFA, 0xD0, 0xCE);

    public static readonly Color StatusConnected = Color.FromArgb(0x15, 0x79, 0x3A);
    public static readonly Color StatusBusy = Color.FromArgb(0xA8, 0x5B, 0x00);
    public static readonly Color StatusError = Color.FromArgb(0xC6, 0x28, 0x28);

    public static bool IsWindows11OrGreater =>
        OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000);

    public static Color ColorForTone(StatusTone tone) => tone switch
    {
        StatusTone.Connected => StatusConnected,
        StatusTone.Busy => StatusBusy,
        StatusTone.Error => StatusError,
        _ => Accent,
    };

    [DllImport("dwmapi.dll", PreserveSig = true)]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

    public static void ApplyRoundedCorners(IntPtr handle, bool small = false)
    {
        if (handle == IntPtr.Zero || !IsWindows11OrGreater) return;
        try
        {
            int pref = small ? DWMWCP_ROUNDSMALL : DWMWCP_ROUND;
            _ = DwmSetWindowAttribute(handle, DWMWA_WINDOW_CORNER_PREFERENCE, ref pref, sizeof(int));
        }
        catch { }
    }

    public static void ApplyWindowChrome(IntPtr handle)
    {
        if (handle == IntPtr.Zero || !IsWindows11OrGreater) return;
        ApplyRoundedCorners(handle, small: false);
        try
        {
            int caption = ToColorRef(BgApp);
            int text = ToColorRef(TextPrimary);
            _ = DwmSetWindowAttribute(handle, DWMWA_CAPTION_COLOR, ref caption, sizeof(int));
            _ = DwmSetWindowAttribute(handle, DWMWA_TEXT_COLOR, ref text, sizeof(int));
        }
        catch { }
    }

    public static GraphicsPath CreateRoundedRect(RectangleF bounds, float radius)
    {
        var path = new GraphicsPath();
        float d = Math.Min(radius * 2f, Math.Min(bounds.Width, bounds.Height));
        if (d <= 0.5f)
        {
            path.AddRectangle(bounds);
            return path;
        }
        var arc = new RectangleF(bounds.Location, new SizeF(d, d));
        path.AddArc(arc, 180, 90);
        arc.X = bounds.Right - d;
        path.AddArc(arc, 270, 90);
        arc.Y = bounds.Bottom - d;
        path.AddArc(arc, 0, 90);
        arc.X = bounds.Left;
        path.AddArc(arc, 90, 90);
        path.CloseFigure();
        return path;
    }

    private static int ToColorRef(Color c) => c.R | (c.G << 8) | (c.B << 16);
}

internal sealed class RoundedCardPanel : Panel
{
    public Color FillColor { get; set; } = ModernUi.Surface;
    public Color BorderColor { get; set; } = ModernUi.BorderSubtle;
    public float CornerRadius { get; set; } = 6f;

    public RoundedCardPanel()
    {
        SetStyle(
            ControlStyles.AllPaintingInWmPaint |
            ControlStyles.OptimizedDoubleBuffer |
            ControlStyles.ResizeRedraw |
            ControlStyles.UserPaint,
            true);
        BackColor = ModernUi.Surface;
    }

    protected override void OnPaintBackground(PaintEventArgs e)
    {
        var parentBg = Parent?.BackColor ?? ModernUi.BgApp;
        using var bgBrush = new SolidBrush(parentBg);
        e.Graphics.FillRectangle(bgBrush, ClientRectangle);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        float scale = DeviceDpi / 96f;
        float radius = CornerRadius * scale;
        var rect = new RectangleF(0.5f, 0.5f, Math.Max(0, Width - 1.5f), Math.Max(0, Height - 1.5f));
        using var path = ModernUi.CreateRoundedRect(rect, radius);
        using var fill = new SolidBrush(FillColor);
        using var pen = new Pen(BorderColor, 1f);
        e.Graphics.FillPath(fill, path);
        e.Graphics.DrawPath(pen, path);
    }
}

internal sealed class StatusDot : Control
{
    private Color _dotColor = ModernUi.StatusBusy;

    public Color DotColor
    {
        get => _dotColor;
        set
        {
            if (_dotColor == value) return;
            _dotColor = value;
            Invalidate();
        }
    }

    public StatusDot()
    {
        SetStyle(
            ControlStyles.AllPaintingInWmPaint |
            ControlStyles.OptimizedDoubleBuffer |
            ControlStyles.ResizeRedraw |
            ControlStyles.UserPaint,
            true);
        TabStop = false;
        BackColor = ModernUi.Surface;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        using var bg = new SolidBrush(Parent?.BackColor ?? BackColor);
        e.Graphics.FillRectangle(bg, ClientRectangle);
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        float size = Math.Min(Width, Height) - 2f;
        float x = (Width - size) / 2f;
        float y = (Height - size) / 2f;
        using var brush = new SolidBrush(_dotColor);
        e.Graphics.FillEllipse(brush, x, y, size, size);
    }
}

internal sealed class RoundedButton : Button
{
    private bool _hovered;
    private bool _pressed;

    public ButtonVariant Variant { get; set; } = ButtonVariant.Secondary;
    public float CornerRadius { get; set; } = 4f;

    public RoundedButton()
    {
        SetStyle(
            ControlStyles.AllPaintingInWmPaint |
            ControlStyles.OptimizedDoubleBuffer |
            ControlStyles.ResizeRedraw |
            ControlStyles.UserPaint,
            true);
        FlatStyle = FlatStyle.Flat;
        FlatAppearance.BorderSize = 0;
        Cursor = Cursors.Hand;
        UseVisualStyleBackColor = false;
    }

    public override Size GetPreferredSize(Size proposedSize)
    {
        float scale = DeviceDpi / 96f;
        var textSize = TextRenderer.MeasureText(
            Text,
            Font,
            new Size(int.MaxValue, int.MaxValue),
            TextFormatFlags.SingleLine | TextFormatFlags.NoPrefix);
        int padH = Math.Max(Padding.Horizontal, (int)Math.Round(28 * scale));
        int padV = Math.Max(Padding.Vertical, (int)Math.Round(12 * scale));
        int w = Math.Max(MinimumSize.Width, textSize.Width + padH);
        int h = Math.Max(MinimumSize.Height, textSize.Height + padV);
        return new Size(w, h);
    }

    protected override void OnMouseEnter(EventArgs e)
    {
        _hovered = true;
        Invalidate();
        base.OnMouseEnter(e);
    }

    protected override void OnMouseLeave(EventArgs e)
    {
        _hovered = false;
        _pressed = false;
        Invalidate();
        base.OnMouseLeave(e);
    }

    protected override void OnMouseDown(MouseEventArgs mevent)
    {
        if (mevent.Button == MouseButtons.Left)
        {
            _pressed = true;
            Invalidate();
        }
        base.OnMouseDown(mevent);
    }

    protected override void OnMouseUp(MouseEventArgs mevent)
    {
        _pressed = false;
        Invalidate();
        base.OnMouseUp(mevent);
    }

    protected override void OnEnabledChanged(EventArgs e)
    {
        Cursor = Enabled ? Cursors.Hand : Cursors.Default;
        Invalidate();
        base.OnEnabledChanged(e);
    }

    protected override void OnPaint(PaintEventArgs pevent)
    {
        var g = pevent.Graphics;
        var parentBg = Parent?.BackColor ?? ModernUi.BgApp;
        using (var bgBrush = new SolidBrush(parentBg))
            g.FillRectangle(bgBrush, ClientRectangle);

        g.SmoothingMode = SmoothingMode.AntiAlias;
        float scale = DeviceDpi / 96f;
        float radius = CornerRadius * scale;
        var rect = new RectangleF(0.5f, 0.5f, Math.Max(0, Width - 1.5f), Math.Max(0, Height - 1.5f));

        var (fillColor, borderColor, bottomBorderColor, textColor) = ResolveColors();
        using var path = ModernUi.CreateRoundedRect(rect, radius);
        using (var fill = new SolidBrush(fillColor))
            g.FillPath(fill, path);

        if (borderColor != Color.Transparent)
        {
            using var pen = new Pen(borderColor, 1f);
            g.DrawPath(pen, path);
        }

        if (bottomBorderColor != Color.Transparent && Width > radius * 2f + 2f)
        {
            using var bottomPen = new Pen(bottomBorderColor, 1f);
            g.DrawLine(bottomPen, rect.Left + radius, rect.Bottom, rect.Right - radius, rect.Bottom);
        }

        if (Focused && ShowFocusCues)
        {
            var focusRect = RectangleF.Inflate(rect, -2f, -2f);
            using var focusPath = ModernUi.CreateRoundedRect(focusRect, Math.Max(2f, radius - 1f));
            using var focusPen = new Pen(Variant == ButtonVariant.Primary ? Color.White : ModernUi.Accent, 1.2f);
            g.DrawPath(focusPen, focusPath);
        }

        TextRenderer.DrawText(
            g,
            Text,
            Font,
            ClientRectangle,
            textColor,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter | TextFormatFlags.SingleLine | TextFormatFlags.EndEllipsis);
    }

    private (Color Fill, Color Border, Color BottomBorder, Color Text) ResolveColors()
    {
        if (!Enabled)
        {
            return Variant == ButtonVariant.Primary
                ? (Color.FromArgb(0xB8, 0xCE, 0xE6), Color.FromArgb(0x9E, 0xB8, 0xD4), Color.Transparent, Color.White)
                : (Color.FromArgb(0xF5, 0xF7, 0xFA), Color.FromArgb(0xCB, 0xD6, 0xE2), Color.Transparent, ModernUi.TextDisabled);
        }

        return Variant switch
        {
            ButtonVariant.Primary => (
                _pressed ? ModernUi.AccentPressed : _hovered ? ModernUi.AccentHover : ModernUi.Accent,
                _pressed ? ModernUi.AccentPressed : ModernUi.AccentBorder,
                _pressed ? Color.Transparent : Color.FromArgb(0x07, 0x4E, 0x8F),
                Color.White),
            ButtonVariant.Danger => (
                _pressed ? ModernUi.DangerPressed : _hovered ? ModernUi.DangerHover : ModernUi.DangerFill,
                _pressed || _hovered ? ModernUi.Danger : ModernUi.DangerBorder,
                _pressed ? Color.Transparent : Color.FromArgb(0xC9, 0x7A, 0x75),
                ModernUi.Danger),
            _ => (
                _pressed ? ModernUi.AccentContainer : _hovered ? ModernUi.ButtonSecondaryHover : ModernUi.ButtonSecondaryFill,
                _pressed ? ModernUi.Accent : _hovered ? Color.FromArgb(0x75, 0xA6, 0xD9) : ModernUi.BorderControl,
                _pressed ? Color.Transparent : ModernUi.BorderControlBottom,
                ModernUi.TextPrimary),
        };
    }
}

internal sealed class ModernMenuRenderer : ToolStripProfessionalRenderer
{
    public ModernMenuRenderer() : base(new ModernMenuColorTable())
    {
        RoundedEdges = false;
    }

    protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
    {
        using var brush = new SolidBrush(ModernUi.Surface);
        e.Graphics.FillRectangle(brush, e.AffectedBounds);
    }

    protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e)
    {
        // Windows 11 由 DWM 原生繪製圓角外框與陰影，避免手畫方角邊線蓋住圓角。
        if (ModernUi.IsWindows11OrGreater) return;
        var rect = new Rectangle(0, 0, e.ToolStrip.Width - 1, e.ToolStrip.Height - 1);
        using var pen = new Pen(ModernUi.BorderSubtle);
        e.Graphics.DrawRectangle(pen, rect);
    }

    protected override void OnRenderMenuItemBackground(ToolStripItemRenderEventArgs e)
    {
        var g = e.Graphics;
        using (var bg = new SolidBrush(ModernUi.Surface))
            g.FillRectangle(bg, new Rectangle(Point.Empty, e.Item.Size));

        if (!e.Item.Enabled || (!e.Item.Selected && !e.Item.Pressed)) return;

        g.SmoothingMode = SmoothingMode.AntiAlias;
        var rect = new RectangleF(4f, 2f, Math.Max(0, e.Item.Width - 8f), Math.Max(0, e.Item.Height - 4f));
        using var path = ModernUi.CreateRoundedRect(rect, 4f);
        using var fill = new SolidBrush(e.Item.Pressed ? ModernUi.AccentContainer : ModernUi.AccentSoft);
        g.FillPath(fill, path);
    }

    protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
    {
        e.TextColor = !e.Item.Enabled
            ? ModernUi.TextTertiary
            : (e.Item.Selected ? ModernUi.Accent : ModernUi.TextPrimary);
        base.OnRenderItemText(e);
    }

    protected override void OnRenderSeparator(ToolStripSeparatorRenderEventArgs e)
    {
        int y = e.Item.Height / 2;
        using var pen = new Pen(ModernUi.Divider);
        e.Graphics.DrawLine(pen, 10, y, Math.Max(10, e.Item.Width - 10), y);
    }

    private sealed class ModernMenuColorTable : ProfessionalColorTable
    {
        public override Color ToolStripDropDownBackground => ModernUi.Surface;
        public override Color ImageMarginGradientBegin => ModernUi.Surface;
        public override Color ImageMarginGradientMiddle => ModernUi.Surface;
        public override Color ImageMarginGradientEnd => ModernUi.Surface;
        public override Color MenuBorder => ModernUi.BorderSubtle;
        public override Color MenuItemBorder => Color.Transparent;
        public override Color MenuItemSelected => ModernUi.AccentSoft;
        public override Color SeparatorDark => ModernUi.Divider;
        public override Color SeparatorLight => ModernUi.Surface;
    }
}

/// <summary>
/// 統一 Helper 內所有對話框為現代 TaskDialog（搭配 app.manifest ComCtl32 v6 與 Windows 11 原生圓角），
/// 同時保留系統自動翻譯的「是／否／確定」按鈕與無介面測試環境的安全退回。
/// </summary>
internal static class ModernDialogs
{
    public static bool ShowConfirm(IWin32Window owner, string title, string body, bool defaultToNo = true)
    {
        try
        {
            var yes = TaskDialogButton.Yes;
            var no = TaskDialogButton.No;
            var page = new TaskDialogPage
            {
                Caption = title,
                Text = body,
                Icon = TaskDialogIcon.Information,
                AllowCancel = true,
                Buttons = { yes, no },
                DefaultButton = defaultToNo ? no : yes,
            };
            return TaskDialog.ShowDialog(owner, page) == yes;
        }
        catch (Exception ex) when (ex is InvalidOperationException or EntryPointNotFoundException)
        {
            return MessageBox.Show(
                owner,
                body,
                title,
                MessageBoxButtons.YesNo,
                MessageBoxIcon.Question,
                defaultToNo ? MessageBoxDefaultButton.Button2 : MessageBoxDefaultButton.Button1) == DialogResult.Yes;
        }
    }

    public static void ShowWarning(string title, string body)
    {
        RunOnStaThread(() =>
        {
            try
            {
                var page = new TaskDialogPage
                {
                    Caption = title,
                    Text = body,
                    Icon = TaskDialogIcon.Warning,
                    AllowCancel = true,
                    Buttons = { TaskDialogButton.OK },
                };
                using var anchor = CreateTopMostAnchor();
                TaskDialog.ShowDialog(anchor, page);
            }
            catch (Exception ex) when (ex is InvalidOperationException or EntryPointNotFoundException)
            {
                MessageBox.Show(body, title, MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
            return true;
        });
    }

    public static bool ShowTimedConfirm(string title, string body, int timeoutMs, Func<bool> legacyFallback)
    {
        return RunOnStaThread(() =>
        {
            try
            {
                var yes = TaskDialogButton.Yes;
                var no = TaskDialogButton.No;
                var page = new TaskDialogPage
                {
                    Caption = title,
                    Text = body,
                    Icon = TaskDialogIcon.Shield,
                    AllowCancel = true,
                    Buttons = { yes, no },
                    DefaultButton = no,
                };

                using var timer = new System.Windows.Forms.Timer { Interval = Math.Max(1000, timeoutMs) };
                timer.Tick += (_, _) =>
                {
                    timer.Stop();
                    try { page.BoundDialog?.Close(); } catch { }
                };
                page.Created += (_, _) => timer.Start();
                page.Destroyed += (_, _) => timer.Stop();

                using var anchor = CreateTopMostAnchor();
                return TaskDialog.ShowDialog(anchor, page) == yes;
            }
            catch (Exception ex) when (ex is InvalidOperationException or EntryPointNotFoundException)
            {
                return legacyFallback();
            }
        });
    }

    private static Form CreateTopMostAnchor()
    {
        var anchor = new Form
        {
            FormBorderStyle = FormBorderStyle.None,
            StartPosition = FormStartPosition.CenterScreen,
            ShowInTaskbar = false,
            TopMost = true,
            Opacity = 0,
            Size = new Size(1, 1),
        };
        anchor.Show();
        anchor.Activate();
        return anchor;
    }

    private static T RunOnStaThread<T>(Func<T> action)
    {
        if (Thread.CurrentThread.GetApartmentState() == ApartmentState.STA)
            return action();

        T result = default!;
        Exception? error = null;
        var thread = new Thread(() =>
        {
            try { result = action(); }
            catch (Exception ex) { error = ex; }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.IsBackground = true;
        thread.Start();
        thread.Join();
        if (error != null) throw error;
        return result;
    }
}
