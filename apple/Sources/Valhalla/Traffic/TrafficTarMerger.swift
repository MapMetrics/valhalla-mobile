import Foundation

/// Live-traffic delta record. Mirrors `EdgeDelta` on the Android side
/// (`com.valhalla.valhalla.traffic.EdgeDelta`).
///
/// - Parameters:
///   - graphId: Valhalla 64-bit GraphId. JSON returns this as a decimal
///     string for BigInt safety; the caller parses it to `UInt64` before
///     constructing this delta.
///   - speedKmh: Live speed for the entire edge in km/h. `0` is treated as
///     unknown / closed. Values above 350 are clamped at encode time.
///   - closed: Whether this edge is currently closed/blocked. Sets the
///     `has_incidents` bit in the TrafficSpeed record.
public struct EdgeDelta: Equatable, Hashable {
    public let graphId: UInt64
    public let speedKmh: Int
    public let closed: Bool

    public init(graphId: UInt64, speedKmh: Int, closed: Bool = false) {
        self.graphId = graphId
        self.speedKmh = speedKmh
        self.closed = closed
    }
}

/// Result of `TrafficTarMerger.mergeDeltas`. Mirrors `MergeResult` on
/// the Android side.
public struct MergeResult: Equatable {
    public let applied: Int
    public let skippedNoTile: Int
    public let skippedBadOffset: Int
    public let durationMs: Int64

    public init(applied: Int, skippedNoTile: Int, skippedBadOffset: Int, durationMs: Int64) {
        self.applied = applied
        self.skippedNoTile = skippedNoTile
        self.skippedBadOffset = skippedBadOffset
        self.durationMs = durationMs
    }
}

/// Errors thrown by ``TrafficTarMerger``.
public enum TrafficTarMergerError: Error {
    /// iOS implementation is pending. The Android side ships in
    /// `valhalla-mobile:0.5.2-mm.1`; iOS depends on the upstream Swift
    /// xcframework rebuild from this fork (the same blocker as the
    /// `trace_attributes` work — see project memory note).
    case unsupportedOnIOS
}

/// Applies live-traffic deltas from the MapMetrics `/traffic/delta` endpoint
/// to an on-device `traffic.tar`.
///
/// **iOS status: PLACEHOLDER.** This file exposes the public API surface
/// (`EdgeDelta`, `MergeResult`, `mergeDeltas(...)`) so call sites can be
/// written cross-platform, but the implementation throws
/// ``TrafficTarMergerError/unsupportedOnIOS`` until the xcframework is
/// rebuilt off this branch.
///
/// Reference implementation: see the Android side at
/// `android/valhalla/src/main/java/com/valhalla/valhalla/traffic/TrafficTarMerger.kt`
/// — that's the canonical implementation; this Swift version just needs to
/// port the same pure-stdlib logic.
public enum TrafficTarMerger {
    /// **NOT YET IMPLEMENTED on iOS.** Always throws
    /// ``TrafficTarMergerError/unsupportedOnIOS``.
    ///
    /// - Parameters:
    ///   - trafficTarPath: Absolute path to the local pack's `traffic.tar`.
    ///   - deltas: Edge deltas to merge.
    /// - Returns: A `MergeResult` (never returns in this stub).
    /// - Throws: ``TrafficTarMergerError/unsupportedOnIOS`` always.
    public static func mergeDeltas(
        trafficTarPath: String,
        deltas: [EdgeDelta]
    ) throws -> MergeResult {
        throw TrafficTarMergerError.unsupportedOnIOS
    }

    /// Drops the cached tar index for `trafficTarPath`. No-op on iOS today;
    /// kept for API parity with Android.
    public static func invalidateCache(trafficTarPath: String) {
        // No-op until iOS implementation lands.
    }
}
