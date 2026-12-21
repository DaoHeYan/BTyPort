using System.Globalization;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Threading.Channels;
using BTyPortHelper.App;
using BTyPortHelper.Inject;

namespace BTyPortHelper.Spp;

/// <summary>
/// 一個 Bluetooth 連線對應一個 SppSession。負責讀 frame、分派處理、
/// 維持心跳與握手。
/// </summary>
public sealed class SppSession
{
    private readonly Stream _stream;
    private readonly INativeInput _nativeInput;
    private readonly TouchInjector _touchInjector;
    private readonly StagedTextReceiver _staged = new();
    private volatile bool _isHandshakeComplete;
    private long _lastReceiveAt = Stopwatch.GetTimestamp();
    // Only the validation before native injection can produce this definite outcome.
    private sealed class TextContentRejectedException : Exception
    {
        internal TextContentRejectedException() : base("TEXT contains unsupported characters") { }
    }
    // Includes the active command. Never drop an UP or retain unbounded staged payloads.
    private const int MaxPendingInputs = 64;
    private const int MaxPendingTouches = 256;
    private const long MaxPendingInputBytes = 512 * 1024;
    internal static readonly TimeSpan MinStagedTextTimeout = TimeSpan.FromSeconds(90);
    internal static readonly TimeSpan MaxStagedTextTimeout = TimeSpan.FromSeconds(300);
    private readonly Channel<InputWork> _inputs = Channel.CreateBounded<InputWork>(MaxPendingInputs);
    // Dedicated pointer worker so touchpad/mouse drags stay responsive and never overflow behind slow text injection.
    private readonly Channel<TouchWork> _touches = Channel.CreateBounded<TouchWork>(MaxPendingTouches);
    // Guards the completed sequence and the single barrier waiter (only the command worker waits).
    private readonly object _touchGate = new();
    private TaskCompletionSource? _touchBarrierWaiter;
    private long _touchBarrierTarget;
    private long _droppedTouchMoves;
    private long _lastTouchDropLogTick = long.MinValue / 2;
    private readonly SemaphoreSlim _writeGate = new(1, 1);
    private int _streamClosed;
    private int _pendingInputs;
    private int _pendingTouches;
    private long _pendingInputBytes;
    private long _touchEnqueuedSeq;
    private long _touchCompletedSeq;
    private long _lastPointerFallbackSentTick = long.MinValue / 2;
    private enum InputWorkKind : byte
    {
        StagedText,
        KeyAction,
        Control,
    }

    private sealed record InputWork(InputWorkKind Kind, byte[] Payload, uint? TransactionId = null, long TouchBarrier = 0);
    private sealed record TouchWork(long Seq, SppFrame Frame);
    private readonly TimeSpan _heartbeatTimeout;
    private readonly TimeSpan _heartbeatInterval;
    private readonly TimeSpan _writeTimeout;
    private static readonly TimeSpan DefaultWriteTimeout = TimeSpan.FromSeconds(5);

    internal SppSession(Stream stream, INativeInput nativeInput, TouchInjector input)
        : this(stream, TimeSpan.FromSeconds(11), TimeSpan.FromSeconds(3), nativeInput, input) { }

    internal SppSession(Stream stream, TimeSpan heartbeatTimeout, TimeSpan heartbeatInterval,
        INativeInput nativeInput, TouchInjector? input = null, TimeSpan? writeTimeout = null)
    {
        _nativeInput = nativeInput;
        _touchInjector = input ?? new TouchInjector(_nativeInput);
        _stream = stream;
        _heartbeatTimeout = heartbeatTimeout;
        _heartbeatInterval = heartbeatInterval;
        _writeTimeout = writeTimeout ?? DefaultWriteTimeout;
    }

    private void CloseStreamOnce()
    {
        if (Interlocked.Exchange(ref _streamClosed, 1) == 0)
        {
            try { _stream.Close(); } catch { }
        }
    }

