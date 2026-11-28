package io.github.alexvishnevsky.pbrview

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

/** One embedded texture of the generated asset. */
class Image(val bytes: ByteArray, val mime: String)

/**
 * Test shapes, emitted as an in-memory .glb that carries the material's three
 * textures (base colour, packed occlusion/roughness/metal, normal). Going
 * through glTF keeps everything on gltfio's stock PBR materials.
 *
 * UVs follow glTF (v grows downwards) and tangents point along +u with w = 1,
 * so OpenGL-style normal maps come out the right way up on every face.
 */
object Shapes {
    const val CUBE = 0
    const val SPHERE = 1
    const val PLANE = 2

    private class Mesh {
        val pos = ArrayList<Float>()
        val nrm = ArrayList<Float>()
        val tan = ArrayList<Float>()
        val uv = ArrayList<Float>()
        val idx = ArrayList<Int>()
        val count get() = pos.size / 3

        fun vertex(p: FloatArray, n: FloatArray, t: FloatArray, u: Float, v: Float) {
            p.forEach { pos += it }
            n.forEach { nrm += it }
            t.forEach { tan += it }
            tan += 1f
            uv += u
            uv += v
        }
    }

    /** A square face of half-size 0.5 centred at [c], facing [n], with +u along [r]. */
    private fun face(m: Mesh, c: FloatArray, n: FloatArray, r: FloatArray) {
        val up = floatArrayOf(
            n[1] * r[2] - n[2] * r[1],
            n[2] * r[0] - n[0] * r[2],
            n[0] * r[1] - n[1] * r[0],
        )
        val base = m.count
        for ((x, y) in listOf(-0.5f to -0.5f, 0.5f to -0.5f, 0.5f to 0.5f, -0.5f to 0.5f)) {
            val p = FloatArray(3) { c[it] + r[it] * x + up[it] * y }
            m.vertex(p, n, r, x + 0.5f, 0.5f - y)
        }
        m.idx += listOf(base, base + 1, base + 2, base, base + 2, base + 3)
    }

