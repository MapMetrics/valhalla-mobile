package com.valhalla.valhalla.traffic

/**
 * Result of [TrafficTarMerger.mergeDeltas].
 *
 * @property applied Number of edges actually written to the on-device tar.
 * @property skippedNoTile Number of deltas dropped because their tile path does not exist in the
 *   local pack's `traffic.tar` (pack scope changed, user is not in that tile, etc.). Per spec:
 *   "drop silently".
 * @property skippedBadOffset Number of deltas dropped because the decoded `edge_idx` is past the
 *   tile's record count (sized at build time on the VM). Indicates a topology drift between
 *   server-side master tar and the on-device pack — caller should consider triggering a full pack
 *   refresh.
 * @property durationMs Wall-clock time the merge took, including tar header indexing on first call
 *   (cache miss) but excluding I/O wait on `fsync`.
 */
data class MergeResult(
    val applied: Int,
    val skippedNoTile: Int,
    val skippedBadOffset: Int,
    val durationMs: Long,
)
