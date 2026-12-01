package io.github.alexvishnevsky.pbrview

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

/** One embedded texture of the generated asset. */
class Image(val bytes: ByteArray, val mime: String)

/** Greyscale heights in 0..1, row 0 at the top of the image. */
class HeightField(val w: Int, val h: Int, val data: FloatArray) {
    /** Bilinear sample with wrap-around, in glTF UV space. */
    fun sample(u: Float, v: Float): Float {
        val x = u * w - 0.5f
        val y = v * h - 0.5f
        val x0 = Math.floorMod(Math.floor(x.toDouble()).toInt(), w)
        val y0 = Math.floorMod(Math.floor(y.toDouble()).toInt(), h)
        val fx = x - Math.floor(x.toDouble()).toFloat()
        val fy = y - Math.floor(y.toDouble()).toFloat()
        val x1 = (x0 + 1) % w
        val y1 = (y0 + 1) % h
        val a = data[y0 * w + x0] + (data[y0 * w + x1] - data[y0 * w + x0]) * fx
        val b = data[y1 * w + x0] + (data[y1 * w + x1] - data[y1 * w + x0]) * fx
        return a + (b - a) * fy
    }
}

/**
 * Real geometry displacement: vertices move along their normal by the height
 * map, sampled through the same tiling/rotation as the textures. Filament has
 * no tessellation shaders, so the mesh is simply generated dense.
 */
