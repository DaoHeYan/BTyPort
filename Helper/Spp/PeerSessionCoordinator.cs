using System.Runtime.ExceptionServices;
using BTyPortHelper.Inject;

namespace BTyPortHelper.Spp;

/// <summary>One peer's replacement waits for its predecessor's complete input/resource cleanup.</summary>
internal sealed class PeerSessionCoordinator
{
    private readonly INativeInput _nativeInput;
    private readonly object _gate = new();
    private readonly Dictionary<string, Entry> _current = new(StringComparer.OrdinalIgnoreCase);
    // Keep only failed input releases after a peer disconnects; clean peers leave no entry.
    private readonly Dictionary<string, TouchInjector> _unreleased = new(StringComparer.OrdinalIgnoreCase);
    private int _activeCount;
    private long _nextSequence;

    internal PeerSessionCoordinator(INativeInput nativeInput)
        => _nativeInput = nativeInput;

    internal int ActiveCount { get { lock (_gate) return _activeCount; } }

    internal string? LatestActivePeer
    {
        get
        {
            lock (_gate)
            {
                string? latestPeer = null;
                long latestSeq = long.MinValue;
                foreach (var kv in _current)
                {
                    if (kv.Value.Sequence > latestSeq)
                    {
                        latestSeq = kv.Value.Sequence;
                        latestPeer = kv.Key;
                    }
                }
                return latestPeer;
            }
        }
    }

    internal bool Disconnect(string peer)
    {
        Entry? current;
        lock (_gate)
        {
            if (!_current.TryGetValue(peer, out current))
                return false;
        }
        current.Cancel();
        return true;
    }

    // Register before scheduling: thread-pool order must not decide which socket is newest.
    // The body still runs with an already-cancelled token so it can dispose its owned socket.
    internal Task RunAsync(string peer, Func<CancellationToken, TouchInjector, Task> body,
        CancellationToken shutdown)
    {
        Entry entry;
        Entry? previous;
        lock (_gate)
        {
            _current.TryGetValue(peer, out previous);
            _unreleased.Remove(peer, out var retained);
            entry = new Entry(shutdown, previous?.Input ?? retained ?? new TouchInjector(_nativeInput), ++_nextSequence);
            _current[peer] = entry;
            _activeCount++;
        }
        return ExecuteAsync(peer, entry, previous, body);
    }

    private async Task ExecuteAsync(string peer, Entry entry, Entry? previous,
        Func<CancellationToken, TouchInjector, Task> body)
    {
        try
        {
            if (previous != null)
            {
                ExceptionDispatchInfo? cancellationFailure = null;
                try { previous.Cancel(); }
                catch (AggregateException ex) { cancellationFailure = ExceptionDispatchInfo.Capture(ex); }
                // Cancellation is a request; only the body's return proves cleanup completed.
                await previous.Finished.Task.ConfigureAwait(false);
                cancellationFailure?.Throw();
            }
            await Task.Run(() => body(entry.Cancellation.Token, entry.Input)).ConfigureAwait(false);
        }
        finally
        {
            lock (_gate)
            {
                if (_current.TryGetValue(peer, out var current) && ReferenceEquals(current, entry))
                {
                    _current.Remove(peer);
                    if (entry.Input.HasHeldInput) _unreleased[peer] = entry.Input;
                }
                _activeCount--;
            }
            entry.Finished.TrySetResult();
            entry.Cancellation.Dispose();
        }
    }

    private sealed class Entry(CancellationToken shutdown, TouchInjector input, long sequence)
    {
        internal readonly TouchInjector Input = input;
        internal readonly long Sequence = sequence;
        internal readonly CancellationTokenSource Cancellation = CancellationTokenSource.CreateLinkedTokenSource(shutdown);
        internal readonly TaskCompletionSource Finished = new(TaskCreationOptions.RunContinuationsAsynchronously);

        internal void Cancel()
        {
            try { Cancellation.Cancel(); }
            catch (ObjectDisposedException) when (Finished.Task.IsCompleted)
            {
                // A captured predecessor can finish and dispose before replacement requests cancellation.
            }
        }
    }
}
