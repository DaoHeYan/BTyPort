namespace BTyPortHelper.Inject;

internal readonly record struct MouseButtonChange(bool IsLeft, bool IsDown);

// One peer's sessions use this state serially, behind PeerSessionCoordinator's cleanup barrier.
// Only accepted native transitions change ownership; a failed UP survives socket replacement.
internal sealed class MouseButtonState
{
    private bool _leftDown;
    private bool _rightDown;
    internal bool HasHeldButtons => _leftDown || _rightDown;

    internal bool Update(bool leftDown, bool rightDown,
        Func<IReadOnlyList<MouseButtonChange>, uint> send)
    {
        var changes = new List<MouseButtonChange>(2);
        if (leftDown != _leftDown) changes.Add(new(true, leftDown));
        if (rightDown != _rightDown) changes.Add(new(false, rightDown));
        if (changes.Count == 0) return true;

        var accepted = Math.Min((int)send(changes), changes.Count);
        for (var i = 0; i < accepted; i++)
        {
            var change = changes[i];
            if (change.IsLeft) _leftDown = change.IsDown;
            else _rightDown = change.IsDown;
        }
        return accepted == changes.Count;
    }
}
