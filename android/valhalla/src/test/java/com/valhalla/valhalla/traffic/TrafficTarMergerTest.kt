package com.valhalla.valhalla.traffic

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM unit tests for [TrafficTarMerger]. These run via `./gradlew :valhalla:test` (no Android
 * emulator needed) because TrafficTarMerger only touches stdlib `java.io` / `java.nio`.
 *
 * Strategy: synthesize a minimal-but-valid POSIX ustar archive containing exactly one tile entry
 * with N TrafficSpeed slots, all initially zero. Run mergeDeltas, then read the bytes back and
 * assert each slot's encoding.
 */
class TrafficTarMergerTest {

  private lateinit var tmpDir: File
  private lateinit var tarFile: File

  private val tileLevel = 2
  private val tileId = 763_750 // -> "2/000/763/750.gph"
  private val edgeCount = 100
  private val payloadSize = 32 + edgeCount * 8

  @Before
  fun setUp() {
    tmpDir = Files.createTempDirectory("traffic-tar-merger-test-").toFile()
    tarFile = File(tmpDir, "traffic.tar")
    writeOneTileTar(tarFile, tileLevel, tileId, edgeCount)
    // Drop any leftover index from previous tests on the same path.
    TrafficTarMerger.invalidateCache(tarFile.absolutePath)
  }

  @After
  fun tearDown() {
    tmpDir.deleteRecursively()
  }

  @Test
  fun `tilePath formats level 2 with three 3-digit chunks`() {
    assertEquals("2/000/763/750.gph", TrafficTarMerger.tilePath(2, 763_750))
    assertEquals("2/000/000/001.gph", TrafficTarMerger.tilePath(2, 1))
    assertEquals("2/001/234/567.gph", TrafficTarMerger.tilePath(2, 1_234_567))
  }

  @Test
  fun `tilePath formats levels 0 and 1 with two 3-digit chunks`() {
    assertEquals("0/003/471.gph", TrafficTarMerger.tilePath(0, 3471))
    assertEquals("1/047/000.gph", TrafficTarMerger.tilePath(1, 47000))
  }

  @Test
  fun `encodeTrafficSpeed packs 60 km h with closed=false`() {
    val encoded = TrafficTarMerger.encodeTrafficSpeed(60, closed = false)
    // overall_encoded_speed = (60+2)/5 = 12. speed1=2=3=12. breakpoint2=255.
    // congestion = 0 (60 not <60).
    val expectedSpeedUnits = 12L
    assertEquals(expectedSpeedUnits, encoded and 0x7F) // bits 0..6
    assertEquals(expectedSpeedUnits, (encoded shr 7) and 0x7F) // speed1
    assertEquals(expectedSpeedUnits, (encoded shr 14) and 0x7F) // speed2
    assertEquals(expectedSpeedUnits, (encoded shr 21) and 0x7F) // speed3
    assertEquals(0L, (encoded shr 28) and 0xFF) // breakpoint1
    assertEquals(255L, (encoded shr 36) and 0xFF) // breakpoint2
    assertEquals(0L, (encoded shr 44) and 0x3F) // congestion1
    assertEquals(0L, (encoded shr 50) and 0x3F) // congestion2
    assertEquals(0L, (encoded shr 56) and 0x3F) // congestion3
    assertEquals(0L, (encoded shr 62) and 0x1) // has_incidents
  }

  @Test
  fun `encodeTrafficSpeed maps low speeds to high congestion`() {
    // 5 km/h -> congestion 50 (bucket 0..10)
    val low = TrafficTarMerger.encodeTrafficSpeed(5, closed = false)
    assertEquals(50L, (low shr 44) and 0x3F)
    // 25 km/h -> congestion 35 (bucket 10..30)
    val mid = TrafficTarMerger.encodeTrafficSpeed(25, closed = false)
    assertEquals(35L, (mid shr 44) and 0x3F)
    // 45 km/h -> congestion 15 (bucket 30..60)
    val hi = TrafficTarMerger.encodeTrafficSpeed(45, closed = false)
    assertEquals(15L, (hi shr 44) and 0x3F)
  }

  @Test
  fun `encodeTrafficSpeed sets has_incidents when closed`() {
    val encoded = TrafficTarMerger.encodeTrafficSpeed(0, closed = true)
    assertEquals(1L, (encoded shr 62) and 0x1)
  }

