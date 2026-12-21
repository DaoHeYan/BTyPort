using System.Runtime.InteropServices;
using BTyPortHelper.App;
using BTyPortHelper.Spp;

namespace BTyPortHelper.Inject;

/// <summary>
/// 觸控注入：透過 InitializeTouchInjection / InjectTouchInput 把 TouchPacket
/// 翻譯成 Windows 系統觸控事件。
///
/// 注意：必須在 user session 執行（Service Session 0 不行），且整個 process 只
/// 該呼叫 InitializeTouchInjection 一次。
/// </summary>
public sealed class TouchInjector
{
    private const int MAX_CONTACTS = 256;
    private readonly MouseButtonState _mouseButtons;
    private readonly INativeInput _nativeInput;
    private bool _initialized;
    private int _pointerAccessDenied;

    internal TouchInjector(INativeInput nativeInput) : this(new MouseButtonState(), nativeInput) { }
    internal TouchInjector(MouseButtonState mouseButtons, INativeInput nativeInput)
    {
        _mouseButtons = mouseButtons;
        _nativeInput = nativeInput;
    }

    internal bool MouseButtonsReleased => !_mouseButtons.HasHeldButtons;
    internal bool HasHeldInput => _mouseButtons.HasHeldButtons || _pinchActive;
    internal bool ReleaseInputs() { if (HasHeldInput) ReleaseAll(); return !HasHeldInput; }
    internal bool ConsumePointerAccessDenied() => Interlocked.Exchange(ref _pointerAccessDenied, 0) != 0;
    internal void ResetAccessDenied() => Interlocked.Exchange(ref _pointerAccessDenied, 0);

    private void RecordWin32Error(int win32Error)
    {
        if (win32Error == NativeInput.ERROR_ACCESS_DENIED)
            Interlocked.Exchange(ref _pointerAccessDenied, 1);
    }

    /// <summary>啟動時呼叫一次。</summary>
    public static bool Initialize() =>
        Win32NativeInput.Instance.InitializeTouch(MAX_CONTACTS, NativeInput.TOUCH_FEEDBACK_DEFAULT);

    internal bool IsTouchInjectionReady => EnsureInitialized();

    private bool EnsureInitialized() =>
        _initialized || (_initialized = _nativeInput.InitializeTouch(MAX_CONTACTS, NativeInput.TOUCH_FEEDBACK_DEFAULT));

    private ScreenMetrics CurrentMetrics() => _nativeInput.GetScreenMetrics();

    public void Inject(TouchPacket packet)
    {
        if (packet.Contacts.Count == 0) return;

        // 雙指 pinch（state 8/9）：一個 packet 帶兩個 contact，各為一指在手機觸控板上的
        // 正規化座標（0..10000）。兩指一組整包處理，不進主迴圈。
        var pc = packet.Contacts;
        if (pc.Count >= 2 && (pc[0].State == 8 || pc[0].State == 9) && pc[1].State == pc[0].State)
        {
            if (!EnsureInitialized()) return;
            if (pc[0].State == 8) BeginPinch(pc[0], pc[1]);
            else                  UpdatePinch(pc[0], pc[1]);
            return;
        }

        for (int i = 0; i < packet.Contacts.Count; i++)
        {
            var c = packet.Contacts[i];

            // 滑鼠相對移動、滾輪與按鍵只依賴 SendInput(INPUT_MOUSE)，
            // 觸控初始化失敗（例如 Session 0 或不支援 InitializeTouchInjection 的環境）時仍須正常運作。
            if (c.State == 4)
            {
                RecordWin32Error(_nativeInput.SendRelativeMouse(
                    unchecked((short)c.X),
                    unchecked((short)c.Y),
                    unchecked((sbyte)c.Pressure)));
                continue;
            }

            if (c.State == 5)
            {
                InjectMouseButtons((c.X & 0x1) != 0, (c.X & 0x2) != 0);
                continue;
            }

            if (c.State == 6)
            {
                RecordWin32Error(_nativeInput.SendRelativeMouse(0, 0, 0, hWheel: unchecked((short)c.X)));
                continue;
            }

            if (c.State == 7)
            {
                RecordWin32Error(_nativeInput.SendFineWheel(unchecked((short)c.Y), unchecked((short)c.X)));
                continue;
            }

            if (!EnsureInitialized()) continue;

            // state 8/9 應成對出現並已在迴圈前整包處理；走到這裡表示缺另一指的壞 frame，忽略；
            // state 10 結束雙指縮放，其餘早期絕對觸控 state (0..3) 無發送端，略過。
            if (c.State == 10) EndPinch();
        }
    }

