package com.wigglecam

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.IdentityHashMap

/** Small self-contained animated GIF encoder: global median-cut palette, ordered dithering, LZW. */
object GifEncoder {

    private val BAYER = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)

    fun encode(sequence: List<Bitmap>, delayMs: Int): ByteArray {
        require(sequence.isNotEmpty())
        val w = sequence[0].width
        val h = sequence[0].height
        val seen = Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
        val distinct = sequence.filter { seen.add(it) }
        val palette = buildPalette(distinct)
        val lut = buildLut(palette)

        val indexed = IdentityHashMap<Bitmap, ByteArray>()
        for (b in distinct) indexed[b] = index(b, lut)

        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray())
        short(out, w); short(out, h)
        out.write(0xF7); out.write(0); out.write(0)
        for (i in 0 until 256) {
            val c = if (i < palette.size) palette[i] else 0
            out.write((c shr 16) and 0xFF); out.write((c shr 8) and 0xFF); out.write(c and 0xFF)
        }
        // Loop forever.
        out.write(0x21); out.write(0xFF); out.write(11)
        out.write("NETSCAPE2.0".toByteArray())
        out.write(3); out.write(1); short(out, 0); out.write(0)

        val delayCs = (delayMs / 10).coerceAtLeast(2)
        for (b in sequence) {
            out.write(0x21); out.write(0xF9); out.write(4); out.write(0x04)
            short(out, delayCs); out.write(0); out.write(0)
            out.write(0x2C); short(out, 0); short(out, 0); short(out, w); short(out, h); out.write(0)
            lzw(indexed[b]!!, 8, out)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun short(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
    }

    private fun bin(c: Int) = (((c shr 19) and 0x1F) shl 10) or (((c shr 11) and 0x1F) shl 5) or ((c shr 3) and 0x1F)

    private fun buildPalette(frames: List<Bitmap>): IntArray {
        val hist = IntArray(32768)
        for (b in frames) {
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            for (c in px) hist[bin(c)]++
        }
        val colors = (0 until 32768).filter { hist[it] > 0 }.toIntArray()
        val boxes = mutableListOf(colors)
        fun ch(c: Int, k: Int) = (c shr (10 - 5 * k)) and 0x1F
        fun range(box: IntArray, k: Int): Int {
            var lo = 31; var hi = 0
            for (c in box) { val v = ch(c, k); if (v < lo) lo = v; if (v > hi) hi = v }
            return hi - lo
        }
        while (boxes.size < 256) {
            var bestBox = -1; var bestK = 0; var bestScore = 0L
            for ((bi, box) in boxes.withIndex()) {
                if (box.size < 2) continue
                val pop = box.sumOf { hist[it].toLong() }
                for (k in 0..2) {
                    val score = range(box, k) * pop
                    if (score > bestScore) { bestScore = score; bestBox = bi; bestK = k }
                }
            }
            if (bestBox < 0) break
            val box = boxes[bestBox].sortedBy { ch(it, bestK) }
            val total = box.sumOf { hist[it].toLong() }
            var acc = 0L
            var cut = 1
            for ((i, c) in box.withIndex()) {
                acc += hist[c]
                if (acc * 2 >= total) { cut = (i + 1).coerceIn(1, box.size - 1); break }
            }
            boxes[bestBox] = box.subList(0, cut).toIntArray()
            boxes += box.subList(cut, box.size).toIntArray()
        }
        return boxes.map { box ->
            var r = 0L; var g = 0L; var b = 0L; var n = 0L
            for (c in box) {
                val cnt = hist[c].toLong()
                r += (ch(c, 0) * 8 + 4) * cnt; g += (ch(c, 1) * 8 + 4) * cnt; b += (ch(c, 2) * 8 + 4) * cnt; n += cnt
            }
            n = n.coerceAtLeast(1)
            (((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt())
        }.toIntArray()
    }

    private fun buildLut(palette: IntArray): ByteArray {
        val lut = ByteArray(32768)
        for (key in 0 until 32768) {
            val r = ((key shr 10) and 0x1F) * 8 + 4
            val g = ((key shr 5) and 0x1F) * 8 + 4
            val b = (key and 0x1F) * 8 + 4
            var best = 0; var bestD = Int.MAX_VALUE
            for ((i, c) in palette.withIndex()) {
                val dr = r - ((c shr 16) and 0xFF); val dg = g - ((c shr 8) and 0xFF); val db = b - (c and 0xFF)
                val d = 3 * dr * dr + 4 * dg * dg + 2 * db * db
                if (d < bestD) { bestD = d; best = i }
            }
            lut[key] = best.toByte()
        }
        return lut
    }

    private fun index(b: Bitmap, lut: ByteArray): ByteArray {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = px[y * w + x]
            val d = BAYER[((y and 3) shl 2) or (x and 3)] - 8
            val r = (((c shr 16) and 0xFF) + d).coerceIn(0, 255)
            val g = (((c shr 8) and 0xFF) + d).coerceIn(0, 255)
            val bl = ((c and 0xFF) + d).coerceIn(0, 255)
            out[y * w + x] = lut[((r shr 3) shl 10) or ((g shr 3) shl 5) or (bl shr 3)]
        }
        return out
    }

    private fun lzw(data: ByteArray, minCodeSize: Int, out: ByteArrayOutputStream) {
        out.write(minCodeSize)
        val clear = 1 shl minCodeSize
        val eoi = clear + 1
        var codeSize = minCodeSize + 1
        var next = eoi + 1
        // Direct-mapped dictionary: key = prefix(12 bits) << 8 | byte. Generation stamps make clears O(1).
        val codes = IntArray(1 shl 20)
        val stamp = IntArray(1 shl 20)
        var gen = 1

        val block = ByteArray(255)
        var blockLen = 0
        var bits = 0L
        var nbits = 0
        fun flush() {
            if (blockLen > 0) { out.write(blockLen); out.write(block, 0, blockLen); blockLen = 0 }
        }
        fun emit(code: Int) {
            bits = bits or (code.toLong() shl nbits)
            nbits += codeSize
            while (nbits >= 8) {
                block[blockLen++] = (bits and 0xFF).toByte()
                bits = bits ushr 8
                nbits -= 8
                if (blockLen == 255) flush()
            }
        }

        emit(clear)
        var prefix = data[0].toInt() and 0xFF
        for (i in 1 until data.size) {
            val k = data[i].toInt() and 0xFF
            val key = (prefix shl 8) or k
            if (stamp[key] == gen) {
                prefix = codes[key]
            } else {
                emit(prefix)
                if (next < 4096) {
                    stamp[key] = gen
                    codes[key] = next++
                    if (next > (1 shl codeSize) && codeSize < 12) codeSize++
                } else {
                    emit(clear)
                    gen++
                    codeSize = minCodeSize + 1
                    next = eoi + 1
                }
                prefix = k
            }
        }
        emit(prefix)
        emit(eoi)
        if (nbits > 0) {
            block[blockLen++] = (bits and 0xFF).toByte()
            if (blockLen == 255) flush()
        }
        flush()
        out.write(0)
    }
}