  @Test
  fun `mergeDeltas applies valid deltas, skips unknown tiles, bumps last_update`() {
    // Pre-state: read the tile's last_update (should be 0 in fixture).
    val tileEntryOffset = findTileDataOffset(tarFile, "2/000/763/750.gph")
    assertNotNull(tileEntryOffset)
    val priorLastUpdate = readUint64Le(tarFile, tileEntryOffset!! + 8)
    assertEquals(0L, priorLastUpdate)

    // Build 5 deltas: 3 valid edges in our tile, 2 with bogus tile_ids.
    // GraphId = level | (tileId << 3) | (edgeIdx << 25)
    fun gid(level: Int, tile: Int, edge: Int): ULong =
        (level.toULong() and 0x7uL) or
            ((tile.toULong() and 0x3FFFFFuL) shl 3) or
            ((edge.toULong() and 0x1FFFFFuL) shl 25)

    val validTile = tileId
    val bogusTile = tileId + 99_999 // very unlikely to collide

    val deltas =
        listOf(
            EdgeDelta(gid(tileLevel, validTile, edge = 0), speedKmh = 60),
            EdgeDelta(gid(tileLevel, validTile, edge = 17), speedKmh = 25),
            EdgeDelta(gid(tileLevel, validTile, edge = 99), speedKmh = 5, closed = true),
            EdgeDelta(gid(tileLevel, bogusTile, edge = 0), speedKmh = 60),
            EdgeDelta(gid(tileLevel, bogusTile, edge = 1), speedKmh = 60),
        )

    val result = TrafficTarMerger.mergeDeltas(tarFile.absolutePath, deltas)
    assertEquals(3, result.applied)
    assertEquals(2, result.skippedNoTile)
    assertEquals(0, result.skippedBadOffset)
    assertTrue("durationMs should be non-negative", result.durationMs >= 0)

    // Verify the actual bytes at each slot.
    // edge 0: 60 km/h, congestion 0
    val slot0 = readUint64Le(tarFile, tileEntryOffset + 32 + 0L * 8)
    val expected0 = TrafficTarMerger.encodeTrafficSpeed(60, false)
    assertEquals(expected0, slot0)

    // edge 17: 25 km/h, congestion 35
    val slot17 = readUint64Le(tarFile, tileEntryOffset + 32 + 17L * 8)
    val expected17 = TrafficTarMerger.encodeTrafficSpeed(25, false)
    assertEquals(expected17, slot17)
    assertEquals(35L, (slot17 shr 44) and 0x3F)

    // edge 99: 5 km/h, closed=true (has_incidents=1, congestion=50)
    val slot99 = readUint64Le(tarFile, tileEntryOffset + 32 + 99L * 8)
    val expected99 = TrafficTarMerger.encodeTrafficSpeed(5, true)
    assertEquals(expected99, slot99)
    assertEquals(1L, (slot99 shr 62) and 0x1)
    assertEquals(50L, (slot99 shr 44) and 0x3F)

    // Verify untouched slots remain zero.
    val slot1 = readUint64Le(tarFile, tileEntryOffset + 32 + 1L * 8)
    assertEquals(0L, slot1)
    val slot42 = readUint64Le(tarFile, tileEntryOffset + 32 + 42L * 8)
    assertEquals(0L, slot42)

    // last_update should have advanced (now in unix-seconds).
    val newLastUpdate = readUint64Le(tarFile, tileEntryOffset + 8)
    assertNotEquals(0L, newLastUpdate)
    val nowSeconds = System.currentTimeMillis() / 1000
    // Allow a 5s tolerance for slow CI.
    assertTrue(
        "last_update $newLastUpdate should be close to now=$nowSeconds",
        kotlin.math.abs(newLastUpdate - nowSeconds) < 5,
    )
  }

  @Test
  fun `mergeDeltas skips bad offsets without throwing`() {
    fun gid(level: Int, tile: Int, edge: Int): ULong =
        (level.toULong() and 0x7uL) or
            ((tile.toULong() and 0x3FFFFFuL) shl 3) or
            ((edge.toULong() and 0x1FFFFFuL) shl 25)

    val deltas =
        listOf(
            // edgeCount=100, so edge 100 and 500 are out-of-range.
            EdgeDelta(gid(tileLevel, tileId, edge = 100), speedKmh = 50),
            EdgeDelta(gid(tileLevel, tileId, edge = 500), speedKmh = 50),
            EdgeDelta(gid(tileLevel, tileId, edge = 99), speedKmh = 50),
        )
    val result = TrafficTarMerger.mergeDeltas(tarFile.absolutePath, deltas)
    assertEquals(1, result.applied)
    assertEquals(0, result.skippedNoTile)
    assertEquals(2, result.skippedBadOffset)
  }

  @Test
  fun `mergeDeltas with empty list is a fast no-op`() {
    val result = TrafficTarMerger.mergeDeltas(tarFile.absolutePath, emptyList())
    assertEquals(0, result.applied)
    assertEquals(0, result.skippedNoTile)
    assertEquals(0, result.skippedBadOffset)
  }

