package com.safeopen.viewer.model

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale

/** STL (binary and ASCII). */
object StlLoader {

    fun isBinaryStl(file: File): Boolean {
        val len = file.length()
        if (len < 84) return false
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(80)
            val b = ByteArray(4); raf.readFully(b)
            val n = (b[0].toLong() and 0xFF) or ((b[1].toLong() and 0xFF) shl 8) or ((b[2].toLong() and 0xFF) shl 16) or ((b[3].toLong() and 0xFF) shl 24)
            return 84 + n * 50 == len
        }
    }

    fun load(file: File): Model = if (isBinaryStl(file)) binary(file) else ascii(file)

    private fun binary(file: File): Model {
        RandomAccessFile(file, "r").use { raf ->
            val buf = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length()).order(ByteOrder.LITTLE_ENDIAN)
            val n = buf.getInt(80).toLong() and 0xFFFFFFFFL
            if (n > ModelLimits.MAX_TRIANGLES) throw ModelException("too many triangles")
            val tri = n.toInt()
            val pos = FloatArray(tri * 9)
            val nrm = FloatArray(tri * 9)
            var colors: FloatArray? = null
            for (t in 0 until tri) {
                val o = 84 + t * 50
                val nx = buf.getFloat(o); val ny = buf.getFloat(o + 4); val nz = buf.getFloat(o + 8)
                for (v in 0..2) {
                    for (a in 0..2) pos[t * 9 + v * 3 + a] = buf.getFloat(o + 12 + v * 12 + a * 4)
                    nrm[t * 9 + v * 3] = nx; nrm[t * 9 + v * 3 + 1] = ny; nrm[t * 9 + v * 3 + 2] = nz
                }
                // VisCAM/SolidView colour: bit 15 set means a valid 5:5:5 RGB colour.
                val attr = buf.getShort(o + 48).toInt() and 0xFFFF
                if (attr and 0x8000 != 0) {
                    val c = colors ?: FloatArray(tri * 12) { 1f }.also { colors = it }
                    val r = (attr and 31) / 31f; val g = ((attr shr 5) and 31) / 31f; val b = ((attr shr 10) and 31) / 31f
                    for (v in 0..2) { val k = t * 12 + v * 4; c[k] = r; c[k + 1] = g; c[k + 2] = b; c[k + 3] = 1f }
                }
            }
            return finish(pos, nrm, colors)
        }
    }

    private fun ascii(file: File): Model {
        val pos = FloatList()
        file.bufferedReader(Charsets.ISO_8859_1).useLines { lines ->
            for (raw in lines) {
                val l = raw.trim()
                if (!l.startsWith("vertex")) continue
                val p = l.split(WS)
                if (p.size < 4) continue
                pos.add(p[1].f()); pos.add(p[2].f()); pos.add(p[3].f())
                if (pos.size > ModelLimits.MAX_VERTICES * 3) throw ModelException("too many vertices")
            }
        }
        val arr = pos.toArray()
        val usable = arr.size - arr.size % 9
        if (usable == 0) throw ModelException("no geometry")
        return finish(arr.copyOf(usable), null, null)
    }

    private fun finish(pos: FloatArray, nrm0: FloatArray?, colors: FloatArray?): Model {
        val idx = IntArray(pos.size / 3) { it }
        // Many exporters write zero normals: recompute from the triangle itself.
        val nrm = if (nrm0 == null || nrm0.all { it == 0f }) computeNormals(pos, idx) else nrm0
        return Model(listOf(Mesh(pos, nrm, colors, null, idx, doubleSided = true)))
    }
}

/** Wavefront OBJ (geometry and vertex colours; .mtl side files are never opened). */
object ObjLoader {

    fun load(file: File): Model {
        val v = FloatList(); val vc = FloatList(); var anyColor = false
        val vn = FloatList()
        val outPos = FloatList(); val outNrm = FloatList(); val outCol = FloatList()
        var haveAllNormals = true
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                val l = raw.trim()
                if (l.length < 2) continue
                when {
                    l.startsWith("v ") -> {
                        val p = l.split(WS)
                        if (p.size < 4) continue
                        v.add(p[1].f()); v.add(p[2].f()); v.add(p[3].f())
                        if (p.size >= 7) { vc.add(p[4].f()); vc.add(p[5].f()); vc.add(p[6].f()); anyColor = true }
                        else { vc.add(0.8f); vc.add(0.8f); vc.add(0.8f) }
                        if (v.size > ModelLimits.MAX_VERTICES * 3) throw ModelException("too many vertices")
                    }
                    l.startsWith("vn ") -> {
                        val p = l.split(WS)
                        if (p.size >= 4) { vn.add(p[1].f()); vn.add(p[2].f()); vn.add(p[3].f()) }
                    }
                    l.startsWith("f ") -> {
                        val p = l.split(WS)
                        if (p.size < 4) continue
                        val corners = p.drop(1).map { c ->
                            val s = c.split('/')
                            val vi = resolve(s[0], v.size / 3)
                            val ni = if (s.size >= 3 && s[2].isNotEmpty()) resolve(s[2], vn.size / 3) else -1
                            vi to ni
                        }
                        if (corners.any { it.first < 0 }) continue
                        for (k in 1 until corners.size - 1) {
                            for (c in intArrayOf(0, k, k + 1)) {
                                val (vi, ni) = corners[c]
                                outPos.add(v[vi * 3]); outPos.add(v[vi * 3 + 1]); outPos.add(v[vi * 3 + 2])
                                outCol.add(vc[vi * 3]); outCol.add(vc[vi * 3 + 1]); outCol.add(vc[vi * 3 + 2]); outCol.add(1f)
                                if (ni >= 0) { outNrm.add(vn[ni * 3]); outNrm.add(vn[ni * 3 + 1]); outNrm.add(vn[ni * 3 + 2]) }
                                else { haveAllNormals = false; outNrm.add(0f); outNrm.add(0f); outNrm.add(0f) }
                            }
                            if (outPos.size > ModelLimits.MAX_TRIANGLES * 9) throw ModelException("too many triangles")
                        }
                    }
                }
            }
        }
        val pos = outPos.toArray()
        if (pos.isEmpty()) {
            // Point cloud or line-only file: nothing to shade.
            throw ModelException("no faces")
        }
        val idx = IntArray(pos.size / 3) { it }
        val nrm = if (haveAllNormals) outNrm.toArray() else computeFlatOrSmooth(pos, idx)
        return Model(listOf(Mesh(pos, nrm, if (anyColor) outCol.toArray() else null, null, idx, doubleSided = true)))
    }

    private fun computeFlatOrSmooth(pos: FloatArray, idx: IntArray) = computeNormals(pos, idx)

    private fun resolve(s: String, count: Int): Int {
        val i = s.toIntOrNull() ?: return -1
        val r = if (i < 0) count + i else i - 1
        return if (r in 0 until count) r else -1
    }
}

internal val WS = Regex("\\s+")

internal fun String.f(): Float = toFloatOrNull() ?: lowercase(Locale.ROOT).toFloatOrNull() ?: 0f

/** Growable float array without boxing. */
internal class FloatList {
    private var a = FloatArray(1024)
    var size = 0; private set
    fun add(x: Float) {
        if (size == a.size) a = a.copyOf(a.size * 2)
        a[size++] = x
    }
    operator fun get(i: Int) = a[i]
    fun toArray(): FloatArray = a.copyOf(size)
}
