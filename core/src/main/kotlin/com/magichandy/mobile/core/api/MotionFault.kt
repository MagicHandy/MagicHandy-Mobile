package com.magichandy.mobile.core.api

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** Reason the engine ended a run. A fault is separate from acknowledgement of the ensuing Stop. */
@Serializable
public enum class MotionFaultKind {
    Starved,
    DevicePaused,
    DeviceStopped,
    DeviceUnavailable,
    DeliveryUncertain,
    MotionRejected,
    /** Intiface explicitly removed the selected device from its active session. */
    IntifaceDeviceRemoved,
    /** The bridge socket or keepalive failed. Device state remains unverified. */
    IntifaceSessionFailed,
}

/** Redacted evidence from one faulted run, retained independently of subsequent Stop receipts. */
@Serializable
public data class MotionFault(
    public val at: Instant,
    public val kind: MotionFaultKind,
    public val routes: List<ConnectionKind>,
    public val episode: Long,
    public val confirmed: Int,
    public val unconfirmed: Int,
    public val pending: Int,
    /** Previous accepted buffer time remaining when the last refill arrived, if measured. */
    public val marginMillis: Long? = null,
    /** Last fully accepted point on the stream clock. */
    public val acceptedTailMillis: Long? = null,
    /** Remaining queued motion when the engine ended this run. Negative values indicate a gap. */
    public val remainingAtStopMillis: Long? = null,
    /** Last sixteen accepted batch arrivals from the faulted stream, oldest first. */
    public val arrivals: List<RefillSample> = emptyList(),
)

/** One accepted refill on the stream clock, including the delay for an edit to reach playback. */
@Serializable
public data class RefillSample(
    public val tailMillis: Long,
    public val previousMarginMillis: Long?,
    public val points: Int,
    public val editAcceptedAfterMillis: Long? = null,
    public val editPlaysAfterMillis: Long? = null,
)