    /// <summary>
    /// 非同步主迴圈。read loop 與 watchdog 共用一個 linked CancellationToken，
    /// 任一方觸發 cancel 都會關閉 stream 解開阻塞的 WinRT I/O，CloseStreamOnce() 確保只關一次。
    /// </summary>
    public async Task RunAsync(CancellationToken externalCt)
    {
        using var watchdogCts = new CancellationTokenSource();
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(externalCt, watchdogCts.Token);
        using var closeReg = linked.Token.Register(CloseStreamOnce);

        var watchdogTask = MonitorHeartbeatAsync(watchdogCts, linked.Token);
        Task inputTask = Task.CompletedTask;
        Task touchTask = Task.CompletedTask;
        var inputStarted = false;

        try
        {
            linked.Token.ThrowIfCancellationRequested();
            if (!_touchInjector.ReleaseInputs())
                throw new IOException("前一條連線的輸入狀態尚未放開，拒絕新輸入");
            _touchInjector.ResetAccessDenied();
            inputStarted = true;
            // Native injection is synchronous. Separate command and pointer workers keep touchpad responsive during text.
            inputTask = Task.Run(() => ProcessInputsAsync(linked), CancellationToken.None);
            touchTask = Task.Run(() => ProcessTouchesAsync(linked), CancellationToken.None);
            while (!linked.Token.IsCancellationRequested)
            {
                var frame = await SppFrame.ReadFromAsync(_stream, linked.Token).ConfigureAwait(false);
                linked.Token.ThrowIfCancellationRequested();
                Interlocked.Exchange(ref _lastReceiveAt, Stopwatch.GetTimestamp());
                await DispatchAsync(frame, linked.Token).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // 正常收尾：watchdog 超時 或 外部 shutdown
            if (watchdogCts.IsCancellationRequested && !externalCt.IsCancellationRequested)
                Logger.Warn("[Session] 心跳超時，主動斷線");
        }
        catch (Exception ex)
        {
            Logger.Info($"[Session] 連線結束: {ex.Message}");
        }
        finally
        {
            // Stop accepting work and close the transport before joining workers so blocked writes unblock.
            linked.Cancel();
            CloseStreamOnce();
            _inputs.Writer.TryComplete();
            _touches.Writer.TryComplete();
            try { await inputTask.ConfigureAwait(false); }
            catch (OperationCanceledException) { }
            catch (Exception ex) { Logger.Warn($"[Session] 輸入工作結束: {ex.Message}"); }
            try { await touchTask.ConfigureAwait(false); }
            catch (OperationCanceledException) { }
            catch (Exception ex) { Logger.Warn($"[Session] 觸控工作結束: {ex.Message}"); }
            try { watchdogCts.Cancel(); } catch { }
            try { await watchdogTask.ConfigureAwait(false); } catch { }
            try { if (inputStarted) _touchInjector.ReleaseAll(); }
            catch (Exception ex) { Logger.Warn($"[Session] 釋放輸入狀態失敗: {ex.Message}"); }
            if (_touchInjector.HasHeldInput)
                Logger.Warn("[Session] 輸入 UP 未被接受；保留原 peer 的按住狀態");
        }
    }

    // 11 秒沒收到任何 frame → cancel watchdogCts，主迴圈的 ReadAsync 立即拋 OperationCanceledException。
    // 不再用 System.Threading.Timer，所以不會有「Timer callback 與 finally 同時 Close stream」的 race。
    private async Task MonitorHeartbeatAsync(CancellationTokenSource watchdogCts, CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(_heartbeatInterval, ct).ConfigureAwait(false);
                // The phone keeps sending PING during injection, so silence is never expected.
                if (Stopwatch.GetElapsedTime(Interlocked.Read(ref _lastReceiveAt)) > _heartbeatTimeout)
                {
                    watchdogCts.Cancel();
                    return;
                }
            }
        }
        catch (OperationCanceledException) { /* 正常退出 */ }
    }

    private async Task DispatchAsync(SppFrame frame, CancellationToken ct)
    {
        if (!_isHandshakeComplete)
        {
            switch (frame.Type)
            {
                case SppFrameType.HELLO:
                    await HandleHelloAsync(frame, ct).ConfigureAwait(false);
                    return;
                case SppFrameType.PING:
                    // Answered by the reader, independent of queued input.
                    await SendAsync(new SppFrame(SppFrameType.PONG, Array.Empty<byte>()), ct).ConfigureAwait(false);
                    return;
                default:
                    throw new InvalidDataException($"Frame 0x{frame.Type:X2} received before HELLO");
            }
        }

        _staged.Expire();
        switch (frame.Type)
        {
            case SppFrameType.HELLO:
                throw new InvalidDataException("Repeated HELLO");

            case SppFrameType.PING:
                // Answered by the reader, independent of queued input.
                await SendAsync(new SppFrame(SppFrameType.PONG, Array.Empty<byte>()), ct).ConfigureAwait(false);
                break;

            case SppFrameType.TEXT:
                // v1 text has no receipt and is below the protocol baseline.
                throw new InvalidDataException("v1 TEXT is no longer supported");

            case SppFrameType.TEXT_BEGIN:
                _staged.Begin(frame.Payload);
                break;

            case SppFrameType.TEXT_CHUNK:
                _staged.Chunk(frame.Payload);
                break;

            case SppFrameType.TEXT_COMMIT:
                var (id, bytes) = _staged.Commit(frame.Payload);
                EnqueueInput(new InputWork(InputWorkKind.StagedText, bytes, id, Volatile.Read(ref _touchEnqueuedSeq)));
                break;

            case SppFrameType.TOUCH:
                EnqueueTouch(frame);
                break;

            case SppFrameType.KEY_ACTION:
                if (_staged.IsActive)
                    throw new InvalidDataException("Interleaved KEY_ACTION during active staged text");
                if (frame.Payload.Length != 7) throw new InvalidDataException("Invalid KEY_ACTION length");
                var actionId = BinaryPrimitives.ReadUInt32BigEndian(frame.Payload);
                var action = frame.Payload[4];
                var count = BinaryPrimitives.ReadUInt16BigEndian(frame.Payload.AsSpan(5));
                if (actionId == 0 || action is not (1 or 2) || count is < 1 or > 1024)
                    throw new InvalidDataException("Invalid KEY_ACTION payload");
                EnqueueInput(new InputWork(InputWorkKind.KeyAction, frame.Payload, actionId, Volatile.Read(ref _touchEnqueuedSeq)));
                break;

            case SppFrameType.CONTROL:
                EnqueueInput(new InputWork(InputWorkKind.Control, frame.Payload));
                break;

            case SppFrameType.PONG:
                break;

            default:
                Logger.Warn($"[Session] 未知 frame type: 0x{frame.Type:X2}");
                break;
        }
    }

    private void EnqueueInput(InputWork work)
    {
        var count = Interlocked.Increment(ref _pendingInputs);
        var bytes = Interlocked.Add(ref _pendingInputBytes, work.Payload.Length);
        if (count <= MaxPendingInputs && bytes <= MaxPendingInputBytes && _inputs.Writer.TryWrite(work))
            return;
        Interlocked.Decrement(ref _pendingInputs);
        Interlocked.Add(ref _pendingInputBytes, -work.Payload.Length);
        throw new IOException("Input queue capacity exceeded; retire session without replay");
    }

    private void EnqueueTouch(SppFrame frame)
    {
        var count = Interlocked.Increment(ref _pendingTouches);
        // Number the frame only once it is certain to be queued: a barrier must never wait
        // for a sequence that no worker will complete.
        if (count <= MaxPendingTouches && _touches.Writer.TryWrite(new TouchWork(_touchEnqueuedSeq + 1, frame)))
        {
            Volatile.Write(ref _touchEnqueuedSeq, _touchEnqueuedSeq + 1);
            return;
        }
        Interlocked.Decrement(ref _pendingTouches);
        // Under overload, losing relative movement only shortens the pointer travel. A button
        // transition, pinch begin/end or touch contact cannot be dropped without leaving held state.
        if (!IsDroppableMotion(frame.Payload))
            throw new IOException("Touch queue capacity exceeded; retire session without replay");
        var dropped = ++_droppedTouchMoves;
        var now = Environment.TickCount64;
        if (now - _lastTouchDropLogTick >= 2000)
        {
            _lastTouchDropLogTick = now;
            Logger.Warn($"[TOUCH] 觸控佇列已滿，丟棄純移動／滾輪封包（累計 {dropped} 筆），連線保留");
        }
    }

    // State 4 = relative move + wheel, 6 = horizontal wheel, 7 = high-res wheel, 9 = pinch update.
    // Anything else, including a malformed packet, is treated as a state change that must not be dropped.
    internal static bool IsDroppableMotion(byte[] payload)
    {
        if (payload.Length < 5) return false;
        int count = payload[4];
        if (count == 0 || payload.Length != 5 + count * 7) return false;
        for (var i = 0; i < count; i++)
        {
            if (payload[5 + i * 7 + 1] is not (4 or 6 or 7 or 9)) return false;
        }
        return true;
    }

    internal static TimeSpan StagedTimeoutForBytes(int payloadBytes)
    {
        var kb = (Math.Max(0, payloadBytes) + 1023L) / 1024L;
        var scaledMs = Math.Clamp(30_000L + kb * 1_100L,
            (long)MinStagedTextTimeout.TotalMilliseconds,
            (long)MaxStagedTextTimeout.TotalMilliseconds);
        return TimeSpan.FromMilliseconds(scaledMs);
    }

    private async Task WaitForTouchBarrierAsync(long barrier, CancellationToken ct)
    {
        Task pending;
        lock (_touchGate)
        {
            if (_touchCompletedSeq >= barrier) return;
            _touchBarrierTarget = barrier;
            _touchBarrierWaiter = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            pending = _touchBarrierWaiter.Task;
        }
        // Cancellation also covers a pointer worker that ended without reaching the barrier.
        await pending.WaitAsync(ct).ConfigureAwait(false);
    }

    private void CompleteTouch(long seq)
    {
        lock (_touchGate)
        {
            _touchCompletedSeq = seq;
            if (_touchBarrierWaiter == null || seq < _touchBarrierTarget) return;
            _touchBarrierWaiter.TrySetResult();
            _touchBarrierWaiter = null;
        }
    }

    private async Task ProcessTouchesAsync(CancellationTokenSource lifetime)
    {
        var ct = lifetime.Token;
        try
        {
            await foreach (var work in _touches.Reader.ReadAllAsync(ct).ConfigureAwait(false))
            {
                try
                {
                    ct.ThrowIfCancellationRequested();
                    try { _touchInjector.Inject(TouchPacket.Parse(work.Frame.Payload)); }
                    catch (Exception ex) { Logger.Error($"[TOUCH] 解析失敗: {ex.Message}"); }
                    if (_touchInjector.ConsumePointerAccessDenied())
                        await SendPointerFallbackNoticeIfDueAsync(ct).ConfigureAwait(false);
                }
                catch
                {
                    lifetime.Cancel();
                    throw;
                }
                finally
                {
                    Interlocked.Decrement(ref _pendingTouches);
                    CompleteTouch(work.Seq);
                }
            }
        }
        catch
        {
            lifetime.Cancel();
            throw;
        }
    }

    private async Task ProcessInputsAsync(CancellationTokenSource lifetime)
    {
        var ct = lifetime.Token;
        try
        {
            await foreach (var work in _inputs.Reader.ReadAllAsync(ct).ConfigureAwait(false))
            {
                try
                {
                    ct.ThrowIfCancellationRequested();
                    switch (work.Kind)
                    {
                        case InputWorkKind.StagedText:
                            if (work.TouchBarrier > 0)
                                await WaitForTouchBarrierAsync(work.TouchBarrier, ct).ConfigureAwait(false);
                            byte status = 0;
                            var notifyUipiPointer = false;
                            using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct))
                            {
                                deadline.CancelAfter(StagedTimeoutForBytes(work.Payload.Length));
                                try { InjectText(work.Payload, deadline.Token); }
                                catch (TextContentRejectedException)
                                {
                                    status = 1; // Complete, valid UTF-8, but no native input was attempted.
                                    Logger.Warn("[TEXT] 內容在注入前拒絕；回覆具 ID 的失敗結果，保留連線");
                                }
                                catch (InputBlockedBeforeInjectionException ex)
                                {
                                    status = 1; // Target rejected before accepting any native event (e.g. UIPI).
                                    notifyUipiPointer = ex.NativeErrorCode == 5;
                                    Logger.Warn($"[TEXT] 目標視窗在注入前拒收輸入 ({ex.NativeErrorCode})；回覆 status 1，保留連線");
                                }
                            }
                            ct.ThrowIfCancellationRequested();
                            if (work.TransactionId is uint id)
                                await SendTransactionResultAsync(SppFrameType.TEXT_RESULT, id, status, ct).ConfigureAwait(false);
                            if (notifyUipiPointer)
                                await SendPointerFallbackNoticeIfDueAsync(ct).ConfigureAwait(false);
                            break;
                        case InputWorkKind.Control:
                            HandleControl(work.Payload);
                            break;
                        case InputWorkKind.KeyAction:
                            if (work.TouchBarrier > 0)
                                await WaitForTouchBarrierAsync(work.TouchBarrier, ct).ConfigureAwait(false);
                            byte keyStatus = 0;
                            var notifyUipiKeyPointer = false;
                            using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct))
                            {
                                deadline.CancelAfter(TimeSpan.FromSeconds(15));
                                var count = BinaryPrimitives.ReadUInt16BigEndian(work.Payload.AsSpan(5));
                                try { _nativeInput.InjectEditKey(work.Payload[4], count, deadline.Token); }
                                catch (InputBlockedBeforeInjectionException ex)
                                {
                                    keyStatus = 1; // Target rejected before accepting any native event (e.g. UIPI).
                                    notifyUipiKeyPointer = ex.NativeErrorCode == 5;
                                    Logger.Warn($"[KEY_ACTION] 目標視窗在注入前拒收編輯鍵 ({ex.NativeErrorCode})；回覆 status 1，保留連線");
                                }
                            }
                            ct.ThrowIfCancellationRequested();
                            if (work.TransactionId is uint keyActionId)
                                await SendTransactionResultAsync(SppFrameType.KEY_ACTION_RESULT, keyActionId, keyStatus, ct).ConfigureAwait(false);
                            if (notifyUipiKeyPointer)
                                await SendPointerFallbackNoticeIfDueAsync(ct).ConfigureAwait(false);
                            break;
                    }
                }
                catch
                {
                    lifetime.Cancel(); // Invalidate admission before the session retires.
                    throw;
                }
                finally
                {
                    Interlocked.Decrement(ref _pendingInputs);
                    Interlocked.Add(ref _pendingInputBytes, -work.Payload.Length);
                }
            }
        }
        catch
        {
            lifetime.Cancel(); // Unblock the independent reader on injection/write failure.
            throw;
        }
    }

    private Task SendPointerFallbackNoticeIfDueAsync(CancellationToken ct)
    {
        var now = Environment.TickCount64;
        while (true)
        {
            var prev = Volatile.Read(ref _lastPointerFallbackSentTick);
            if (now - prev < 400) return Task.CompletedTask;
            if (Interlocked.CompareExchange(ref _lastPointerFallbackSentTick, now, prev) == prev)
                return SendAsync(new SppFrame(SppFrameType.CONTROL, "pointer_fallback:hid"u8.ToArray()), ct);
        }
    }

    private Task SendTransactionResultAsync(byte type, uint id, byte status, CancellationToken ct)
    {
        var result = new byte[5];
        BinaryPrimitives.WriteUInt32BigEndian(result, id);
        result[4] = status;
        return SendAsync(new SppFrame(type, result), ct);
    }

    private async Task HandleHelloAsync(SppFrame frame, CancellationToken ct)
    {
        if (_isHandshakeComplete) throw new InvalidDataException("Repeated HELLO");
        if (frame.Payload.Length < 3) throw new InvalidDataException("HELLO is too short");
        byte major = frame.Payload[0];
        byte minor = frame.Payload[1];
        int nameLen = frame.Payload[2];
        if (major != 1 || minor != 0)
            throw new InvalidDataException($"Unsupported HELLO protocol v{major}.{minor}");
        if (nameLen > 64 || frame.Payload.Length != 3 + nameLen)
            throw new InvalidDataException("Invalid HELLO device name length");
        string deviceName = nameLen > 0
            ? new UTF8Encoding(false, true).GetString(frame.Payload, 3, nameLen)
            : "(unknown)";
        Logger.Info($"[HELLO] App v{major}.{minor} 來自 {deviceName}");

        // 回 WELCOME：[major=1, minor=0, cap_hi, cap_lo, maxRecv_hi, maxRecv_lo]
        // Baseline bit0 text, bit5 staged text. Host bits: 1 mouse/touch, 2 scroll, 3 pinch, 6 heartbeat
        // during text, 7 definite rejection, 8 media, 11 edit keys, 12 fine scroll (retired bits 4, 9, 10 stay 0).
        // bit 3 (pinchZoom) requires InitializeTouchInjection; mouse movement/buttons/scroll still work via SendInput.
        // maxRecv (u16, big-endian)：對端送來 frame 的最大 payload。
        ushort caps = _touchInjector.IsTouchInjectionReady ? (ushort)0x19EF : (ushort)0x19E7;
        ushort maxRecv = (ushort)SppFrame.MaxPayloadSize;
        var payload = new byte[]
        {
            1, 0,
            (byte)((caps >> 8) & 0xFF),
            (byte)(caps & 0xFF),
            (byte)((maxRecv >> 8) & 0xFF),
            (byte)(maxRecv & 0xFF),
        };
        await SendAsync(new SppFrame(SppFrameType.WELCOME, payload), ct).ConfigureAwait(false);
        _isHandshakeComplete = true;
        Logger.Info("[WELCOME] 已回傳，握手完成");
    }

    private void InjectText(byte[] bytes, CancellationToken ct)
    {
        var requested = new UTF8Encoding(false, true).GetString(bytes);
        var text = SanitizeTextForInjection(requested);
        if (text.Length == 0 || text != requested)
            throw new TextContentRejectedException();
        _nativeInput.InjectText(text, ct);
    }

    // TEXT frame 注入是 SendInput KEYEVENTF_UNICODE，內容直接打到目前焦點視窗。
    // 必須在這層擋掉控制 / 格式類字元——它們會被多數 App 視為「按鍵動作」或被用來視覺欺瞞：
    //   \r (U+000D) → 多數對話框視為 Enter（按下確定 / 送出表單）
    //   \t (U+0009) → Tab（跳焦點到下一控制項）
    //   \x1B       → ESC（關閉視窗 / 取消）
    //   \x00       → 字串截斷 / 觸發某些 App 解析 bug
    //   U+2028/2029 → Unicode 行/段分隔符，多數 App 視同換行送出
    //   U+202A–202E → BiDi override，可用來反轉視覺順序做釣魚 (Trojan Source)
    //   U+200E/200F / U+200B / U+FEFF → 不可見格式字元，可藏在訊息中欺瞞使用者
    // 依 Unicode scalar 分類 Cc / Cf / Zl / Zp，不能逐個 UTF-16 char 放過補充平面 Cf。
    // LF、ZWNJ／ZWJ 及 emoji tag U+E0020–E007F 為明確例外；變體選擇符屬 Mn，原樣保留。
    // 呼叫端在內容改變時整筆拒絕，絕不注入過濾後的部分文字。
    //
    // 長度只由 SppFrame 的 16 KB UTF-8 payload 上限限制，不再對合法 frame 二次截斷。
    //
    // Fast-path：絕大多數合法輸入沒有任何要過濾的字元，先掃一遍若全乾淨就直接 return
    // 原字串，省下 StringBuilder 配置與一次完整 copy。
    //
    internal static string SanitizeTextForInjection(string input)
    {
        if (string.IsNullOrEmpty(input)) return string.Empty;

        // Fast-path：先掃一遍，乾淨就原樣返回。
        bool needsClean = false;
        foreach (var c in input.EnumerateRunes())
        {
            if (IsDisallowedForInjection(c)) { needsClean = true; break; }
        }
        if (!needsClean) return input;

        var sb = new StringBuilder(input.Length);
        int dropped = 0;
        foreach (var c in input.EnumerateRunes())
        {
            if (IsDisallowedForInjection(c)) dropped++;
            else sb.Append(c.ToString());
        }
        if (dropped > 0) Logger.Warn($"[TEXT] 含 {dropped} 個不支援的控制/格式字元，整筆拒絕");
        return sb.ToString();
    }

    private static bool IsDisallowedForInjection(Rune c)
    {
        var value = c.Value;
        if (value == '\n') return false; // 白名單：合法多行
        // ASCII fast-path：英數常見輸入直接判斷，省掉 GetUnicodeCategory 呼叫成本。
        // 0x20-0x7E 全放行；0x00-0x1F（除 \n 上面已放行）全擋；0x7F (DEL) 走慢路。
        if (value < 0x20) return true;
        if (value < 0x7F) return false;

        var cat = Rune.GetUnicodeCategory(c);
        if (cat == UnicodeCategory.Control
            || cat == UnicodeCategory.LineSeparator
            || cat == UnicodeCategory.ParagraphSeparator)
            return true;
        if (cat == UnicodeCategory.Format)
        {
            // 這是遙控注入的保守內容契約，不代表其他 Cf 在一般文書都沒有合法用途。
            // 額外允許 emoji tag 序列；補充平面的其他 Cf 與 BMP 使用同一分類規則。
            return value switch
            {
                0x200C or 0x200D => false,
                >= 0xE0020 and <= 0xE007F => false,
                _ => true,
            };
        }
        return false;
    }

    private void HandleControl(byte[] payload)
    {
        var s = Encoding.UTF8.GetString(payload);
        var idx = s.IndexOf(':');
        if (idx <= 0) { Logger.Warn($"[CONTROL] 格式錯誤: {s}"); return; }
        var key = s[..idx];
        var value = s[(idx + 1)..];
        Logger.Info($"[CONTROL] {key}={Truncate(value, 60)}");

        switch (key)
        {
            // PTP 模式描述符無 Consumer collection、鍵盤頁音量在 Windows 不可靠，
            // 音量/媒體鍵由手機經 SPP 送來、這裡 SendInput 注入（白名單見 MediaKeyInjector）。
            case "media_key":
                _nativeInput.TapMediaKey(value);
                break;
        }
    }

    private async Task SendAsync(SppFrame frame, CancellationToken ct)
    {
        // Reader heartbeat and input results share one frame writer; bytes cannot interleave.
        var bytes = frame.ToBytes();
        using var writeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        writeCts.CancelAfter(_writeTimeout);
        var writeToken = writeCts.Token;

        var gateAcquired = false;
        try
        {
            await _writeGate.WaitAsync(writeToken).ConfigureAwait(false);
            gateAcquired = true;
            using var closeReg = writeToken.Register(CloseStreamOnce);
            await WaitWithTimeoutAsync(_stream.WriteAsync(bytes.AsMemory(), writeToken).AsTask(), writeToken)
                .ConfigureAwait(false);
            await WaitWithTimeoutAsync(_stream.FlushAsync(writeToken), writeToken)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested && writeCts.IsCancellationRequested)
        {
            CloseStreamOnce();
            throw new TimeoutException($"SPP write timed out after {_writeTimeout.TotalSeconds:0.#}s");
        }
        finally
        {
            if (gateAcquired) _writeGate.Release();
        }
    }

    private static async Task WaitWithTimeoutAsync(Task task, CancellationToken token)
    {
        try
        {
            await task.WaitAsync(token).ConfigureAwait(false);
        }
        catch
        {
            _ = task.ContinueWith(static t => _ = t.Exception, CancellationToken.None,
                TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
                TaskScheduler.Default);
            throw;
        }
    }

    private static string Truncate(string s, int max) =>
        s.Length <= max ? s : s[..max] + "…";
}
