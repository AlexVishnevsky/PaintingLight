package io.github.alexvishnevsky.pbrview

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** A finished asset plus what the live material parameters need to know about it. */
class BuiltMaterial(val glb: ByteBuffer, val hasRough: Boolean, val hasMetal: Boolean, val displaced: Boolean)

/**
 * Turns whatever the user picked (loose image files and/or texture-pack ZIPs)
 * into the three textures gltfio wants. Maps are recognised by file name
 * (ambientCG, Poly Haven, Quixel-style names), then cropped, downscaled and
 * packed: R = occlusion, G = roughness, B = metalness.
 *
 * All decoding runs on one worker thread; results come back on the main thread.
 */
class MaterialStore(
    private val context: Context,
    private val onReady: (BuiltMaterial) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    enum class Slot(val title: String, val keys: Set<String>) {
        COLOR("Колір", setOf("color", "colour", "albedo", "basecolor", "diffuse", "diff", "col", "base")),
        NORMAL("Нормаль", setOf("normal", "normalgl", "normaldx", "nor", "nrm", "norm", "nml")),
        ROUGH("Шорсткість", setOf("roughness", "rough", "rgh")),
        GLOSS("Глянець (інверсія шорсткості)", setOf("gloss", "glossiness")),
        METAL("Металевість", setOf("metalness", "metallic", "metal", "met")),
        AO("Ambient occlusion", setOf("ao", "ambientocclusion", "occlusion", "occ")),
        ARM("Пакет AO/Rough/Metal", setOf("arm", "orm")),
        HEIGHT("Висота (рельєф)", setOf("height", "heightmap", "disp", "displacement", "displace", "bump", "depth")),
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs = context.getSharedPreferences("material", Context.MODE_PRIVATE)

    /** What each slot currently resolves to, for display. Main thread only. */
    val assigned = linkedMapOf<Slot, String>()

    private var sources: List<String> = prefs.getString("sources", "")!!.split('\n').filter { it.isNotEmpty() }
    private val overrides = HashMap<Slot, String>().apply {
        for (slot in Slot.entries) prefs.getString("slot." + slot.name, null)?.let { put(slot, it) }
    }

    /**
     * Per-map region of its source image: four corners (top-left, top-right,
     * bottom-right, bottom-left) as x,y fractions. A non-rectangular quad is
     * warped back to a rectangle, which undoes perspective. Absent = whole image.
     */
    private val quads = HashMap<Slot, FloatArray>().apply {
        for (slot in Slot.entries) {
            val v = prefs.getString("quad." + slot.name, null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            if (v != null && v.size == 8) put(slot, v.toFloatArray())
        }
    }

    /** The file each map was last read from (ref string), for the corner editor. */
    @Volatile private var refs: Map<Slot, String> = emptyMap()

    fun quadOf(slot: Slot): FloatArray = quads[slot]?.copyOf() ?: WHOLE.copyOf()

    // Worker-side cache of the last packed textures, so a shape change is cheap.
    private var cache: Triple<Image, Image, Image>? = null
    private var cacheRough = false
    private var cacheMetal = false
    private var cacheHeight: HeightField? = null
    private var cacheHasNormal = false
    private var pendingRepack = true
    private val debounced = Runnable { submit() }

    fun setSources(uris: List<Uri>) {
        uris.forEach { keep(it) }
        sources = uris.map { it.toString() }
        overrides.clear()
        quads.clear()
        prefs.edit().clear().putString("sources", sources.joinToString("\n")).apply()
        rebuild(true, now = true)
    }

    fun setOverride(slot: Slot, uri: Uri) {
        keep(uri)
        overrides[slot] = uri.toString()
        // A newly picked file starts out whole.
        quads.remove(slot)
        prefs.edit().putString("slot." + slot.name, uri.toString()).remove("quad." + slot.name).apply()
        rebuild(true, now = true)
    }

    /** Removes a map (it falls back to its default) until a file is picked for it again. */
    fun removeSlot(slot: Slot) {
        overrides[slot] = NONE
        prefs.edit().putString("slot." + slot.name, NONE).apply()
        rebuild(true, now = true)
    }

    /** Uses only [quad] (corners as fractions) of this map's file; null for the whole image. */
    fun setQuad(slot: Slot, quad: FloatArray?) {
        val edit = prefs.edit()
        if (quad == null || quad.contentEquals(WHOLE)) {
            quads.remove(slot)
            edit.remove("quad." + slot.name)
        } else {
            quads[slot] = quad.copyOf()
            edit.putString("quad." + slot.name, quad.joinToString(","))
        }
        edit.apply()
        rebuild(true, now = true)
    }

    /** Decodes the file behind [slot] at preview size, off the main thread. */
    fun preview(slot: Slot, maxSize: Int, done: (Bitmap?) -> Unit) {
        worker.execute {
            val bitmap = try {
                refs[slot]?.let { decodeWhole(read(it), maxSize) }
            } catch (e: Throwable) {
                null
            }
            main.post { done(bitmap) }
        }
    }

    /**
     * One image holding four maps in a 2x2 grid: colour, normal / roughness, AO.
     * Each quarter is pulled in slightly so the seam between them never shows.
     */
    fun setAtlas(uri: Uri) {
        keep(uri)
        sources = emptyList()
        overrides.clear()
        quads.clear()
        val edit = prefs.edit().clear()
        val layout = listOf(Slot.COLOR, Slot.NORMAL, Slot.ROUGH, Slot.AO)
        for ((i, slot) in layout.withIndex()) {
            overrides[slot] = uri.toString()
            quads[slot] = quarter(i)
            edit.putString("slot." + slot.name, uri.toString())
                .putString("quad." + slot.name, quarter(i).joinToString(","))
        }
        edit.apply()
        rebuild(true, now = true)
    }

    fun clear() {
        sources = emptyList()
        overrides.clear()
        quads.clear()
        prefs.edit().clear().apply()
        rebuild(true, now = true)
    }

    /** Re-emits the asset; [repack] re-reads and re-processes the images too. */
    fun rebuild(repack: Boolean, now: Boolean = false) {
        pendingRepack = pendingRepack || repack
        main.removeCallbacks(debounced)
        if (now) submit() else main.postDelayed(debounced, 350)
    }

    fun shutdown() = worker.shutdown()

    private fun submit() {
        val repack = pendingRepack
        pendingRepack = false
        val shape = Settings[P.SHAPE].roundToInt()
        onStatus("Обробка…")
        worker.execute {
            try {
                var names: Map<Slot, String>? = null
                if (repack || cache == null) names = pack()
                val (c, o, n) = cache!!
                val field = cacheHeight
                val amount = Settings[P.DISP]
                val disp = if (field != null && amount != 0f) {
                    Displacement(field, amount, Settings[P.DISP_MID], Settings[P.TILE], Settings[P.UV_ROT], !cacheHasNormal)
                } else {
                    null
                }
                val res = Settings[P.MESH_RES].roundToInt()
                val built = BuiltMaterial(Shapes.glb(shape, res, c, o, n, disp), cacheRough, cacheMetal, disp != null)
                main.post {
                    if (names != null) {
                        assigned.clear()
                        assigned.putAll(names)
                    }
                    onReady(built)
                    onStatus(if (assigned.isEmpty()) "Тестовий матеріал. Відкрий текстури або ZIP." else "Готово")
                }
            } catch (e: Throwable) {
                Log.e("PbrView", "Material build failed", e)
                main.post { onStatus("Помилка: ${e.message ?: e}") }
            }
        }
    }

    // ---- worker ------------------------------------------------------------

    private class Found(val ref: String, val name: String)

    private fun pack(): Map<Slot, String> {
        val found = HashMap<Slot, Found>()
        var dx = false
        fun offer(ref: String, name: String) {
            val slot = classify(name) ?: return
            val old = found[slot]
            // Prefer the OpenGL normal map when a pack ships both.
            if (old == null || (slot == Slot.NORMAL && isDx(old.name) && !isDx(name))) found[slot] = Found(ref, name)
        }
        for (src in sources) {
            val uri = Uri.parse(src)
            val name = displayName(uri)
            if (name.lowercase().endsWith(".zip")) {
                zipEntries(uri).forEach { offer("$src!$it", it.substringAfterLast('/')) }
            } else {
                offer(src, name)
            }
        }
        // A lone picked image with an unrecognised name is taken as the colour map.
        if (found.isEmpty() && sources.size == 1 && !displayName(Uri.parse(sources[0])).lowercase().endsWith(".zip")) {
            found[Slot.COLOR] = Found(sources[0], displayName(Uri.parse(sources[0])))
        }
        for ((slot, ref) in overrides) {
            if (ref == NONE) found.remove(slot) else found[slot] = Found(ref, displayName(Uri.parse(ref)))
        }
        found[Slot.NORMAL]?.let { dx = isDx(it.name) }
        refs = found.mapValues { it.value.ref }

        val maxRes = Settings[P.MAX_RES].roundToInt()
        fun load(slot: Slot): Bitmap? = found[slot]?.let { decode(read(it.ref), maxRes, quads[slot]) }

        val color = load(Slot.COLOR) ?: if (found.isEmpty()) checker() else solid(200, 200, 200)
        val normal = load(Slot.NORMAL)
        val rough = load(Slot.ROUGH)
        val gloss = if (rough == null) load(Slot.GLOSS) else null
        val metal = load(Slot.METAL)
        val ao = load(Slot.AO)
        val arm = load(Slot.ARM)
        val height = load(Slot.HEIGHT) ?: when (Settings[P.HEIGHT_FROM].roundToInt()) {
            1 -> ao ?: arm
            2 -> found[Slot.COLOR]?.let { color }
            else -> null
        }
        cacheHeight = height?.let { heightField(it) }
        cacheHasNormal = normal != null

        // Packed map: every channel at one size, taken from the first map present.
        val ref = listOfNotNull(rough, gloss, metal, ao, arm).firstOrNull()
        val w = ref?.width ?: 4
        val h = ref?.height ?: 4
        fun px(b: Bitmap?): IntArray? = b?.let {
            val s = if (it.width == w && it.height == h) it else Bitmap.createScaledBitmap(it, w, h, true)
            IntArray(w * h).also { a -> s.getPixels(a, 0, w, 0, 0, w, h) }
        }
        val pr = px(rough)
        val pg = px(gloss)
        val pm = px(metal)
        val pa = px(ao)
        val parm = px(arm)
        val orm = IntArray(w * h)
        for (i in orm.indices) {
            val o = pa?.let { Color.red(it[i]) } ?: parm?.let { Color.red(it[i]) } ?: 255
            val r = pr?.let { Color.red(it[i]) } ?: pg?.let { 255 - Color.red(it[i]) }
                ?: parm?.let { Color.green(it[i]) } ?: 255
            val m = pm?.let { Color.red(it[i]) } ?: parm?.let { Color.blue(it[i]) } ?: 255
            orm[i] = Color.rgb(o, r, m)
        }
        cacheRough = pr != null || pg != null || parm != null
        cacheMetal = pm != null || parm != null
        val ormBitmap = Bitmap.createBitmap(orm, w, h, Bitmap.Config.ARGB_8888)

        val flip = dx != Settings.on(P.NORMAL_FLIP)
        val normalBitmap = when {
            normal == null -> solid(128, 128, 255)
            flip -> invertGreen(normal)
            else -> normal
        }
        cache = Triple(jpeg(color), jpeg(ormBitmap), jpeg(normalBitmap))

        return found.mapValues { (slot, f) ->
            val area = quads[slot]?.let { " [${describe(it)}]" } ?: ""
            if (slot == Slot.NORMAL && dx) "${f.name}$area (DirectX, перевернуто)" else f.name + area
        }.toSortedMap(compareBy { it.ordinal })
    }

    private fun classify(fileName: String): Slot? {
        val lower = fileName.lowercase()
        if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp"))) {
            return null
        }
        val tokens = lower.substringBeforeLast('.').split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        // The last meaningful token names the map ("Metal032_2K_Color" is a colour map).
        for (token in tokens.asReversed()) {
            if (token in IGNORED) return null
            Slot.entries.firstOrNull { token in it.keys }?.let { return it }
        }
        return null
    }

    private fun isDx(name: String): Boolean {
        val lower = name.lowercase()
        return "normaldx" in lower || Regex("(^|[^a-z])(dx|directx)([^a-z]|$)").containsMatchIn(lower)
    }

    private fun read(ref: String): ByteArray {
        val bang = ref.indexOf('!')
        val resolver = context.contentResolver
        if (bang < 0) return resolver.openInputStream(Uri.parse(ref))!!.use { it.readBytes() }
        val entry = ref.substring(bang + 1)
        ZipInputStream(resolver.openInputStream(Uri.parse(ref.substring(0, bang)))!!).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.name == entry) return zip.readBytes()
            }
        }
        error("$entry не знайдено в архіві")
    }

    private fun zipEntries(uri: Uri): List<String> {
        val out = ArrayList<String>()
        ZipInputStream(context.contentResolver.openInputStream(uri)!!).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (!e.isDirectory && !e.name.substringAfterLast('/').startsWith(".")) out += e.name
            }
        }
        return out
    }

    private fun decodeWhole(bytes: ByteArray, maxSize: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSize) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        })!!
    }

    /**
     * Decodes within [maxRes]: first the map's own [quad] of the file (warped
     * flat if it is not a rectangle), then the global crop window inside that.
     */
    private fun decode(bytes: ByteArray, maxRes: Int, quad: FloatArray?): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0) { "Формат не підтримується (потрібні JPG/PNG/WebP)" }
        val size = Settings[P.CROP_SIZE]
        val q = quad ?: WHOLE
        val part = max(
            max(q[0], max(q[2], max(q[4], q[6]))) - minOf(q[0], q[2], q[4], q[6]),
            max(q[1], max(q[3], max(q[5], q[7]))) - minOf(q[1], q[3], q[5], q[7]),
        ).coerceIn(0.01f, 1f)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) * part * size / (sample * 2) >= maxRes) sample *= 2
        var full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })!!
        if (quad != null) full = warp(full, quad)
        var out = full
        if (size < 0.999f) {
            val cw = max(1, (full.width * size).roundToInt())
            val ch = max(1, (full.height * size).roundToInt())
            val x = ((full.width - cw) * Settings[P.CROP_X]).roundToInt()
            val y = ((full.height - ch) * Settings[P.CROP_Y]).roundToInt()
            out = Bitmap.createBitmap(full, x, y, cw, ch)
        }
        val longest = max(out.width, out.height)
        if (longest > maxRes) {
            val k = maxRes.toFloat() / longest
            out = Bitmap.createScaledBitmap(out, max(1, (out.width * k).roundToInt()), max(1, (out.height * k).roundToInt()), true)
        }
        return out
    }

    /** Luminance of [b] at up to 1024 px, softened by the blur setting. */
    private fun heightField(b: Bitmap): HeightField {
        val longest = max(b.width, b.height)
        val s = if (longest > 1024) {
            val k = 1024f / longest
            Bitmap.createScaledBitmap(b, max(1, (b.width * k).roundToInt()), max(1, (b.height * k).roundToInt()), true)
        } else {
            b
        }
        val w = s.width
        val h = s.height
        val p = IntArray(w * h)
        s.getPixels(p, 0, w, 0, 0, w, h)
        var data = FloatArray(w * h) {
            val c = p[it]
            (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
        }
        // Separable box blur, wrapping like the texture does.
        val radius = Settings[P.HEIGHT_BLUR].roundToInt()
        if (radius > 0) {
            val tmp = FloatArray(w * h)
            val n = 2 * radius + 1
            for (y in 0 until h) for (x in 0 until w) {
                var sum = 0f
                for (k in -radius..radius) sum += data[y * w + Math.floorMod(x + k, w)]
                tmp[y * w + x] = sum / n
            }
            val out = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                var sum = 0f
                for (k in -radius..radius) sum += tmp[Math.floorMod(y + k, h) * w + x]
                out[y * w + x] = sum / n
            }
            data = out
        }
        return HeightField(w, h, data)
    }

    /** Maps the quad's corners onto a rectangle of roughly the quad's own size. */
    private fun warp(src: Bitmap, q: FloatArray): Bitmap {
        val p = FloatArray(8) { if (it % 2 == 0) q[it] * src.width else q[it] * src.height }
        fun d(a: Int, b: Int) = Math.hypot((p[a] - p[b]).toDouble(), (p[a + 1] - p[b + 1]).toDouble()).toFloat()
        val w = max(d(0, 2), d(6, 4)).roundToInt().coerceIn(1, 8192)
        val h = max(d(0, 6), d(2, 4)).roundToInt().coerceIn(1, 8192)
        val m = Matrix()
        m.setPolyToPoly(p, 0, floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    private fun invertGreen(b: Bitmap): Bitmap {
        val p = IntArray(b.width * b.height)
        b.getPixels(p, 0, b.width, 0, 0, b.width, b.height)
        for (i in p.indices) {
            val c = p[i]
            p[i] = Color.rgb(Color.red(c), 255 - Color.green(c), Color.blue(c))
        }
        return Bitmap.createBitmap(p, b.width, b.height, Bitmap.Config.ARGB_8888)
    }

    private fun solid(r: Int, g: Int, b: Int): Bitmap =
        Bitmap.createBitmap(IntArray(16) { Color.rgb(r, g, b) }, 4, 4, Bitmap.Config.ARGB_8888)

    private fun checker(): Bitmap {
        val n = 512
        val p = IntArray(n * n) {
            val x = (it % n) / 64
            val y = (it / n) / 64
            if ((x + y) % 2 == 0) Color.rgb(220, 222, 226) else Color.rgb(70, 74, 82)
        }
        return Bitmap.createBitmap(p, n, n, Bitmap.Config.ARGB_8888)
    }

    private fun jpeg(b: Bitmap): Image {
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 95, out)
        return Image(out.toByteArray(), "image/jpeg")
    }

    private fun keep(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
    }

    private fun displayName(uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: uri.toString()
    } catch (_: Exception) {
        uri.lastPathSegment ?: uri.toString()
    }

    companion object {
        const val NONE = "none"
        private const val INSET = 0.004f

        /** The whole image, as a quad: top-left, top-right, bottom-right, bottom-left. */
        val WHOLE = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

        /** Quarter [i] of a 2x2 grid (0 top-left, 1 top-right, 2 bottom-left, 3 bottom-right). */
        fun quarter(i: Int): FloatArray {
            val x = (i % 2) * 0.5f
            val y = (i / 2) * 0.5f
            val l = x + INSET
            val t = y + INSET
            val r = x + 0.5f - INSET
            val b = y + 0.5f - INSET
            return floatArrayOf(l, t, r, t, r, b, l, b)
        }

        fun describe(q: FloatArray): String {
            for (i in 0 until 4) if (quarter(i).contentEquals(q)) return arrayOf("↖", "↗", "↙", "↘")[i]
            val rect = q[0] == q[6] && q[2] == q[4] && q[1] == q[3] && q[5] == q[7]
            return if (rect) "кроп" else "перспектива"
        }

        private val IGNORED = setOf("opacity", "alpha", "emission", "emissive", "preview", "thumb", "sphere", "cube")
    }
}
