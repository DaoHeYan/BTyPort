namespace BTyPortHelper.App;

/// <summary>
/// Tracks OS suspend/resume notifications and coalesces duplicate events belonging to the same wake
/// (for example PBT_APMRESUMEAUTOMATIC, PBT_APMRESUMESUSPEND and PowerModes.Resume arriving together),
/// while letting back-to-back sleep cycles rebuild even if they are less than 30 seconds apart.
/// </summary>
internal sealed class ResumeEvidence
{
    private const long DuplicateWakeWindowMs = 5_000;

    private readonly Func<long> _nowMs;
    private readonly object _gate = new();
    private bool _suspendedInCycle;
    private long? _lastWakeMs;

    internal ResumeEvidence(Func<long>? nowMs = null)
    {
        _nowMs = nowMs ?? (() => Environment.TickCount64);
    }

    internal void OnSuspended()
    {
        lock (_gate)
        {
            _suspendedInCycle = true;
        }
    }

    internal bool OnResumed()
    {
        lock (_gate)
        {
            var now = _nowMs();
            if (_suspendedInCycle)
            {
                _suspendedInCycle = false;
                _lastWakeMs = now;
                return true;
            }
            if (_lastWakeMs is long last && now - last < DuplicateWakeWindowMs) return false;
            _lastWakeMs = now;
            return true;
        }
    }
}
