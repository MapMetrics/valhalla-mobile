package com.valhalla.valhalla.traffic

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Applies live-traffic deltas from the MapMetrics `/traffic/delta` endpoint to an on-device
 * `traffic.tar` produced by `valhalla_build_extract --with-traffic` (or sliced from the regional VM
 * master).
 *
 * The on-device `traffic.tar` is the same TrafficSpeed binary format as the VM master, just with a
 * per-pack subset of tiles. Valhalla mmap-reads it for ETA computation, so writes here become
 * visible to the routing engine immediately after `fsync`.
 *
 * Reference implementation: `vm-source/apply-traffic.js` on the VM.
 *
 * Thread-safety: each [mergeDeltas] call acquires an exclusive `FileChannel.lock()` on the target
 * file, so concurrent callers (e.g. the Flutter app's poll task and a background prefetch service)
 * serialize at the OS level. The tar entry index is cached in-process per file path.
 *
 * Format reference (`valhalla/baldr/traffictile.h`):
 * ```
 * Tile entry payload =
 *   TrafficTileHeader (32 bytes; 24 documented + 8 padding):
 *     uint64 tile_id
 *     uint64 last_update           (POSIX seconds, LE)
 *     uint32 directed_edge_count
 *     uint32 traffic_tile_version  (currently 3)
 *     uint64 reserved/padding
 *   + N x TrafficSpeed (8 bytes each, packed bit fields, LE):
 *     bits  0..6   overall_encoded_speed   (km/h / 5; 0 = unknown)
 *     bits  7..13  encoded_speed1
 *     bits 14..20  encoded_speed2
 *     bits 21..27  encoded_speed3
 *     bits 28..35  breakpoint1             (0..255 = position along edge)
 *     bits 36..43  breakpoint2
 *     bits 44..49  congestion1             (0..63; 0 = unknown)
 *     bits 50..55  congestion2
 *     bits 56..61  congestion3
 *     bit  62      has_incidents
 *     bit  63      spare
 * ```
 *
 * GraphId encoding (LE uint64):
 * ```
 *   bits  0..2   level    (3 bits)
 *   bits  3..24  tile_id  (22 bits)
 *   bits 25..45  edge_idx (21 bits)
 * ```
 */
object TrafficTarMerger {

  private data class TarEntry(val dataOffset: Long, val size: Long)

  /** path -> (entry-name -> TarEntry); refreshed when the file mtime changes. */
  private data class CachedIndex(val mtime: Long, val entries: Map<String, TarEntry>)

  private val indexCache = ConcurrentHashMap<String, CachedIndex>()

  /**
   * Apply a list of edge deltas to the on-device `traffic.tar` in-place.
   *
   * @param trafficTarPath Absolute path to the local pack's `traffic.tar`.
   * @param deltas Deltas to apply. Empty list returns a zero-result quickly.
   * @return [MergeResult] with applied / skipped counters + wall-clock time.
   * @throws java.io.FileNotFoundException if `trafficTarPath` is missing.
   * @throws IOException on tar header parse failure or I/O error.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun mergeDeltas(trafficTarPath: String, deltas: List<EdgeDelta>): MergeResult {
    val started = System.currentTimeMillis()
    val file = File(trafficTarPath)
    if (!file.exists()) throw java.io.FileNotFoundException(trafficTarPath)

    if (deltas.isEmpty()) {
      return MergeResult(0, 0, 0, System.currentTimeMillis() - started)
    }

    var applied = 0
    var skippedNoTile = 0
    var skippedBadOffset = 0

    RandomAccessFile(file, "rw").use { raf ->
      val channel = raf.channel
      channel.lock().use { _ ->
        val index = getOrBuildIndex(file, raf)
        val touchedTiles = HashSet<String>()
        val recordBuf = ByteArray(8)

        for (delta in deltas) {
          val gid = delta.graphId
          val level = (gid and 0x7uL).toInt()
          val tileId = ((gid shr 3) and 0x3FFFFFuL).toInt()
          val edgeIdx = ((gid shr 25) and 0x1FFFFFuL).toLong()

          val name = tilePath(level, tileId)
          val entry = index[name]
          if (entry == null) {
            skippedNoTile++
            continue
          }
          val recordOffset = entry.dataOffset + 32L + edgeIdx * 8L
          if (recordOffset + 8L > entry.dataOffset + entry.size) {
            skippedBadOffset++
            continue
          }

          val encoded = encodeTrafficSpeed(delta.speedKmh, delta.closed)
          ByteBuffer.wrap(recordBuf).order(ByteOrder.LITTLE_ENDIAN).putLong(0, encoded)
          raf.seek(recordOffset)
          raf.write(recordBuf)
          applied++
          touchedTiles.add(name)
        }

        // Bump last_update timestamp on every touched tile so Valhalla
        // sees fresh data via the tile's header field.
        if (touchedTiles.isNotEmpty()) {
          val tsBuf = ByteArray(8)
          val now = System.currentTimeMillis() / 1000L
          ByteBuffer.wrap(tsBuf).order(ByteOrder.LITTLE_ENDIAN).putLong(0, now)
          for (name in touchedTiles) {
            val e = index[name] ?: continue
            // last_update is 8 bytes after tile_id (offset 8 in
            // the tile header).
            raf.seek(e.dataOffset + 8L)
            raf.write(tsBuf)
          }
        }

        // fsync so Valhalla's mmap sees the writes on the next read.
        channel.force(false)
      }
    }

    return MergeResult(
        applied = applied,
        skippedNoTile = skippedNoTile,
        skippedBadOffset = skippedBadOffset,
        durationMs = System.currentTimeMillis() - started,
    )
  }

  /**
   * Drops the cached tar index for [trafficTarPath]. Call after the Flutter side replaces the file
   * via a full pack re-download so the next [mergeDeltas] re-scans the new file's headers.
   *
   * Not strictly required: the cache also auto-invalidates when the file's mtime changes, but a
   * full-pack refresh might land mid-merge with the same mtime granularity (1 s on most FSes), so
   * calling this explicitly after a refresh is the safe path.
   */
  @JvmStatic
  fun invalidateCache(trafficTarPath: String) {
    indexCache.remove(trafficTarPath)
  }

  // ------------------------------------------------------------------------
  // Tar index
  // ------------------------------------------------------------------------

  private fun getOrBuildIndex(file: File, raf: RandomAccessFile): Map<String, TarEntry> {
    val path = file.absolutePath
    val mtime = file.lastModified()
    indexCache[path]?.let { if (it.mtime == mtime) return it.entries }

    val entries = scanTarEntries(raf, file.length())
    indexCache[path] = CachedIndex(mtime, entries)
    return entries
  }

  /**
   * Walks the POSIX ustar header chain once and builds a path -> TarEntry map. Only entries ending
   * in `.gph` are recorded; the rest (POSIX long filename headers, etc.) are skipped but their data
   * span is still advanced over.
   */
  private fun scanTarEntries(raf: RandomAccessFile, fileSize: Long): Map<String, TarEntry> {
    val out = HashMap<String, TarEntry>(2048)
    val header = ByteArray(512)
    var pos = 0L
    while (pos + 512L <= fileSize) {
      raf.seek(pos)
      val n = raf.read(header)
      if (n < 512) break
      // End-of-archive marker: two consecutive zero blocks. Detect a
      // single zero header and stop — partial empty headers shouldn't
      // appear in well-formed Valhalla tars.
      if (header[0].toInt() == 0) break

      // name: bytes 0..99
      var name = readCString(header, 0, 100)
      // ustar magic at offset 257..261 == "ustar"
      if (header[257].toInt().toChar() == 'u') {
        val prefix = readCString(header, 345, 155)
        if (prefix.isNotEmpty()) name = "$prefix/$name"
      }
      val size = readOctal(header, 124, 12)
      val dataOffset = pos + 512L
      if (name.endsWith(".gph")) {
        out[name] = TarEntry(dataOffset, size)
      }
      // Advance past header + padded data block.
      val dataBlocks = (size + 511L) / 512L
      pos = dataOffset + dataBlocks * 512L
    }
    if (out.isEmpty()) {
      throw IOException("traffic.tar contains no .gph entries (header parse failure?)")
    }
    return out
  }

  private fun readCString(buf: ByteArray, off: Int, maxLen: Int): String {
    var end = off
    val limit = off + maxLen
    while (end < limit && buf[end].toInt() != 0) end++
    return String(buf, off, end - off, Charsets.US_ASCII)
  }

  private fun readOctal(buf: ByteArray, off: Int, len: Int): Long {
    // Octal ASCII string with trailing NUL or space.
    var v = 0L
    for (i in 0 until len) {
      val c = buf[off + i].toInt() and 0xFF
      if (c == 0 || c == 0x20) {
        if (i == 0) continue else break
      }
      if (c < '0'.code || c > '7'.code) break
      v = (v shl 3) or (c - '0'.code).toLong()
    }
    return v
  }

  // ------------------------------------------------------------------------
  // Tile path (matches valhalla::baldr::TileHierarchy::FileSuffix)
  // ------------------------------------------------------------------------

  /** Build the in-tar entry name for `(level, tile_id)`. Visible for testing. */
  @JvmStatic
  fun tilePath(level: Int, tileId: Int): String {
    return if (level == 2) {
      val a = tileId / 1_000_000
      val b = (tileId / 1_000) % 1000
      val c = tileId % 1000
      "2/${pad3(a)}/${pad3(b)}/${pad3(c)}.gph"
    } else {
      val a = tileId / 1000
      val b = tileId % 1000
      "$level/${pad3(a)}/${pad3(b)}.gph"
    }
  }

  private fun pad3(n: Int): String {
    return when {
      n >= 100 -> n.toString()
      n >= 10 -> "0$n"
      else -> "00$n"
    }
  }

  // ------------------------------------------------------------------------
  // TrafficSpeed encoding
  // ------------------------------------------------------------------------

  /**
   * Encode a 64-bit TrafficSpeed record. Visible for testing.
   *
   * Mapping rules (matching the spec doc + apply-traffic.js):
   * - `overall_encoded_speed = round(speedKmh / 5)`, clamped to 0..127.
   * - `encoded_speed1/2/3` all set to the same value (entire edge same speed).
   * - `breakpoint1 = 0`, `breakpoint2 = 255` — segments 2/3 cover nothing, but Valhalla tolerates
   *   that and uses speed1.
   * - `congestion1/2/3` set proportional to severity per the spec table: 0..10 km/h -> 50, 10..30
   *   -> 35, 30..60 -> 15, >60 -> 0.
   * - `has_incidents = 1` if `closed`, else 0.
   *
   * @return raw 64-bit value to be written little-endian.
   */
  @JvmStatic
  fun encodeTrafficSpeed(speedKmh: Int, closed: Boolean): Long {
    val clampedKmh = speedKmh.coerceIn(0, 350)
    val speedUnits = ((clampedKmh + 2) / 5).coerceIn(0, 127).toLong()
    val congestion: Long =
        when {
          clampedKmh <= 0 -> 0L // unknown — overall_speed=0 already signals it
          clampedKmh < 10 -> 50L
          clampedKmh < 30 -> 35L
          clampedKmh < 60 -> 15L
          else -> 0L
        }
    var v = 0L
    v = v or (speedUnits and 0x7FL) // bits 0..6
    v = v or ((speedUnits and 0x7FL) shl 7) // bits 7..13  encoded_speed1
    v = v or ((speedUnits and 0x7FL) shl 14) // bits 14..20 encoded_speed2
    v = v or ((speedUnits and 0x7FL) shl 21) // bits 21..27 encoded_speed3
    // breakpoint1 = 0 (bits 28..35) — already zero
    v = v or (255L shl 36) // bits 36..43 breakpoint2 = 255
    v = v or ((congestion and 0x3FL) shl 44) // bits 44..49 congestion1
    v = v or ((congestion and 0x3FL) shl 50) // bits 50..55 congestion2
    v = v or ((congestion and 0x3FL) shl 56) // bits 56..61 congestion3
    if (closed) v = v or (1L shl 62) // bit 62 has_incidents
    // bit 63 reserved — leave 0
    return v
  }
}