    /// <summary>
    /// 連線結束時釋放本 session 仍持有的滑鼠按鍵與雙指縮放狀態，避免斷線時
    /// Windows 留下卡住的按鍵或觸控點。
    /// </summary>
    public void ReleaseAll()
    {
        if (_pinchActive)
            EndPinch(canceled: true);

        InjectMouseButtons(leftDown: false, rightDown: false);
    }

    private bool InjectMouseButtons(bool leftDown, bool rightDown) =>
        _mouseButtons.Update(leftDown, rightDown, changes =>
        {
            var sent = _nativeInput.SendMouseButtons(changes, out int win32Error);
            if (sent < changes.Count) RecordWin32Error(win32Error);
            return sent;
        });

    // ---- 雙指 pinch (InjectTouchInput) ----
    // 對端把兩指在觸控板上的「原始軌跡」（正規化 0..10000）原樣送來，這裡用混合映射
    // 產生兩個虛擬觸點（解讀交給對端 App 的手勢辨識：瀏覽器 visual zoom、相片、地圖、
    // OneNote 等）：
    //  - 平移（兩指中點）與旋轉（兩指連線軸向）：真實軌跡直送
    //  - 間距：ratio×增益模型——縮放倍率與起手指距無關。曾試過間距也走純線性
    //    （位移×比例），但起手張很開時實體觸控板沒剩空間可張、「很難放大」，棄用。

    private const uint PINCH_CONTACT_ID_A = 0;
    private const uint PINCH_CONTACT_ID_B = 1;
    // 平移靈敏度：兩指「中點」位移的映射比例（手機正規化單位 0..10000 → 螢幕 px）。
    private const double PINCH_PAN_SCALE = 0.12;
    // 起始間距（半距）。間距走 ratio 模型，這是 ratio=1 的基準。
    // 縮小方向的絕對行程以此為頂（單次手勢縮回倍率 = INITIAL/MIN = 20×），調小會讓
    // 「縮回」要多段；調大則起手較開。實測取捨：150（改版前原值）縮回倍率不夠、
    // 250 單段縮回最徹底但起手太開，200 為折衷定案。
    private const double PINCH_INITIAL_HALF = 200;
    // 縮放靈敏度（冪次模型 half = HALF0 × ratio^GAMMA 的指數）。
    // ratio 模型讓縮放倍率與起手指距無關——起手張很開時實體觸控板沒剩多少空間
    // 可張，純線性位移映射會「很難放大」，這是採 ratio 的原因。
    // 用冪次而非線性增益 (1+(ratio-1)×g)：線性增益在縮小方向 ratio≈0.64 就撞
    // MIN_HALF，之後全是死區、「很難把放大的縮回」；冪次在 log 空間對稱，縮小
    // 行程全程漸進（γ=2.5 時 ratio≈0.4 才到底），放大端手感與線性增益幾乎相同。
    private const double PINCH_GAMMA = 2.5;
    private const double PINCH_MIN_HALF = 10;   // 縮到底（飽和，不會交叉）
    private const double PINCH_MAX_HALF = 1000;
    private const long PINCH_MIN_UPDATE_MS = 12; // ~80Hz, 留 margin 避開 InjectTouchInput 100Hz 上限

    private bool _pinchActive;
    private int    _pinchAnchorX, _pinchAnchorY;          // begin 時的游標位置（螢幕座標）
    private double _pinchPhoneMidX0, _pinchPhoneMidY0;    // begin 時兩指中點（手機正規化座標）
    private double _pinchPhoneDist0;                      // begin 時指距（ratio 分母）
    private int  _pinchAx, _pinchAy, _pinchBx, _pinchBy;  // 兩觸點目前的螢幕位置
    private long _pinchLastUpdateTick;

