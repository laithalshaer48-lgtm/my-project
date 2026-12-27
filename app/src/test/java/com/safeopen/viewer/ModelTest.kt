package com.safeopen.viewer

import com.safeopen.viewer.model.ModelException
import com.safeopen.viewer.model.ModelLoader
import com.safeopen.viewer.security.FileKind
import com.safeopen.viewer.security.FindingCode
import com.safeopen.viewer.security.Scanner
import com.safeopen.viewer.security.TarInspector
import com.safeopen.viewer.security.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

class ModelTest {

    @get:Rule val tmp = TemporaryFolder()

    /** One triangle: 3 float positions, ubyte normalized RGBA colours, ushort indices. */
    private fun glb(json: String, bin: ByteArray): ByteArray {
        val j = json.toByteArray().let { it + ByteArray((4 - it.size % 4) % 4) { ' '.code.toByte() } }
        val b = bin + ByteArray((4 - bin.size % 4) % 4)
        val total = 12 + 8 + j.size + 8 + b.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67); putInt(2); putInt(total)
            putInt(j.size); putInt(0x4E4F534A); put(j)
            putInt(b.size); putInt(0x004E4942); put(b)
        }.array()
    }

    private fun triangleBin(i2: Int = 2): ByteArray = ByteBuffer.allocate(36 + 12 + 6).order(ByteOrder.LITTLE_ENDIAN).apply {
        for (v in floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)) putFloat(v)
        for (c in 0 until 3) { put(255.toByte()); put(0); put(0); put(255.toByte()) }
        putShort(0); putShort(1); putShort(i2.toShort())
    }.array()

    private fun triangleJson(extra: String = "", posCount: Int = 3) = """
        {"asset":{"version":"2.0"},$extra
         "scene":0,"scenes":[{"nodes":[0]}],
         "nodes":[{"mesh":0,"translation":[10,0,0]}],
         "materials":[{"pbrMetallicRoughness":{"baseColorFactor":[0.5,0.5,0.5,1]},"emissiveFactor":[1,0,0]}],
         "meshes":[{"primitives":[{"attributes":{"POSITION":0,"COLOR_0":1},"indices":2,"material":0}]}],
         "buffers":[{"byteLength":54}],
         "bufferViews":[{"buffer":0,"byteOffset":0,"byteLength":36},{"buffer":0,"byteOffset":36,"byteLength":12},{"buffer":0,"byteOffset":48,"byteLength":6}],
         "accessors":[{"bufferView":0,"componentType":5126,"count":$posCount,"type":"VEC3"},
                      {"bufferView":1,"componentType":5121,"normalized":true,"count":3,"type":"VEC4"},
                      {"bufferView":2,"componentType":5123,"count":3,"type":"SCALAR"}]}
    """.trimIndent()

    private fun file(name: String, bytes: ByteArray) = tmp.newFile(name).apply { writeBytes(bytes) }

    @Test fun glbLoadsWithTransformColoursAndMaterial() {
        val f = file("character.glb", glb(triangleJson(), triangleBin()))
        val r = Scanner.scan(f, f.name)
        assertEquals(FileKind.MODEL_3D, r.kind)
        assertEquals(Verdict.SAFE, r.verdict)

        val m = ModelLoader.load(f, "glb")
        assertEquals(1, m.triangleCount)
        val mesh = m.meshes[0]
        assertEquals(10f, mesh.positions[0], 1e-6f)       // node translation baked in
        assertEquals(1f, mesh.colors!![0], 1e-6f)          // normalized ubyte → 1.0
        assertEquals(0.5f, mesh.baseColor[0], 1e-6f)
        assertEquals(1f, mesh.emissive[0], 1e-6f)
        assertEquals(1f, mesh.normals[2], 1e-5f)           // computed normal points +Z
    }

    @Test fun glbWithoutExtensionIsStillDetected() {
        val f = file("model.bin", glb(triangleJson(), triangleBin()))
        assertEquals(FileKind.MODEL_3D, Scanner.scan(f, f.name).kind)
    }

    @Test fun hostileIndexIsRejected() {
        val f = file("bad.glb", glb(triangleJson(), triangleBin(i2 = 60000)))
        try { ModelLoader.load(f, "glb"); fail() } catch (e: ModelException) { assertTrue(e.message!!.contains("index")) }
    }

    @Test fun accessorPastBufferIsRejected() {
        val f = file("bad2.glb", glb(triangleJson(posCount = 1000), triangleBin()))
        try { ModelLoader.load(f, "glb"); fail() } catch (e: ModelException) { }
    }

    @Test fun dracoIsReportedAsUnsupported() {
        val f = file("draco.glb", glb(triangleJson("\"extensionsRequired\":[\"KHR_draco_mesh_compression\"],"), triangleBin()))
        try { ModelLoader.load(f, "glb"); fail() } catch (e: ModelException) { assertTrue(e.message!!.startsWith("compressed")) }
    }

    @Test fun remoteUrisAreReportedAndNeverFetched() {
        val json = triangleJson().replace("\"buffers\":[{\"byteLength\":54}]",
            "\"buffers\":[{\"byteLength\":54}],\"images\":[{\"uri\":\"https://tracker.example/p.png\"},{\"uri\":\"../../etc/passwd\"}]")
        val f = file("remote.glb", glb(json, triangleBin()))
        val r = Scanner.scan(f, f.name)
        assertTrue(r.findings.any { it.code == FindingCode.EXTERNAL_LINKS })
        assertTrue(r.findings.any { it.code == FindingCode.ZIP_PATH_TRAVERSAL })
        assertEquals(1, ModelLoader.load(f, "glb").triangleCount)
    }

    @Test fun programHiddenInModelIsDangerous() {
        val bin = triangleBin() + "MZ\u0090\u0000This program cannot be run in DOS mode.".toByteArray(Charsets.ISO_8859_1)
        val f = file("evil.glb", glb(triangleJson(), bin))
        assertEquals(Verdict.DANGEROUS, Scanner.scan(f, f.name).verdict)
    }

    @Test fun gltfTextWithDataUri() {
        val b64 = java.util.Base64.getEncoder().encodeToString(triangleBin())
        val json = triangleJson().replace("\"buffers\":[{\"byteLength\":54}]", "\"buffers\":[{\"byteLength\":54,\"uri\":\"data:application/octet-stream;base64,$b64\"}]")
        val f = file("scene.gltf", json.toByteArray())
        assertEquals(FileKind.MODEL_3D, Scanner.scan(f, f.name).kind)
        assertEquals(1, ModelLoader.load(f, "gltf").triangleCount)
    }

    @Test fun binaryAndAsciiStl() {
        val bin = ByteBuffer.allocate(84 + 50).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(ByteArray(80)); putInt(1)
            for (v in floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)) putFloat(v)
            putShort(0)
        }.array()
        val b = file("part.stl", bin)
        assertEquals(FileKind.MODEL_3D, Scanner.scan(b, b.name).kind)
        assertEquals(1, ModelLoader.load(b, "stl").triangleCount)

        val a = file("ascii.stl", """
            solid t
              facet normal 0 0 1
                outer loop
                  vertex 0 0 0
                  vertex 1 0 0
                  vertex 0 1 0
                endloop
              endfacet
            endsolid t
        """.trimIndent().toByteArray())
        assertEquals(FileKind.MODEL_3D, Scanner.scan(a, a.name).kind)
        assertEquals(1, ModelLoader.load(a, "stl").triangleCount)
    }

    @Test fun objQuadWithNegativeIndices() {
        val f = file("box.obj", "# test\nv 0 0 0\nv 1 0 0\nv 1 1 0\nv 0 1 0\nf -4 -3 -2 -1\nf 1 2 99\n".toByteArray())
        assertEquals(FileKind.MODEL_3D, Scanner.scan(f, f.name).kind)
        assertEquals(2, ModelLoader.load(f, "obj").triangleCount)   // the bad face is skipped
    }

    private fun tar(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, data) in entries) {
            val h = ByteArray(512)
            name.toByteArray().copyInto(h, 0)
            "%011o".format(data.size).toByteArray().copyInto(h, 124)
            h[156] = '0'.code.toByte()
            "ustar".toByteArray().copyInto(h, 257)
            out.write(h); out.write(data); out.write(ByteArray((512 - data.size % 512) % 512))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    @Test fun tarIsListedAndChecked() {
        val f = file("a.tar", tar("docs/readme.txt" to "hello".toByteArray(), "../../evil.exe" to ByteArray(10)))
        val r = Scanner.scan(f, f.name)
        assertEquals(FileKind.TAR, r.kind)
        assertEquals(Verdict.DANGEROUS, r.verdict)
        assertTrue(r.findings.any { it.code == FindingCode.ZIP_PATH_TRAVERSAL })
        val l = TarInspector.list(f, 100)
        assertEquals(listOf("docs/readme.txt", "../../evil.exe"), l.entries.map { it.name })
        assertEquals(5L, l.entries[0].size)
    }

    @Test fun gzipOpensInsteadOfBeingBlocked() {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write("hello".toByteArray()) }
        val f = file("notes.txt.gz", bos.toByteArray())
        val r = Scanner.scan(f, f.name)
        assertEquals(FileKind.GZIP, r.kind)
        assertEquals(Verdict.SAFE, r.verdict)
    }

    /** Optional: run against a real model with -Dmodel.path=/path/to/file.glb */
    @Test fun realModelIfProvided() {
        val p = System.getProperty("model.path") ?: System.getenv("MODEL_PATH") ?: return
        val f = File(p)
        val r = Scanner.scan(f, f.name)
        println("scan: ${r.kind} ${r.verdict} ${r.findings}")
        val m = ModelLoader.load(f, Scanner.extensionOf(f.name))
        println("meshes=${m.meshes.size} triangles=${m.triangleCount} bounds=${m.bounds().toList()} notes=${m.notes}")
        assertEquals(FileKind.MODEL_3D, r.kind)
        assertTrue(m.triangleCount > 0)
    }
}
