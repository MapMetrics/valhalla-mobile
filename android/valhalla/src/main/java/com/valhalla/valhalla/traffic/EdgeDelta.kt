package com.valhalla.valhalla.traffic

/**
 * A single edge-level traffic delta as returned by the MapMetrics `/traffic/delta` endpoint.
 *
 * @property graphId Valhalla 64-bit GraphId. JSON returns this as a decimal string (BigInt-safe),
 *   the caller must parse it to [ULong] before constructing this delta. Encodes `(level, tile_id,
 *   edge_idx)`.
 * @property speedKmh Live speed for the entire edge in km/h. `0` is treated as "unknown / closed"
 *   (matches the spec — server emits `0` for closures). Values above 350 are clamped during
 *   encoding to fit the 7-bit slot.
 * @property closed Whether this edge is currently closed/blocked. Sets the `has_incidents` bit in
 *   the TrafficSpeed record. The server-side `c` field in JSON maps directly to this; default
 *   `false`.
 */
data class EdgeDelta(
    val graphId: ULong,
    val speedKmh: Int,
    val closed: Boolean = false,
)
