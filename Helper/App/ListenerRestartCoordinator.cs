namespace BTyPortHelper.App;

// Publish ownership before queuing. A newer request cancels both queued and active work,
// but may enter the platform only after the preceding body has actually returned.
internal sealed class ListenerRestartCoordinator
{
    private readonly object _gate = new();
    private readonly SemaphoreSlim _serial = new(1, 1);
    private CancellationTokenSource? _latest;

    internal async Task RunAsync(Func<CancellationToken, Task> body, CancellationToken shutdown)
    {
        var request = CancellationTokenSource.CreateLinkedTokenSource(shutdown);
        var entered = false;
        try
        {
            request.Token.ThrowIfCancellationRequested();
            lock (_gate)
            {
                var previous = _latest;
                _latest = request;
                // Cancellation and disposal use the same gate; never cancel a disposed CTS.
                previous?.Cancel();
            }
            await _serial.WaitAsync(request.Token).ConfigureAwait(false);
            entered = true;
            request.Token.ThrowIfCancellationRequested();
            await body(request.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (request.IsCancellationRequested)
        {
            // Superseded or shut down. No platform work for a cancelled queued request.
        }
        finally
        {
            if (entered) _serial.Release();
            lock (_gate)
            {
                if (ReferenceEquals(_latest, request)) _latest = null;
                request.Dispose();
            }
        }
    }
}