  // ------------------------------------------------------------------------
  // Helpers — synthetic tar fixture + raw uint64 read.
  // ------------------------------------------------------------------------

  /**
   * Writes a minimal POSIX ustar archive containing one tile entry sized `32 + edgeCount * 8`
   * bytes, plus the standard two-block end-of-archive marker. The tile header bytes are all zero
   * (last_update = 0).
   */
  private fun writeOneTileTar(target: File, level: Int, tileIdValue: Int, edges: Int) {
    val name = TrafficTarMerger.tilePath(level, tileIdValue)
    val payload = ByteArray(32 + edges * 8) // all zero
    val header = buildUstarHeader(name, payload.size)

    // Pad payload to 512-byte boundary.
    val padded =
        if (payload.size % 512 == 0) payload else payload + ByteArray(512 - payload.size % 512)

    // End-of-archive: 2 zero blocks.
    val eof = ByteArray(1024)

    target.outputStream().use { out ->
      out.write(header)
      out.write(padded)
      out.write(eof)
    }
  }

  private fun buildUstarHeader(name: String, size: Int): ByteArray {
    val h = ByteArray(512)
    // name (0..99)
    val nameBytes = name.toByteArray(Charsets.US_ASCII)
    require(nameBytes.size <= 100) { "name too long for short-form header: $name" }
    System.arraycopy(nameBytes, 0, h, 0, nameBytes.size)
    // mode (100..107) = "0000644 "
    writeOctalField(h, 100, 8, 0b110_100_100)
    // uid (108..115), gid (116..123)
    writeOctalField(h, 108, 8, 0)
    writeOctalField(h, 116, 8, 0)
    // size (124..135)
    writeOctalField(h, 124, 12, size.toLong())
    // mtime (136..147)
    writeOctalField(h, 136, 12, System.currentTimeMillis() / 1000)
    // chksum (148..155): fill with spaces while computing
    for (i in 148 until 156) h[i] = ' '.code.toByte()
    // typeflag (156) = '0' (regular file)
    h[156] = '0'.code.toByte()
    // linkname (157..256) — leave zero
    // magic (257..262) "ustar\0"
    val magic = "ustar".toByteArray(Charsets.US_ASCII)
    System.arraycopy(magic, 0, h, 257, magic.size)
    h[262] = 0
    // version (263..264) "00"
    h[263] = '0'.code.toByte()
    h[264] = '0'.code.toByte()
    // uname / gname blank
    // devmajor / devminor zero
    // prefix blank
    // Compute checksum: sum of all header bytes (treated as unsigned).
    var sum = 0
    for (b in h) sum += (b.toInt() and 0xFF)
    // chksum is octal, 6 digits + NUL + space.
    val chk = sum.toString(8).padStart(6, '0')
    for (i in 0 until 6) h[148 + i] = chk[i].code.toByte()
    h[154] = 0
    h[155] = ' '.code.toByte()
    return h
  }

  private fun writeOctalField(buf: ByteArray, off: Int, len: Int, value: Long) {
    // tar octal field: (len-1) digits + NUL or space terminator.
    val digits = len - 1
    val s = value.toString(8).padStart(digits, '0')
    for (i in 0 until digits) buf[off + i] = s[i].code.toByte()
    buf[off + digits] = 0
  }

  private fun findTileDataOffset(file: File, name: String): Long? {
    // Re-parse the tar headers to confirm the merger's view; this gives an
    // independent verification path.
    RandomAccessFile(file, "r").use { raf ->
      val h = ByteArray(512)
      var pos = 0L
      while (pos + 512 <= file.length()) {
        raf.seek(pos)
        if (raf.read(h) < 512) break
        if (h[0].toInt() == 0) break
        var entryName = ""
        for (i in 0 until 100) {
          val c = h[i].toInt() and 0xFF
          if (c == 0) break
          entryName += c.toChar()
        }
        val size = parseOctal(h, 124, 12)
        val dataOffset = pos + 512
        if (entryName == name) return dataOffset
        val blocks = (size + 511) / 512
        pos = dataOffset + blocks * 512
      }
    }
    return null
  }

  private fun parseOctal(buf: ByteArray, off: Int, len: Int): Long {
    var v = 0L
    for (i in 0 until len) {
      val c = buf[off + i].toInt() and 0xFF
      if (c == 0 || c == 0x20) {
        if (i == 0) continue else break
      }
      v = (v shl 3) or (c - '0'.code).toLong()
    }
    return v
  }

  private fun readUint64Le(file: File, offset: Long): Long {
    RandomAccessFile(file, "r").use { raf ->
      raf.seek(offset)
      val buf = ByteArray(8)
      raf.readFully(buf)
      return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).long
    }
  }
}
