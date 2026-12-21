package io.github.daoheyan.btyport.receiver.ime

/**
 * Result of one committed staged text delivery attempt.
 *
 * [ACCEPTED] only means that the current [android.view.inputmethod.InputConnection]
 * returned true from commitText. It is not an end-to-end acknowledgement that the
 * target application persisted or submitted the text.
 */
enum class DeliveryResult {
    ACCEPTED,
    INVALID_TEXT,
    TEXT_TOO_LONG,
    BRIDGE_UNAVAILABLE,
    NO_ACTIVE_EDITOR,
    UNSUPPORTED_EDITOR,
    DEVICE_NOT_INTERACTIVE,
    DEVICE_LOCKED,
    SENSITIVE_FIELD,
    NEWLINE_NOT_ALLOWED,
    STALE_EDITOR,
    INPUT_CONNECTION_UNAVAILABLE,
    INPUT_CONNECTION_REJECTED,
    DELIVERY_TIMEOUT,
    DELIVERY_INDETERMINATE,
    DELIVERY_INTERRUPTED,
    ;

    /**
     * True when commitText was never reached, so nothing can have been typed. The two
     * exceptions follow a claimed commit: it may have run, or run partly, after all.
     */
    val definitelyNotTyped: Boolean
        get() = this != ACCEPTED && this != DELIVERY_INDETERMINATE && this != INPUT_CONNECTION_REJECTED
}