    private void BeginPinch(TouchPacket.Contact c0, TouchPacket.Contact c1)
    {
        // 上次未正常結束時必須先確實抬起；釋放失敗就不能再用同一組 pointer id
        // 注入新的 DOWN，否則 Windows 的接觸狀態會失步。
        if (_pinchActive && !EndPinch()) return;
        if (!_nativeInput.TryGetCursorPos(out int px, out int py)) return;

        _pinchAnchorX = px;
        _pinchAnchorY = py;
        _pinchPhoneMidX0 = (c0.X + c1.X) / 2.0;
        _pinchPhoneMidY0 = (c0.Y + c1.Y) / 2.0;
        double dx = c0.X - c1.X, dy = c0.Y - c1.Y;
        _pinchPhoneDist0 = Math.Max(1.0, Math.Sqrt(dx * dx + dy * dy));

        var (ax, ay, bx, by) = MapPinchContacts(c0, c1);
        _pinchLastUpdateTick = Environment.TickCount64;

        var contacts = new[]
        {
            MakePinchContact(PINCH_CONTACT_ID_A, ax, ay,
                NativeInput.POINTER_FLAG_DOWN | NativeInput.POINTER_FLAG_INRANGE | NativeInput.POINTER_FLAG_INCONTACT),
            MakePinchContact(PINCH_CONTACT_ID_B, bx, by,
                NativeInput.POINTER_FLAG_DOWN | NativeInput.POINTER_FLAG_INRANGE | NativeInput.POINTER_FLAG_INCONTACT),
        };

        if (_nativeInput.InjectTouch(contacts, out int win32Error))
        {
            (_pinchAx, _pinchAy, _pinchBx, _pinchBy) = (ax, ay, bx, by);
            _pinchActive = true;
        }
        else
        {
            RecordWin32Error(win32Error);
            Logger.Error($"[TouchInjector] BeginPinch 失敗 (Win32Err={win32Error})");
        }
    }

    private void UpdatePinch(TouchPacket.Contact c0, TouchPacket.Contact c1)
    {
        if (!_pinchActive) return;

        // Rate limit：InjectTouchInput 上限 ~100Hz，超過會回 ERROR_TIMEOUT(1460)
        long now = Environment.TickCount64;
        if (now - _pinchLastUpdateTick < PINCH_MIN_UPDATE_MS) return;
        _pinchLastUpdateTick = now;

        var (ax, ay, bx, by) = MapPinchContacts(c0, c1);
        var contacts = new[]
        {
            MakePinchContact(PINCH_CONTACT_ID_A, ax, ay,
                NativeInput.POINTER_FLAG_UPDATE | NativeInput.POINTER_FLAG_INRANGE | NativeInput.POINTER_FLAG_INCONTACT),
            MakePinchContact(PINCH_CONTACT_ID_B, bx, by,
                NativeInput.POINTER_FLAG_UPDATE | NativeInput.POINTER_FLAG_INRANGE | NativeInput.POINTER_FLAG_INCONTACT),
        };
        if (_nativeInput.InjectTouch(contacts, out int win32Error))
        {
            (_pinchAx, _pinchAy, _pinchBx, _pinchBy) = (ax, ay, bx, by);
        }
        else
        {
            RecordWin32Error(win32Error);
            Logger.Error($"[TouchInjector] UpdatePinch 失敗 (Win32Err={win32Error})");
            if (win32Error is NativeInput.ERROR_INVALID_PARAMETER or NativeInput.ERROR_NOT_READY)
                _pinchActive = false;
        }
    }

