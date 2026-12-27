package com.safeopen.viewer.security

import java.io.File
import java.io.RandomAccessFile

/** Lists a .tar archive (ustar / GNU / pax) by walking its 512-byte headers. Nothing is extracted. */
object TarInspector {

    data class Entry(val name: String, val size: Long, val dataOffset: Long, val isFile: Boolean)

    class Listing(val entries: List<Entry>, val truncated: Boolean)

    fun isTar(head: ByteArray): Boolean =
        head.size >= 262 && String(head, 257, 5, Charsets.ISO_8859_1) == "ustar"

    fun list(file: File, maxEntries: Int): Listing {
        val out = ArrayList<Entry>()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            var pos = 0L
            val h = ByteArray(512)
            var longName: String? = null
            while (pos + 512 <= len) {
                raf.seek(pos); raf.readFully(h)
                if (h.all { it == 0.toByte() }) break
                val size = octal(h, 124, 12)
                if (size < 0 || pos + 512 + size > len) throw IllegalStateException("tar entry size")
                val type = h[156].toInt().toChar()
                val data = pos + 512
                val next = data + ((size + 511) / 512) * 512
                when (type) {
                    'L' -> {   // GNU long name: the next entry's name is in this entry's data
                        val b = ByteArray(minOf(size, 4096L).toInt()); raf.seek(data); raf.readFully(b)
                        longName = String(b, Charsets.UTF_8).trimEnd('\u0000')
                    }
                    'x', 'g', 'K' -> Unit   // pax headers / long link names: metadata only
                    else -> {
                        val prefix = cstr(h, 345, 155)
                        val base = cstr(h, 0, 100)
                        val name = longName ?: if (prefix.isNotEmpty()) "$prefix/$base" else base
                        longName = null
                        out += Entry(name, size, data, type == '0' || type == '\u0000' || type == '7')
                        if (out.size >= maxEntries) return Listing(out, true)
                    }
                }
                pos = next
            }
        }
        return Listing(out, false)
    }

    private fun cstr(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun octal(b: ByteArray, off: Int, len: Int): Long {
        if ((b[off].toInt() and 0x80) != 0) {   // GNU base-256 for huge files
            var v = 0L
            for (i in off + 1 until off + len) v = (v shl 8) or (b[i].toLong() and 0xFF)
            return v
        }
        val s = cstr(b, off, len).trim()
        if (s.isEmpty()) return 0
        return s.toLongOrNull(8) ?: -1
    }
}
