package com.safeopen.viewer.model

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Base64

/**
 * glTF 2.0 reader (.glb and .gltf with embedded data). Every offset, length and index in the file
 * is checked before use; external files and URLs are never fetched.
 */
object GltfLoader {

    private const val MAGIC = 0x46546C67      // "glTF"
    private const val CHUNK_JSON = 0x4E4F534A
    private const val CHUNK_BIN = 0x004E4942
    private const val MAX_JSON = 64 * 1024 * 1024

    private val UNSUPPORTED_REQUIRED = setOf("KHR_draco_mesh_compression", "EXT_meshopt_compression", "KHR_meshopt_compression")

    fun loadGlb(file: File): Model {
        RandomAccessFile(file, "r").use { raf ->
            val ch = raf.channel
            val size = ch.size()
            if (size < 20) throw ModelException("short")
            val head = ch.map(FileChannel.MapMode.READ_ONLY, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
            if (head.getInt(0) != MAGIC) throw ModelException("magic")
            if (head.getInt(4) != 2) throw ModelException("glTF version ${head.getInt(4)}")
            val declared = head.getInt(8).toLong() and 0xFFFFFFFFL
            val end = minOf(declared, size)

            var pos = 12L
            var json: String? = null
            var bin: ByteBuffer? = null
            while (pos + 8 <= end) {
                val h = ch.map(FileChannel.MapMode.READ_ONLY, pos, 8).order(ByteOrder.LITTLE_ENDIAN)
                val len = h.getInt(0).toLong() and 0xFFFFFFFFL
                val type = h.getInt(4)
                val dataStart = pos + 8
                if (dataStart + len > end) throw ModelException("chunk overflow")
                when {
                    type == CHUNK_JSON && json == null -> {
                        if (len > MAX_JSON) throw ModelException("json too large")
                        val b = ByteArray(len.toInt())
                        raf.seek(dataStart); raf.readFully(b)
                        json = String(b, Charsets.UTF_8)
                    }
                    type == CHUNK_BIN && bin == null ->
                        bin = ch.map(FileChannel.MapMode.READ_ONLY, dataStart, len).order(ByteOrder.LITTLE_ENDIAN)
                }
                pos = dataStart + ((len + 3) and 3L.inv())
            }
            return build(JSONObject(json ?: throw ModelException("no json")), bin)
        }
    }

    fun loadGltfJson(file: File): Model {
        if (file.length() > MAX_JSON) throw ModelException("json too large")
        return build(JSONObject(file.readText(Charsets.UTF_8)), null)
    }

    // -------------------------------------------------------------------------------------------

    private class Ctx(val root: JSONObject, val glbBin: ByteBuffer?) {
        val buffers = HashMap<Int, ByteBuffer>()
        val notes = LinkedHashSet<String>()
        var vertices = 0L
        var triangles = 0L
    }

    private fun build(root: JSONObject, bin: ByteBuffer?): Model {
        val required = root.optJSONArray("extensionsRequired").strings()
        val blocked = required.filter { it in UNSUPPORTED_REQUIRED }
        if (blocked.isNotEmpty()) throw ModelException("compressed: ${blocked.joinToString()}")

        val ctx = Ctx(root, bin)
        val meshes = ArrayList<Mesh>()
        val nodes = root.optJSONArray("nodes") ?: JSONArray()
        if (nodes.length() > ModelLimits.MAX_NODES) throw ModelException("too many nodes")

        val scenes = root.optJSONArray("scenes")
        val sceneIdx = root.optInt("scene", 0)
        val roots: List<Int> = when {
            scenes != null && scenes.length() > 0 ->
                scenes.optJSONObject(sceneIdx.coerceIn(0, scenes.length() - 1))?.optJSONArray("nodes").ints()
            nodes.length() > 0 -> {
                // No scene: every node that is nobody's child is a root.
                val children = HashSet<Int>()
                for (i in 0 until nodes.length()) children += nodes.optJSONObject(i)?.optJSONArray("children").ints()
                (0 until nodes.length()).filter { it !in children }
            }
            else -> emptyList()
        }

        val visited = HashSet<Int>()
        fun visit(i: Int, parent: FloatArray, depth: Int) {
            if (depth > ModelLimits.MAX_DEPTH || i !in 0 until nodes.length() || !visited.add(i)) return
            val n = nodes.optJSONObject(i) ?: return
            val local = n.optJSONArray("matrix")?.floats(16) ?: Mat4.fromTrs(
                n.optJSONArray("translation")?.floats(3), n.optJSONArray("rotation")?.floats(4), n.optJSONArray("scale")?.floats(3)
            )
            val world = Mat4.mul(parent, local)
            if (n.has("mesh")) meshes += readMesh(ctx, n.optInt("mesh", -1), world)
            for (c in n.optJSONArray("children").ints()) visit(c, world, depth + 1)
        }
        for (r in roots) visit(r, Mat4.identity(), 0)

        // A file with meshes but no nodes still deserves to be shown.
        if (meshes.isEmpty() && nodes.length() == 0) {
            val all = root.optJSONArray("meshes") ?: JSONArray()
            for (i in 0 until all.length()) meshes += readMesh(ctx, i, Mat4.identity())
        }
        if (root.optJSONArray("skins")?.length() ?: 0 > 0) ctx.notes += "skins"
        if (root.optJSONArray("animations")?.length() ?: 0 > 0) ctx.notes += "animations"
        if (meshes.isEmpty()) throw ModelException("no geometry")
        return Model(meshes, ctx.notes.toList())
    }

    private fun readMesh(ctx: Ctx, index: Int, world: FloatArray): List<Mesh> {
        val mesh = ctx.root.optJSONArray("meshes")?.optJSONObject(index) ?: return emptyList()
        val prims = mesh.optJSONArray("primitives") ?: return emptyList()
        val out = ArrayList<Mesh>()
        for (p in 0 until prims.length()) {
            val prim = prims.optJSONObject(p) ?: continue
            val mode = prim.optInt("mode", 4)
            if (mode !in 4..6) { ctx.notes += "points/lines"; continue }
            val attrs = prim.optJSONObject("attributes") ?: continue
            if (!attrs.has("POSITION")) continue
            val pos = readAccessor(ctx, attrs.getInt("POSITION"), 3) ?: continue
            val vCount = pos.size / 3
            ctx.vertices += vCount
            if (ctx.vertices > ModelLimits.MAX_VERTICES) throw ModelException("too many vertices")

            var idx = if (prim.has("indices")) readIndices(ctx, prim.getInt("indices"), vCount) else IntArray(vCount) { it }
            idx = when (mode) {
                5 -> strip(idx)
                6 -> fan(idx)
                else -> if (idx.size % 3 == 0) idx else idx.copyOf(idx.size - idx.size % 3)
            }
            ctx.triangles += idx.size / 3
            if (ctx.triangles > ModelLimits.MAX_TRIANGLES) throw ModelException("too many triangles")

            var nrm = if (attrs.has("NORMAL")) readAccessor(ctx, attrs.getInt("NORMAL"), 3) else null
            if (nrm == null || nrm.size != pos.size) nrm = computeNormals(pos, idx)
            val col = if (attrs.has("COLOR_0")) readColors(ctx, attrs.getInt("COLOR_0"), vCount) else null

            Mat4.transformPoints(world, pos)
            Mat4.transformNormals(world, nrm)
            if (Mat4.isMirroring(world)) flipWinding(idx)

            val mat = ctx.root.optJSONArray("materials")?.optJSONObject(prim.optInt("material", -1))
            val pbr = mat?.optJSONObject("pbrMetallicRoughness")
            val base = pbr?.optJSONArray("baseColorFactor")?.floats(4) ?: floatArrayOf(1f, 1f, 1f, 1f)
            val emissive = mat?.optJSONArray("emissiveFactor")?.floats(3) ?: floatArrayOf(0f, 0f, 0f)
            mat?.optJSONObject("extensions")?.optJSONObject("KHR_materials_emissive_strength")?.optDouble("emissiveStrength", 1.0)?.let { s ->
                for (i in 0..2) emissive[i] = (emissive[i] * s.toFloat()).coerceAtMost(1f)
            }

            var texture: ByteArray? = null
            var uvs: FloatArray? = null
            val texInfo = pbr?.optJSONObject("baseColorTexture")
            if (texInfo != null) {
                val set = texInfo.optInt("texCoord", 0)
                val uvKey = "TEXCOORD_$set"
                if (attrs.has(uvKey)) {
                    uvs = readAccessor(ctx, attrs.getInt(uvKey), 2)?.takeIf { it.size == vCount * 2 }
                    if (uvs != null) texture = readTextureImage(ctx, texInfo.optInt("index", -1))
                    if (texture == null) uvs = null
                }
            }

            out += Mesh(
                positions = pos, normals = nrm, colors = col, uvs = uvs, indices = idx,
                baseColor = base, emissive = emissive, texture = texture,
                doubleSided = mat?.optBoolean("doubleSided", false) ?: false,
                blend = mat?.optString("alphaMode", "OPAQUE") == "BLEND"
            )
        }
        return out
    }

    // ------------------------------------------------------------------------------ buffers ----

    private fun buffer(ctx: Ctx, i: Int): ByteBuffer? {
        ctx.buffers[i]?.let { return it }
        val b = ctx.root.optJSONArray("buffers")?.optJSONObject(i) ?: return null
        val uri = b.optString("uri", "")
        val data: ByteBuffer? = when {
            uri.isEmpty() -> ctx.glbBin
            uri.startsWith("data:") -> decodeDataUri(uri)?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
            else -> { ctx.notes += "external"; null }   // separate .bin file or URL: never fetched
        }
        if (data != null) ctx.buffers[i] = data
        return data
    }

    private class View(val buf: ByteBuffer, val offset: Long, val length: Long, val stride: Int)

    private fun view(ctx: Ctx, i: Int): View? {
        val v = ctx.root.optJSONArray("bufferViews")?.optJSONObject(i) ?: return null
        val buf = buffer(ctx, v.optInt("buffer", -1)) ?: return null
        val off = v.optLong("byteOffset", 0)
        val len = v.optLong("byteLength", 0)
        if (off < 0 || len < 0 || off + len > buf.capacity()) throw ModelException("bufferView out of range")
        return View(buf, off, len, v.optInt("byteStride", 0))
    }

    private fun compSize(type: Int) = when (type) {
        5120, 5121 -> 1; 5122, 5123 -> 2; 5125, 5126 -> 4
        else -> throw ModelException("componentType $type")
    }

    private fun typeComps(t: String) = when (t) {
        "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4; "MAT2" -> 4; "MAT3" -> 9; "MAT4" -> 16
        else -> throw ModelException("type $t")
    }

    private fun readComp(buf: ByteBuffer, at: Int, type: Int, normalized: Boolean): Float = when (type) {
        5126 -> buf.getFloat(at)
        5120 -> buf.get(at).toFloat().let { if (normalized) maxOf(it / 127f, -1f) else it }
        5121 -> (buf.get(at).toInt() and 0xFF).toFloat().let { if (normalized) it / 255f else it }
        5122 -> buf.getShort(at).toFloat().let { if (normalized) maxOf(it / 32767f, -1f) else it }
        5123 -> (buf.getShort(at).toInt() and 0xFFFF).toFloat().let { if (normalized) it / 65535f else it }
        5125 -> (buf.getInt(at).toLong() and 0xFFFFFFFFL).toFloat()
        else -> 0f
    }

    /** Reads an accessor as floats with [want] components per element (padding/truncating). */
    private fun readAccessor(ctx: Ctx, index: Int, want: Int): FloatArray? {
        val a = ctx.root.optJSONArray("accessors")?.optJSONObject(index) ?: return null
        val count = a.optLong("count", -1)
        if (count < 0 || count > ModelLimits.MAX_VERTICES) throw ModelException("accessor count")
        val ct = a.optInt("componentType")
        val comps = typeComps(a.optString("type"))
        val normalized = a.optBoolean("normalized", false)
        val out = FloatArray((count * want).toInt())

        if (a.has("bufferView")) {
            val v = view(ctx, a.getInt("bufferView")) ?: return null
            readInto(v, a.optLong("byteOffset", 0), count, ct, comps, normalized, want, out)
        }
        a.optJSONObject("sparse")?.let { sp -> applySparse(ctx, sp, ct, comps, normalized, want, count, out) }
        return out
    }

    private fun readInto(v: View, accOffset: Long, count: Long, ct: Int, comps: Int, normalized: Boolean, want: Int, out: FloatArray, dstIndex: IntArray? = null) {
        val cs = compSize(ct)
        val elem = cs * comps
        val stride = if (v.stride > 0) v.stride.toLong() else elem.toLong()
        if (stride < elem || stride > 252 && v.stride > 0) throw ModelException("stride")
        if (count == 0L) return
        val last = accOffset + stride * (count - 1) + elem
        if (accOffset < 0 || last > v.length) throw ModelException("accessor out of range")
        val buf = v.buf
        val n = minOf(comps, want)
        for (i in 0 until count) {
            val base = (v.offset + accOffset + stride * i).toInt()
            val dst = (dstIndex?.get(i.toInt())?.toLong() ?: i) * want
            for (c in 0 until n) out[(dst + c).toInt()] = readComp(buf, base + c * cs, ct, normalized)
        }
    }

    private fun applySparse(ctx: Ctx, sp: JSONObject, ct: Int, comps: Int, normalized: Boolean, want: Int, count: Long, out: FloatArray) {
        val n = sp.optLong("count", 0)
        if (n <= 0 || n > count) return
        val ix = sp.optJSONObject("indices") ?: return
        val vals = sp.optJSONObject("values") ?: return
        val iv = view(ctx, ix.optInt("bufferView", -1)) ?: return
        val tmp = FloatArray(n.toInt())
        readInto(iv, ix.optLong("byteOffset", 0), n, ix.optInt("componentType"), 1, false, 1, tmp)
        val dst = IntArray(n.toInt()) { tmp[it].toLong().also { d -> if (d < 0 || d >= count) throw ModelException("sparse index") }.toInt() }
        val vv = view(ctx, vals.optInt("bufferView", -1)) ?: return
        readInto(vv, vals.optLong("byteOffset", 0), n, ct, comps, normalized, want, out, dst)
    }

    private fun readIndices(ctx: Ctx, index: Int, vertexCount: Int): IntArray {
        val a = ctx.root.optJSONArray("accessors")?.optJSONObject(index) ?: throw ModelException("indices")
        val count = a.optLong("count", -1)
        if (count < 0 || count > ModelLimits.MAX_TRIANGLES * 3L) throw ModelException("index count")
        val ct = a.optInt("componentType")
        if (ct != 5121 && ct != 5123 && ct != 5125) throw ModelException("index type")
        val v = view(ctx, a.optInt("bufferView", -1)) ?: throw ModelException("indices view")
        val cs = compSize(ct)
        val off = a.optLong("byteOffset", 0)
        if (off < 0 || off + count * cs > v.length) throw ModelException("indices out of range")
        val out = IntArray(count.toInt())
        val start = (v.offset + off).toInt()
        val buf = v.buf
        for (i in 0 until count.toInt()) {
            val at = start + i * cs
            val x = when (ct) {
                5121 -> buf.get(at).toLong() and 0xFF
                5123 -> buf.getShort(at).toLong() and 0xFFFF
                else -> buf.getInt(at).toLong() and 0xFFFFFFFFL
            }
            if (x >= vertexCount) throw ModelException("index out of range")
            out[i] = x.toInt()
        }
        return out
    }

    private fun readColors(ctx: Ctx, index: Int, vCount: Int): FloatArray? {
        val a = ctx.root.optJSONArray("accessors")?.optJSONObject(index) ?: return null
        val comps = typeComps(a.optString("type"))
        val c = readAccessor(ctx, index, 4) ?: return null
        if (c.size != vCount * 4) return null
        if (comps == 3) { var i = 3; while (i < c.size) { c[i] = 1f; i += 4 } }
        return c
    }

    private fun readTextureImage(ctx: Ctx, texIndex: Int): ByteArray? {
        val tex = ctx.root.optJSONArray("textures")?.optJSONObject(texIndex) ?: return null
        val ext = tex.optJSONObject("extensions")
        val src = ext?.optJSONObject("EXT_texture_webp")?.optInt("source", -1)?.takeIf { it >= 0 }
            ?: tex.optInt("source", -1)
        val img = ctx.root.optJSONArray("images")?.optJSONObject(src) ?: return null
        if (img.has("bufferView")) {
            val v = view(ctx, img.getInt("bufferView")) ?: return null
            if (v.length > 64L * 1024 * 1024) return null
            val b = ByteArray(v.length.toInt())
            val dup = v.buf.duplicate(); dup.position(v.offset.toInt()); dup.get(b)
            return b
        }
        val uri = img.optString("uri", "")
        if (uri.startsWith("data:")) return decodeDataUri(uri)
        ctx.notes += "external"
        return null
    }

    // -------------------------------------------------------------------------------- utils ----

    fun decodeDataUri(uri: String): ByteArray? {
        val comma = uri.indexOf(',')
        if (comma < 0) return null
        val meta = uri.substring(5, comma)
        val payload = uri.substring(comma + 1)
        return try {
            if (meta.endsWith(";base64")) Base64.getMimeDecoder().decode(payload)
            else java.net.URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.ISO_8859_1)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun strip(i: IntArray): IntArray {
        if (i.size < 3) return IntArray(0)
        val out = IntArray((i.size - 2) * 3)
        for (k in 0 until i.size - 2) {
            val even = k % 2 == 0
            out[k * 3] = i[k]; out[k * 3 + 1] = if (even) i[k + 1] else i[k + 2]; out[k * 3 + 2] = if (even) i[k + 2] else i[k + 1]
        }
        return out
    }

    private fun fan(i: IntArray): IntArray {
        if (i.size < 3) return IntArray(0)
        val out = IntArray((i.size - 2) * 3)
        for (k in 1 until i.size - 1) { out[(k - 1) * 3] = i[0]; out[(k - 1) * 3 + 1] = i[k]; out[(k - 1) * 3 + 2] = i[k + 1] }
        return out
    }

    private fun flipWinding(i: IntArray) {
        var t = 0
        while (t + 2 < i.size) { val x = i[t + 1]; i[t + 1] = i[t + 2]; i[t + 2] = x; t += 3 }
    }

    private fun JSONArray?.ints(): List<Int> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { (opt(it) as? Number)?.toInt() }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }

    private fun JSONArray.floats(n: Int): FloatArray? {
        if (length() < n) return null
        return FloatArray(n) { optDouble(it, 0.0).toFloat() }
    }
}