    private fun build(shape: Int): Mesh {
        val m = Mesh()
        when (shape) {
            CUBE -> {
                fun f(n: FloatArray, r: FloatArray) = face(m, FloatArray(3) { n[it] * 0.5f }, n, r)
                f(floatArrayOf(0f, 0f, 1f), floatArrayOf(1f, 0f, 0f))
                f(floatArrayOf(0f, 0f, -1f), floatArrayOf(-1f, 0f, 0f))
                f(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, -1f))
                f(floatArrayOf(-1f, 0f, 0f), floatArrayOf(0f, 0f, 1f))
                f(floatArrayOf(0f, 1f, 0f), floatArrayOf(1f, 0f, 0f))
                f(floatArrayOf(0f, -1f, 0f), floatArrayOf(1f, 0f, 0f))
            }
            SPHERE -> {
                val rows = 64
                val cols = 128
                for (i in 0..rows) {
                    val th = Math.PI * i / rows
                    for (j in 0..cols) {
                        val ph = 2 * Math.PI * j / cols
                        val n = floatArrayOf(
                            (sin(th) * sin(ph)).toFloat(), cos(th).toFloat(), (sin(th) * cos(ph)).toFloat(),
                        )
                        val t = floatArrayOf(cos(ph).toFloat(), 0f, (-sin(ph)).toFloat())
                        // u spans 0..2 so texels stay roughly square around the equator.
                        m.vertex(FloatArray(3) { n[it] * 0.5f }, n, t, 2f * j / cols, i.toFloat() / rows)
                    }
                }
                for (i in 0 until rows) for (j in 0 until cols) {
                    val a = i * (cols + 1) + j
                    val b = a + cols + 1
                    m.idx += listOf(a, b, b + 1, a, b + 1, a + 1)
                }
            }
            else -> face(m, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 1f), floatArrayOf(1f, 0f, 0f))
        }
        return m
    }

    fun glb(shape: Int, color: Image, orm: Image, normal: Image): ByteBuffer {
        val m = build(shape)
        val n = m.count
        val images = listOf(color, orm, normal)
        val sizes = intArrayOf(n * 12, n * 12, n * 16, n * 8, m.idx.size * 4)
        val offsets = IntArray(sizes.size)
        for (i in 1 until sizes.size) offsets[i] = offsets[i - 1] + sizes[i - 1]
        var end = offsets.last() + sizes.last()
        val imageOffsets = IntArray(3)
        for (i in 0 until 3) {
            imageOffsets[i] = end
            end = align4(end + images[i].bytes.size)
        }
        val bin = ByteBuffer.allocate(end).order(ByteOrder.LITTLE_ENDIAN)
        m.pos.forEach { bin.putFloat(it) }
        m.nrm.forEach { bin.putFloat(it) }
        m.tan.forEach { bin.putFloat(it) }
        m.uv.forEach { bin.putFloat(it) }
        m.idx.forEach { bin.putInt(it) }
        for (i in 0 until 3) {
            bin.position(imageOffsets[i])
            bin.put(images[i].bytes)
        }

        val views = StringBuilder()
        val targets = intArrayOf(34962, 34962, 34962, 34962, 34963)
        for (i in sizes.indices) {
            views.append("""{"buffer":0,"byteOffset":${offsets[i]},"byteLength":${sizes[i]},"target":${targets[i]}},""")
        }
        for (i in 0 until 3) {
            views.append("""{"buffer":0,"byteOffset":${imageOffsets[i]},"byteLength":${images[i].bytes.size}}""")
            if (i < 2) views.append(',')
        }
        val double = if (shape == PLANE) "true" else "false"
        val json = """
            {"asset":{"version":"2.0"},"scene":0,"scenes":[{"nodes":[0]}],
            "nodes":[{"mesh":0,"name":"Shape"}],
            "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"TANGENT":2,"TEXCOORD_0":3},"indices":4,"material":0}]}],
            "materials":[{"name":"Material","doubleSided":$double,
             "pbrMetallicRoughness":{"baseColorTexture":{"index":0},"metallicRoughnessTexture":{"index":1}},
             "occlusionTexture":{"index":1},"normalTexture":{"index":2}}],
            "textures":[{"source":0,"sampler":0},{"source":1,"sampler":0},{"source":2,"sampler":0}],
            "samplers":[{"magFilter":9729,"minFilter":9987,"wrapS":10497,"wrapT":10497}],
            "images":[{"bufferView":5,"mimeType":"${color.mime}"},{"bufferView":6,"mimeType":"${orm.mime}"},{"bufferView":7,"mimeType":"${normal.mime}"}],
            "accessors":[
            {"bufferView":0,"componentType":5126,"count":$n,"type":"VEC3","min":[-0.5,-0.5,-0.5],"max":[0.5,0.5,0.5]},
            {"bufferView":1,"componentType":5126,"count":$n,"type":"VEC3"},
            {"bufferView":2,"componentType":5126,"count":$n,"type":"VEC4"},
            {"bufferView":3,"componentType":5126,"count":$n,"type":"VEC2"},
            {"bufferView":4,"componentType":5125,"count":${m.idx.size},"type":"SCALAR"}],
            "bufferViews":[$views],
            "buffers":[{"byteLength":$end}]}
        """.trimIndent().replace("\n", "")
        var jsonBytes = json.toByteArray(Charsets.US_ASCII)
        if (jsonBytes.size % 4 != 0) {
            jsonBytes += ByteArray(4 - jsonBytes.size % 4) { ' '.code.toByte() }
        }
        val total = 12 + 8 + jsonBytes.size + 8 + end
        val out = ByteBuffer.allocateDirect(total).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x46546C67).putInt(2).putInt(total)
        out.putInt(jsonBytes.size).putInt(0x4E4F534A).put(jsonBytes)
        out.putInt(end).putInt(0x004E4942).put(bin.array())
        out.flip()
        return out
    }

    private fun align4(n: Int) = (n + 3) and 3.inv()
}