class Displacement(
    val field: HeightField,
    /** Height range, in units of the object's size (1 = its full width). */
    val amount: Float,
    /** Height value that stays on the original surface. */
    val mid: Float,
    val tile: Float,
    val rotationDeg: Float,
    /** Rebuild normals from the displaced surface (when there is no normal map). */
    val geometricNormals: Boolean,
)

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
        /** 0..1: how much displacement a vertex takes; 0 along seams so they stay closed. */
        val fade = ArrayList<Float>()
        val count get() = pos.size / 3

        fun vertex(p: FloatArray, n: FloatArray, t: FloatArray, u: Float, v: Float, f: Float = 1f) {
            fade += f
            p.forEach { pos += it }
            n.forEach { nrm += it }
            t.forEach { tan += it }
            tan += 1f
            uv += u
            uv += v
        }
    }

    private fun smooth(x: Float) = (x / 0.04f).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

    /**
     * A square face of half-size 0.5 centred at [c], facing [n], with +u along
     * [r], split into [seg] x [seg] quads. [seams] fades displacement out at
     * its edges (cube) so neighbouring faces meet without cracks.
     */
    private fun face(m: Mesh, c: FloatArray, n: FloatArray, r: FloatArray, seg: Int, seams: Boolean) {
        val up = floatArrayOf(
            n[1] * r[2] - n[2] * r[1],
            n[2] * r[0] - n[0] * r[2],
            n[0] * r[1] - n[1] * r[0],
        )
        val base = m.count
        for (iy in 0..seg) {
            val v = iy.toFloat() / seg
            for (ix in 0..seg) {
                val u = ix.toFloat() / seg
                val x = u - 0.5f
                val y = 0.5f - v
                val p = FloatArray(3) { c[it] + r[it] * x + up[it] * y }
                val f = if (seams) smooth(minOf(u, 1 - u, v, 1 - v)) else 1f
                m.vertex(p, n, r, u, v, f)
            }
        }
        for (iy in 0 until seg) for (ix in 0 until seg) {
            val a = base + iy * (seg + 1) + ix
            val b = a + seg + 1
            // a = top-left; counter-clockwise seen from outside.
            m.idx += listOf(a, b, b + 1, a, b + 1, a + 1)
        }
    }

    private fun build(shape: Int, res: Int): Mesh {
        val m = Mesh()
        when (shape) {
            CUBE -> {
                val seg = maxOf(1, res / 2)
                fun f(n: FloatArray, r: FloatArray) = face(m, FloatArray(3) { n[it] * 0.5f }, n, r, seg, true)
                f(floatArrayOf(0f, 0f, 1f), floatArrayOf(1f, 0f, 0f))
                f(floatArrayOf(0f, 0f, -1f), floatArrayOf(-1f, 0f, 0f))
                f(floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, -1f))
                f(floatArrayOf(-1f, 0f, 0f), floatArrayOf(0f, 0f, 1f))
                f(floatArrayOf(0f, 1f, 0f), floatArrayOf(1f, 0f, 0f))
                f(floatArrayOf(0f, -1f, 0f), floatArrayOf(1f, 0f, 0f))
            }
            SPHERE -> {
                val rows = maxOf(8, res / 2)
                val cols = maxOf(16, res)
                for (i in 0..rows) {
                    val th = Math.PI * i / rows
                    val v = i.toFloat() / rows
                    for (j in 0..cols) {
                        val ph = 2 * Math.PI * j / cols
                        val n = floatArrayOf(
                            (sin(th) * sin(ph)).toFloat(), cos(th).toFloat(), (sin(th) * cos(ph)).toFloat(),
                        )
                        val t = floatArrayOf(cos(ph).toFloat(), 0f, (-sin(ph)).toFloat())
                        // u spans 0..2 so texels stay roughly square around the equator;
                        // the poles get no displacement so they stay closed.
                        m.vertex(FloatArray(3) { n[it] * 0.5f }, n, t, 2f * j / cols, v, smooth(minOf(v, 1 - v) * 0.5f))
                    }
                }
                for (i in 0 until rows) for (j in 0 until cols) {
                    val a = i * (cols + 1) + j
                    val b = a + cols + 1
                    m.idx += listOf(a, b, b + 1, a, b + 1, a + 1)
                }
            }
            else -> face(m, floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 1f), floatArrayOf(1f, 0f, 0f), maxOf(1, res), false)
        }
        return m
    }

    private fun displace(m: Mesh, d: Displacement) {
        val a = Math.toRadians(d.rotationDeg.toDouble())
        val c = (d.tile * Math.cos(a)).toFloat()
        val s = (d.tile * Math.sin(a)).toFloat()
        for (i in 0 until m.count) {
            val f = m.fade[i]
            if (f <= 0f) continue
            // Same UV transform the material applies to the textures.
            val u = m.uv[i * 2] - 0.5f
            val v = m.uv[i * 2 + 1] - 0.5f
            val h = d.field.sample(c * u - s * v + 0.5f, s * u + c * v + 0.5f)
            val k = d.amount * (h - d.mid) * f
            for (j in 0 until 3) m.pos[i * 3 + j] = m.pos[i * 3 + j] + m.nrm[i * 3 + j] * k
        }
        if (!d.geometricNormals) return
        val acc = FloatArray(m.count * 3)
        for (t in 0 until m.idx.size / 3) {
            val i0 = m.idx[t * 3]
            val i1 = m.idx[t * 3 + 1]
            val i2 = m.idx[t * 3 + 2]
            val e1 = FloatArray(3) { m.pos[i1 * 3 + it] - m.pos[i0 * 3 + it] }
            val e2 = FloatArray(3) { m.pos[i2 * 3 + it] - m.pos[i0 * 3 + it] }
            val nx = e1[1] * e2[2] - e1[2] * e2[1]
            val ny = e1[2] * e2[0] - e1[0] * e2[2]
            val nz = e1[0] * e2[1] - e1[1] * e2[0]
            for (i in intArrayOf(i0, i1, i2)) {
                acc[i * 3] += nx
                acc[i * 3 + 1] += ny
                acc[i * 3 + 2] += nz
            }
        }
        for (i in 0 until m.count) {
            val len = Math.sqrt((acc[i * 3] * acc[i * 3] + acc[i * 3 + 1] * acc[i * 3 + 1] + acc[i * 3 + 2] * acc[i * 3 + 2]).toDouble()).toFloat()
            if (len < 1e-12f) continue
            val n = FloatArray(3) { acc[i * 3 + it] / len }
            for (j in 0 until 3) m.nrm[i * 3 + j] = n[j]
            // Keep the tangent perpendicular to the new normal.
            val dot = m.tan[i * 4] * n[0] + m.tan[i * 4 + 1] * n[1] + m.tan[i * 4 + 2] * n[2]
            val t = FloatArray(3) { m.tan[i * 4 + it] - n[it] * dot }
            val tl = Math.sqrt((t[0] * t[0] + t[1] * t[1] + t[2] * t[2]).toDouble()).toFloat()
            if (tl > 1e-6f) for (j in 0 until 3) m.tan[i * 4 + j] = t[j] / tl
        }
    }

    fun glb(shape: Int, res: Int, color: Image, orm: Image, normal: Image, displacement: Displacement?): ByteBuffer {
        val m = build(shape, if (displacement == null) minOf(res, 128) else res)
        displacement?.let { displace(m, it) }
        var lo = FloatArray(3) { Float.MAX_VALUE }
        var hi = FloatArray(3) { -Float.MAX_VALUE }
        for (i in 0 until m.count) for (j in 0 until 3) {
            lo[j] = minOf(lo[j], m.pos[i * 3 + j])
            hi[j] = maxOf(hi[j], m.pos[i * 3 + j])
        }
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
            {"bufferView":0,"componentType":5126,"count":$n,"type":"VEC3","min":[${lo.joinToString(",")}],"max":[${hi.joinToString(",")}]},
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