    // 手機座標 → 螢幕座標的混合映射：
    //  - 中點：相對 begin 中點的位移 ×PAN_SCALE 疊到游標錨點（平移走真實軌跡）
    //  - 軸向：直接用當前兩指連線方向（旋轉走真實軌跡）
    //  - 間距：ratio 模型 HALF0×(1+(ratio-1)×GAIN)，縮放倍率與起手指距無關
    // 間距恆為正、由公式直出，兩點不可能交叉，毋須防交叉邏輯。
    // 最後 clamp 進虛擬螢幕（多螢幕 / DPI 相容）。
    private (int Ax, int Ay, int Bx, int By) MapPinchContacts(TouchPacket.Contact c0, TouchPacket.Contact c1)
    {
        double midX = _pinchAnchorX + ((c0.X + c1.X) / 2.0 - _pinchPhoneMidX0) * PINCH_PAN_SCALE;
        double midY = _pinchAnchorY + ((c0.Y + c1.Y) / 2.0 - _pinchPhoneMidY0) * PINCH_PAN_SCALE;

        double dx = c0.X - c1.X, dy = c0.Y - c1.Y;
        double dist = Math.Sqrt(dx * dx + dy * dy);
        double ux, uy;
        if (dist < 1) { ux = 1; uy = 0; }
        else { ux = dx / dist; uy = dy / dist; }

        double ratio = dist / _pinchPhoneDist0;
        double half = Math.Clamp(
            PINCH_INITIAL_HALF * Math.Pow(ratio, PINCH_GAMMA),
            PINCH_MIN_HALF, PINCH_MAX_HALF);

        var metrics = CurrentMetrics();
        int xMax = metrics.VirtualX + metrics.VirtualWidth  - 1;
        int yMax = metrics.VirtualY + metrics.VirtualHeight - 1;
        return (
            Math.Clamp((int)(midX + ux * half), metrics.VirtualX, xMax),
            Math.Clamp((int)(midY + uy * half), metrics.VirtualY, yMax),
            Math.Clamp((int)(midX - ux * half), metrics.VirtualX, xMax),
            Math.Clamp((int)(midY - uy * half), metrics.VirtualY, yMax)
        );
    }

    private bool EndPinch(bool canceled = false)
    {
        if (!_pinchActive) return true;
        // 在兩指最後的展開位置抬起（spread release），避免被誤判為長按 → 右鍵選單
        var flags = NativeInput.POINTER_FLAG_UP | (canceled ? NativeInput.POINTER_FLAG_CANCELED : 0u);
        var contacts = new[]
        {
            MakePinchContact(PINCH_CONTACT_ID_A, _pinchAx, _pinchAy, flags),
            MakePinchContact(PINCH_CONTACT_ID_B, _pinchBx, _pinchBy, flags),
        };
        if (!_nativeInput.InjectTouch(contacts, out int win32Error))
        {
            RecordWin32Error(win32Error);
            if (win32Error is NativeInput.ERROR_INVALID_PARAMETER or NativeInput.ERROR_NOT_READY)
            {
                Logger.Info($"[TouchInjector] EndPinch 觸控點已由系統釋放，重設狀態 (Win32Err={win32Error})");
                _pinchActive = false;
                return true;
            }
            Logger.Warn($"[TouchInjector] EndPinch 失敗 (Win32Err={win32Error})");
            return false;
        }
        _pinchActive = false;
        return true;
    }

    private static NativeInput.POINTER_TOUCH_INFO MakePinchContact(uint id, int x, int y, uint flags)
    {
        return new NativeInput.POINTER_TOUCH_INFO
        {
            pointerInfo = new NativeInput.POINTER_INFO
            {
                pointerType = NativeInput.POINTER_TYPE.PT_TOUCH,
                pointerId   = id,
                ptPixelLocation = new NativeInput.POINT { x = x, y = y },
                pointerFlags = flags,
            },
            touchFlags = NativeInput.TOUCH_FLAGS_NONE,
            touchMask  = NativeInput.TOUCH_MASK_CONTACTAREA,
            // 接觸面積要小：縮到深處兩觸點間距僅 20-40px，±10 的接觸區會彼此重疊，
            // 系統把兩點併成一點 → 手勢提早斷掉，縮回的尾段全部無效（「要多段才縮得回」）。
            rcContact  = new NativeInput.RECT { left = x - 2, top = y - 2, right = x + 2, bottom = y + 2 },
        };
    }
}
