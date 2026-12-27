package com.safeopen.viewer.model

/**
 * A 3D model reduced to plain arrays, ready for the GPU. Node transforms are already baked
 * into the positions/normals, so drawing needs no scene graph and no code from the file runs.
 */
class Mesh(
    val positions: FloatArray,          // xyz
    val normals: FloatArray,            // xyz, same count as positions
    val colors: FloatArray?,            // rgba per vertex (linear), optional
    val uvs: FloatArray?,               // uv per vertex, optional
    val indices: IntArray,              // triangles
    val baseColor: FloatArray = floatArrayOf(0.8f, 0.8f, 0.8f, 1f),
    val emissive: FloatArray = floatArrayOf(0f, 0f, 0f),
    val texture: ByteArray? = null,     // encoded image (PNG/JPEG/WebP), decoded by Android
    val doubleSided: Boolean = true,
    val blend: Boolean = false
) {
    val vertexCount get() = positions.size / 3
    val triangleCount get() = indices.size / 3
}

class Model(val meshes: List<Mesh>, val notes: List<String> = emptyList()) {
    val triangleCount get() = meshes.sumOf { it.triangleCount }

    /** Axis-aligned bounds: [minX, minY, minZ, maxX, maxY, maxZ]. */
    fun bounds(): FloatArray {
        val b = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (m in meshes) {
            val p = m.positions
            var i = 0
            while (i < p.size) {
                for (a in 0..2) {
                    val v = p[i + a]
                    if (!v.isFinite()) continue
                    if (v < b[a]) b[a] = v
                    if (v > b[a + 3]) b[a + 3] = v
                }
                i += 3
            }
        }
        if (b[0] > b[3]) return floatArrayOf(-1f, -1f, -1f, 1f, 1f, 1f)
        return b
    }
}

class ModelException(msg: String) : Exception(msg)

object ModelLimits {
    const val MAX_VERTICES = 3_000_000
    const val MAX_TRIANGLES = 2_000_000
    const val MAX_NODES = 20_000
    const val MAX_DEPTH = 64
}

/** Column-major 4x4 matrices (same layout as glTF and OpenGL). Pure Kotlin so tests can run it. */
object Mat4 {
    fun identity() = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

    fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(16)
        for (c in 0..3) for (row in 0..3) {
            var s = 0f
            for (k in 0..3) s += a[k * 4 + row] * b[c * 4 + k]
            r[c * 4 + row] = s
        }
        return r
    }

    fun fromTrs(t: FloatArray?, q: FloatArray?, s: FloatArray?): FloatArray {
        val (x, y, z, w) = q ?: floatArrayOf(0f, 0f, 0f, 1f)
        val sx = s?.get(0) ?: 1f; val sy = s?.get(1) ?: 1f; val sz = s?.get(2) ?: 1f
        val m = floatArrayOf(
            (1 - 2 * (y * y + z * z)) * sx, (2 * (x * y + z * w)) * sx, (2 * (x * z - y * w)) * sx, 0f,
            (2 * (x * y - z * w)) * sy, (1 - 2 * (x * x + z * z)) * sy, (2 * (y * z + x * w)) * sy, 0f,
            (2 * (x * z + y * w)) * sz, (2 * (y * z - x * w)) * sz, (1 - 2 * (x * x + y * y)) * sz, 0f,
            t?.get(0) ?: 0f, t?.get(1) ?: 0f, t?.get(2) ?: 0f, 1f
        )
        return m
    }

    /** Applies [m] to points (w=1) in place. */
    fun transformPoints(m: FloatArray, p: FloatArray) {
        var i = 0
        while (i < p.size) {
            val x = p[i]; val y = p[i + 1]; val z = p[i + 2]
            p[i] = m[0] * x + m[4] * y + m[8] * z + m[12]
            p[i + 1] = m[1] * x + m[5] * y + m[9] * z + m[13]
            p[i + 2] = m[2] * x + m[6] * y + m[10] * z + m[14]
            i += 3
        }
    }

    /** Applies the inverse-transpose of [m]'s upper 3x3 to normals in place, then normalizes. */
    fun transformNormals(m: FloatArray, n: FloatArray) {
        val a = m[0]; val b = m[4]; val c = m[8]
        val d = m[1]; val e = m[5]; val f = m[9]
        val g = m[2]; val h = m[6]; val k = m[10]
        // cofactor matrix == det * inverse-transpose; scale does not matter after normalizing
        val c00 = e * k - f * h; val c01 = -(d * k - f * g); val c02 = d * h - e * g
        val c10 = -(b * k - c * h); val c11 = a * k - c * g; val c12 = -(a * h - b * g)
        val c20 = b * f - c * e; val c21 = -(a * f - c * d); val c22 = a * e - b * d
        var i = 0
        while (i < n.size) {
            val x = n[i]; val y = n[i + 1]; val z = n[i + 2]
            var nx = c00 * x + c10 * y + c20 * z
            var ny = c01 * x + c11 * y + c21 * z
            var nz = c02 * x + c12 * y + c22 * z
            val l = Math.sqrt((nx * nx + ny * ny + nz * nz).toDouble()).toFloat()
            if (l > 1e-12f) { nx /= l; ny /= l; nz /= l }
            n[i] = nx; n[i + 1] = ny; n[i + 2] = nz
            i += 3
        }
    }

    fun isMirroring(m: FloatArray): Boolean {
        val det = m[0] * (m[5] * m[10] - m[9] * m[6]) - m[4] * (m[1] * m[10] - m[9] * m[2]) + m[8] * (m[1] * m[6] - m[5] * m[2])
        return det < 0
    }
}

/** Smooth normals from triangle faces, for files that don't carry their own. */
fun computeNormals(pos: FloatArray, idx: IntArray): FloatArray {
    val n = FloatArray(pos.size)
    var t = 0
    while (t + 2 < idx.size) {
        val a = idx[t] * 3; val b = idx[t + 1] * 3; val c = idx[t + 2] * 3
        val ux = pos[b] - pos[a]; val uy = pos[b + 1] - pos[a + 1]; val uz = pos[b + 2] - pos[a + 2]
        val vx = pos[c] - pos[a]; val vy = pos[c + 1] - pos[a + 1]; val vz = pos[c + 2] - pos[a + 2]
        val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
        for (o in intArrayOf(a, b, c)) { n[o] += nx; n[o + 1] += ny; n[o + 2] += nz }
        t += 3
    }
    var i = 0
    while (i < n.size) {
        val l = Math.sqrt((n[i] * n[i] + n[i + 1] * n[i + 1] + n[i + 2] * n[i + 2]).toDouble()).toFloat()
        if (l > 1e-20f) { n[i] /= l; n[i + 1] /= l; n[i + 2] /= l } else { n[i + 1] = 1f }
        i += 3
    }
    return n
}

/** Picks the loader from the bytes, falling back to the extension for plain-text formats. */
object ModelLoader {
    fun load(file: java.io.File, ext: String): Model {
        val head = com.safeopen.viewer.util.Bytes.readHead(file, 512)
        return when {
            head.size >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "glTF" -> GltfLoader.loadGlb(file)
            ext == "gltf" || (head.isNotEmpty() && head[0] == '{'.code.toByte()) -> GltfLoader.loadGltfJson(file)
            ext == "stl" -> StlLoader.load(file)
            ext == "obj" -> ObjLoader.load(file)
            StlLoader.isBinaryStl(file) -> StlLoader.load(file)
            else -> ObjLoader.load(file)
        }
    }
}
