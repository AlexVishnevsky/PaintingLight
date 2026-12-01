package io.github.alexvishnevsky.pbrview

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View as AndroidView
import android.view.ViewConfiguration
import android.view.WindowManager
import android.graphics.Color
import android.net.Uri
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.Skybox
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.google.android.filament.utils.Utils
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A pocket PBR material viewer built on the Flashlight 3D scene: the same
 * head-tracked off-axis window, black void and front-camera environment map,
 * with a cube, sphere or plane in place of the flashlight. Device space:
 * metres, origin at the screen centre, x right, y up, z towards the viewer.
 *
 * Startup is guarded: each step is recorded, and if a launch dies half-way the
 * next one shows a report and steps down to a more conservative "compatibility
 * level" (see [safeLevel]).
 */
class MainActivity : ComponentActivity(), SensorEventListener, Choreographer.FrameCallback {

    companion object {
        private const val TAG = "PbrView"
        private const val NEAR = 0.02
        private const val FAR = 20.0
        private const val STARTUP_FRAMES = 90
    }

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private var settingsPanel: AndroidView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    /** True once Filament is up; everything below is only valid then. */
    private var running = false

    /**
     * 0: everything. 1: no camera (no head tracking, studio reflections).
     * 2: as 1, on the Vulkan driver instead of OpenGL.
     * 3: OpenGL with no post-processing and no environment texture at all.
     */
    private var safeLevel = 0

    private lateinit var uiHelper: UiHelper
    private lateinit var displayHelper: DisplayHelper
    private lateinit var engine: Engine
    private lateinit var renderer: Renderer
    private lateinit var scene: Scene
    private lateinit var view: View
    private lateinit var camera: Camera
    private lateinit var skybox: Skybox
    private var environment: EnvironmentMap? = null
    private var fallbackLight: IndirectLight? = null
    private var sun = 0
    /** Key light with shadows, fixed to the screen, so relief reads as volume. */
    private var keyLight = 0
    private var keyInScene = false
    private val keyDir = FloatArray(8)
    private var swapChain: SwapChain? = null

    private lateinit var materialProvider: UbershaderProvider
    private lateinit var assetLoader: AssetLoader
    private lateinit var resourceLoader: ResourceLoader
    private lateinit var flashlight: FilamentAsset
    private var flashlightEntities: Set<Int> = emptySet()
    private var material: MaterialInstance? = null
    private var hasRough = false
    private var hasMetal = false
    private lateinit var store: MaterialStore
    private var statusView: TextView? = null
    private var slotsView: LinearLayout? = null
    private var pickSlot: MaterialStore.Slot? = null
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false

    /** Flashlight placement in device space. */
    private val flashlightLocal = FloatArray(16)

    private var frontCamera: FrontCamera? = null
    private var cameraPausedForTorch = false
    private var framesRendered = 0
    private var cameraStarting = false

    // Physical half-size of the screen as reported by the display, metres.
    private var rawHalfWidth = 0.034f
    private var rawHalfHeight = 0.075f
    private val halfWidth get() = rawHalfWidth * Settings[P.SCREEN_SCALE]
    private val halfHeight get() = rawHalfHeight * Settings[P.SCREEN_SCALE]
    private val defaultEyeZ get() = Settings[P.EYE_Z] * 0.01f

    // Device orientation in Filament's world (Y up), column-major. Identity means
    // "phone held upright", which is also the fallback when there is no gyro.
    private val deviceMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val deviceSnapshot = FloatArray(16)
    private val sensorRotation = FloatArray(16)
    private val localMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val cameraMatrix = FloatArray(16)

    // Smoothed eye position in device space.
    private var eyeX = 0f
    private var eyeY = 0f
    private var eyeZ = 0.38f
    private var lastFrameNanos = 0L

    // Where the eye is assumed to stay, in world space, while no face is visible.
    // Rotating the phone then still produces parallax, from the gyro alone.
    private val eyeAnchor = FloatArray(3)
    private var eyeAnchorValid = false
    private var everTracked = false

    private var downX = 0f
    private var downY = 0f

    private var torchOn = false
    private var torchCameraId: String? = null

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) store.setSources(uris)
        }

    private val pickOne =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val slot = pickSlot
            if (uri != null && slot != null) store.setOverride(slot, uri)
        }

    private val pickAtlas =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) store.setAtlas(uri)
        }

    private val pickTypes = arrayOf("image/*", "application/zip", "application/x-zip-compressed")

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && running) startFrontCamera()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        Settings.load(this)
        Diagnostics.install(this)

        root = FrameLayout(this)
        root.setBackgroundColor(0xFF000000.toInt())
        setContentView(root)
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        if (Diagnostics.previousStartFailed(this)) {
            // The last launch died during startup. Do not repeat it blindly:
            // show what happened and offer a more conservative configuration.
            val previous = Settings[P.SAFE].roundToInt()
            val next = min(3, previous + 1)
            showStartupFailure(previous, next)
            return
        }
        startRenderer()
    }

    private fun showStartupFailure(previous: Int, next: Int) {
        root.addView(
            Panels.report(
                this,
                "Попередній запуск не вдався (режим сумісності $previous). " +
                    "Скопіюй звіт і надішли його, потім запусти в режимі $next.",
                listOf(
                    "Режим $next" to {
                        Settings[P.SAFE] = next.toFloat()
                        Diagnostics.clear(this)
                        recreate()
                    },
                    "Як було" to {
                        Diagnostics.clear(this)
                        recreate()
                    },
                ),
            ),
        )
    }

    private fun startRenderer() {
        safeLevel = Settings[P.SAFE].roundToInt()
        try {
            Diagnostics.stage(this, "native libraries")
            Utils.init()

            surfaceView = SurfaceView(this)
            root.addView(surfaceView)
            surfaceView.setOnTouchListener { _, event -> onSurfaceTouch(event) }
            displayHelper = DisplayHelper(this)
            measureScreen()

            setupFilament()
            loadFlashlight()
            Diagnostics.stage(this, "surface")
            setupSurface()
            val panel = Panels.settings(this, ::onSettingChanged, ::showReport, {
                settingsPanel?.visibility = AndroidView.GONE
            }, materialHeader())
            settingsPanel = panel
            root.addView(Panels.gearButton(this) {
                panel.visibility =
                    if (panel.visibility == AndroidView.VISIBLE) AndroidView.GONE else AndroidView.VISIBLE
            })
            root.addView(panel)

            running = true
            Diagnostics.stage(this, "first frames")
        } catch (e: Throwable) {
            // A Java-level failure: no need to die, show it right away.
            Log.e(TAG, "Startup failed", e)
            val text = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
            File(filesDir, "crash.txt").writeText(text)
            running = false
            root.removeAllViews()
            val level = Settings[P.SAFE].roundToInt()
            showStartupFailure(level, min(3, level + 1))
            return
        }

    }

    /** Called once rendering has proven itself, so a camera crash is told apart from a render crash. */
    private fun beginCamera() {
        if (safeLevel != 0 || environment == null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startFrontCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    @Suppress("DEPRECATION")
    private fun measureScreen() {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        if (metrics.xdpi > 50f && metrics.ydpi > 50f) {
            rawHalfWidth = metrics.widthPixels / metrics.xdpi * 0.0254f / 2f
            rawHalfHeight = metrics.heightPixels / metrics.ydpi * 0.0254f / 2f
        }
    }

    private fun setupFilament() {
        Diagnostics.stage(this, if (safeLevel == 2) "engine (Vulkan)" else "engine (OpenGL)")
        engine = if (safeLevel == 2) {
            Engine.Builder().backend(Engine.Backend.VULKAN).build()
        } else {
            Engine.Builder().backend(Engine.Backend.OPENGL).build()
        }
        Diagnostics.stage(this, "renderer, scene, view")
        renderer = engine.createRenderer()
        scene = engine.createScene()
        view = engine.createView()
        camera = engine.createCamera(engine.entityManager.create())
        // Exposure 1 keeps the numbers simple: a radiance of 1.0 in the
        // environment map is "white" before tone mapping.
        camera.setExposure(1f)
        view.camera = camera
        view.scene = scene

        // Pure black, so AMOLED pixels around the flashlight stay off. Dithering
        // would otherwise sprinkle 1-bit noise over the black.
        skybox = Skybox.Builder().color(0f, 0f, 0f, 1f).build(engine)
        scene.skybox = skybox
        view.dithering = View.Dithering.NONE
        applyRenderSettings()

        if (safeLevel < 3) {
            Diagnostics.stage(this, "key light")
            keyLight = EntityManager.get().create()
            LightManager.Builder(LightManager.Type.DIRECTIONAL)
                .color(1f, 0.97f, 0.92f)
                .intensity(1.5f)
                .direction(0f, 0f, -1f)
                .castShadows(true)
                .shadowOptions(LightManager.ShadowOptions().apply {
                    mapSize = 2048
                    screenSpaceContactShadows = true
                    stepCount = 16
                    maxShadowDistance = 0.02f
                    normalBias = 0.5f
                })
                .build(engine, keyLight)
            Diagnostics.stage(this, "environment map")
            environment = EnvironmentMap(engine, scene).also {
                it.fillStudio()
                it.publish()
            }
        } else {
            // Bare minimum: flat ambient light plus one directional light, no
            // textures of our own.
            Diagnostics.stage(this, "fallback lighting")
            fallbackLight = IndirectLight.Builder()
                .irradiance(1, floatArrayOf(0.35f, 0.36f, 0.4f))
                .intensity(1f)
                .build(engine)
            scene.indirectLight = fallbackLight
            sun = EntityManager.get().create()
            LightManager.Builder(LightManager.Type.DIRECTIONAL)
                .color(1f, 0.96f, 0.9f)
                .intensity(4f)
                .direction(-0.4f, -0.5f, -0.75f)
                .castShadows(false)
                .build(engine, sun)
            scene.addEntity(sun)
        }
    }

    private fun applyRenderSettings() {
        val fancy = safeLevel < 3
        view.isPostProcessingEnabled = safeLevel < 3
        view.bloomOptions = view.bloomOptions.apply {
            enabled = fancy && Settings.on(P.BLOOM)
            strength = Settings[P.BLOOM_STRENGTH]
        }
        view.ambientOcclusionOptions = view.ambientOcclusionOptions.apply {
            enabled = fancy && Settings.on(P.AO)
        }
    }

    private fun loadFlashlight() {
        Diagnostics.stage(this, "model: materials")
        materialProvider = UbershaderProvider(engine)
        assetLoader = AssetLoader(engine, materialProvider, EntityManager.get())
        resourceLoader = ResourceLoader(engine)
        Diagnostics.stage(this, "model: textures")
        store = MaterialStore(this, ::showMaterial) { text ->
            statusView?.text = text
            refreshSlots()
        }
        store.rebuild(true, now = true)
    }

    /** Swaps in a freshly built asset. Main thread. */
    private fun showMaterial(built: BuiltMaterial) {
        if (!running && ::flashlight.isInitialized) return
        val asset = assetLoader.createAsset(built.glb) ?: run {
            statusView?.text = "Не вдалося зібрати модель"
            return
        }
        resourceLoader.loadResources(asset)
        asset.releaseSourceData()
        if (::flashlight.isInitialized) {
            scene.removeEntities(flashlight.entities)
            if (::flashlight.isInitialized) assetLoader.destroyAsset(flashlight)
        }
        flashlight = asset
        scene.addEntities(asset.entities)
        flashlightEntities = asset.entities.toSet()
        val rm = engine.renderableManager
        for (e in asset.entities) {
            if (!rm.hasComponent(e)) continue
            val ri = rm.getInstance(e)
            rm.setCastShadows(ri, true)
            rm.setReceiveShadows(ri, true)
            rm.setScreenSpaceContactShadows(ri, Settings.on(P.CONTACT))
        }
        material = asset.instance.materialInstances.firstOrNull()
        hasRough = built.hasRough
        hasMetal = built.hasMetal
        layoutFlashlight()
        applyMaterialParams()
    }

    private fun applyMaterialParams() {
        val m = material ?: return
        val gain = Settings[P.BASE_GAIN]
        m.setParameter("baseColorFactor", gain, gain, gain, 1f)
        m.setParameter("roughnessFactor", if (hasRough) Settings[P.ROUGH] else Settings[P.ROUGH_FLAT])
        m.setParameter("metallicFactor", if (hasMetal) Settings[P.METAL] else Settings[P.METAL_FLAT])
        m.setParameter("normalScale", Settings[P.NORMAL])
        m.setParameter("aoStrength", Settings[P.AO_MAP])
        // uv' = R(uv - 0.5) * tile + 0.5. The shader multiplies a row vector,
        // so each column of this column-major array yields one output component.
        val t = Settings[P.TILE]
        val a = Math.toRadians(Settings[P.UV_ROT].toDouble())
        val c = (t * Math.cos(a)).toFloat()
        val sn = (t * Math.sin(a)).toFloat()
        val uv = floatArrayOf(
            c, -sn, 0.5f - 0.5f * (c - sn),
            sn, c, 0.5f - 0.5f * (sn + c),
            0f, 0f, 1f,
        )
        for (name in arrayOf("baseColorUvMatrix", "metallicRoughnessUvMatrix", "normalUvMatrix", "occlusionUvMatrix")) {
            if (m.material.hasParameter(name)) {
                m.setParameter(name, MaterialInstance.FloatElement.MAT3, uv, 0, 1)
            }
        }
    }

    /** File pickers, shape buttons and the list of recognised maps, at the top of the panel. */
    private fun materialHeader(): AndroidView {
        val density = resources.displayMetrics.density
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun row(vararg buttons: Pair<String, () -> Unit>) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((label, action) in buttons) {
                addView(
                    Button(this@MainActivity).apply {
                        text = label
                        isAllCaps = false
                        setOnClickListener { action() }
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        }
        column.addView(row(
            "Відкрити текстури / ZIP" to { pickFiles.launch(pickTypes) },
            "Тестовий" to { store.clear() },
        ))
        column.addView(row("Атлас 2×2: колір, нормаль / шорсткість, AO" to { pickAtlas.launch(pickTypes) }))
        fun shape(v: Int): () -> Unit = {
            Settings[P.SHAPE] = v.toFloat()
            store.rebuild(false, now = true)
        }
        column.addView(row("Куб" to shape(Shapes.CUBE), "Сфера" to shape(Shapes.SPHERE), "Площина" to shape(Shapes.PLANE)))
        statusView = TextView(this).apply {
            setTextColor(Color.rgb(255, 216, 107))
            setPadding(0, (6 * density).toInt(), 0, (4 * density).toInt())
        }
        column.addView(statusView)
        slotsView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(slotsView)
        refreshSlots()
        return column
    }

    private fun slotMenu(slot: MaterialStore.Slot) {
        val items = arrayOf(
            "Вибрати файл…", "Кути / перспектива…", "Ціле зображення",
            "Ліва верхня чверть ↖", "Права верхня чверть ↗", "Ліва нижня чверть ↙", "Права нижня чверть ↘",
            "Прибрати карту",
        )
        android.app.AlertDialog.Builder(this)
            .setTitle(slot.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        pickSlot = slot
                        pickOne.launch(pickTypes)
                    }
                    1 -> {
                        settingsPanel?.visibility = AndroidView.GONE
                        QuadEditor.open(this, root, store, slot) {
                            settingsPanel?.visibility = AndroidView.VISIBLE
                        }
                    }
                    2 -> store.setQuad(slot, null)
                    in 3..6 -> store.setQuad(slot, MaterialStore.quarter(which - 3))
                    else -> store.removeSlot(slot)
                }
            }
            .show()
    }

    private fun refreshSlots() {
        val list = slotsView ?: return
        if (!::store.isInitialized) return
        list.removeAllViews()
        val density = resources.displayMetrics.density
        for (slot in MaterialStore.Slot.entries) {
            val name = store.assigned[slot]
            list.addView(TextView(this).apply {
                text = "${slot.title}: ${name ?: "—"}"
                setTextColor(if (name != null) Color.WHITE else Color.GRAY)
                textSize = 13f
                setPadding(0, (5 * density).toInt(), 0, (5 * density).toInt())
                // Tap a row to pick that map by hand or choose its part of the image.
                setOnClickListener { slotMenu(slot) }
            })
        }
    }

    private fun setupSurface() {
        uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface)
                displayHelper.attach(renderer, surfaceView.display)
            }

            override fun onDetachedFromSurface() {
                displayHelper.detach()
                swapChain?.let {
                    engine.destroySwapChain(it)
                    engine.flushAndWait()
                    swapChain = null
                }
            }

            override fun onResized(width: Int, height: Int) {
                view.viewport = Viewport(0, 0, width, height)
            }
        }
        uiHelper.attachTo(surfaceView)
    }

    private fun startFrontCamera() {
        val env = environment ?: return
        if (frontCamera != null) return
        Diagnostics.stage(this, "front camera")
        cameraStarting = true
        // A camera that simply never delivers frames is not a crash.
        mainHandler.postDelayed({
            if (cameraStarting && running) {
                cameraStarting = false
                Diagnostics.started(this)
            }
        }, 8000)
        try {
            frontCamera = FrontCamera(
                this,
                env,
                { out ->
                    if (Settings.on(P.WORLD_LOCK)) {
                        synchronized(deviceMatrix) { System.arraycopy(deviceMatrix, 0, out, 0, 16) }
                    } else {
                        Matrix.setIdentityM(out, 0)
                    }
                },
                {
                    // Selfie cameras sit at the top edge, near the middle.
                    Pair(Settings[P.CAM_X] * 0.01f, rawHalfHeight + 0.003f + Settings[P.CAM_Y] * 0.01f)
                },
            ).also { it.start() }
        } catch (e: Throwable) {
            Log.e(TAG, "Front camera could not be started", e)
        }
    }

    // ---- settings ----------------------------------------------------------

    private fun onSettingChanged(param: P?) {
        if (!running) return
        when (param) {
            null, P.CROP_SIZE, P.CROP_X, P.CROP_Y, P.MAX_RES, P.NORMAL_FLIP -> store.rebuild(true, now = param == null)
            P.HEIGHT_FROM, P.HEIGHT_BLUR -> store.rebuild(true)
            P.SHAPE, P.DISP, P.DISP_MID, P.MESH_RES, P.TILE, P.UV_ROT, P.CONTACT -> store.rebuild(false)
            else -> Unit
        }
        layoutFlashlight()
        applyMaterialParams()
        applyRenderSettings()
        if (param == null || param == P.IBL || param == P.LIVE) {
            val env = environment ?: return
            // With no live feed nothing re-uploads the map, so do it here.
            if (!Settings.on(P.LIVE) || frontCamera == null) {
                thread {
                    env.fillStudio()
                    env.publish()
                }
            }
        }
    }

    private fun showReport() {
        var overlay: AndroidView? = null
        overlay = Panels.report(this, "Звіт діагностики", listOf(
            "Перезапуск" to { recreate() },
            "Закрити" to { root.removeView(overlay) },
        ))
        root.addView(overlay)
    }

    // ---- frame loop -------------------------------------------------------

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        choreographer.postFrameCallback(this)
        if (!uiHelper.isReadyToRender) return
        val chain = swapChain ?: return

        val dt = if (lastFrameNanos == 0L) 0.016f else (frameTimeNanos - lastFrameNanos) * 1e-9f
        lastFrameNanos = frameTimeNanos
        if (Settings.on(P.WORLD_LOCK)) {
            synchronized(deviceMatrix) { System.arraycopy(deviceMatrix, 0, deviceSnapshot, 0, 16) }
        } else {
            Matrix.setIdentityM(deviceSnapshot, 0)
        }
        trackEye(dt)

        // Off-axis frustum through the screen rectangle, apex at the eye.
        Matrix.setIdentityM(localMatrix, 0)
        Matrix.translateM(localMatrix, 0, eyeX, eyeY, eyeZ)
        Matrix.multiplyMM(cameraMatrix, 0, deviceSnapshot, 0, localMatrix, 0)
        camera.setModelMatrix(cameraMatrix)
        val k = NEAR / eyeZ
        camera.setProjection(
            Camera.Projection.PERSPECTIVE,
            (-halfWidth - eyeX) * k, (halfWidth - eyeX) * k,
            (-halfHeight - eyeY) * k, (halfHeight - eyeY) * k,
            NEAR, FAR,
        )

        if (!::flashlight.isInitialized) return
        Matrix.multiplyMM(modelMatrix, 0, deviceSnapshot, 0, flashlightLocal, 0)
        val tm = engine.transformManager
        tm.setTransform(tm.getInstance(flashlight.root), modelMatrix)

        updateKeyLight()

        if (renderer.beginFrame(chain, frameTimeNanos)) {
            renderer.render(view)
            renderer.endFrame()
            framesRendered++
        }

        if (framesRendered == STARTUP_FRAMES) {
            Diagnostics.started(this)
            beginCamera()
        }
        if (cameraStarting && (frontCamera?.framesProcessed ?: 0) > 10) {
            cameraStarting = false
            Diagnostics.started(this)
        }
    }

    private fun updateKeyLight() {
        if (keyLight == 0) return
        val want = Settings.on(P.SUN)
        if (want != keyInScene) {
            if (want) scene.addEntity(keyLight) else scene.removeEntity(keyLight)
            keyInScene = want
        }
        if (!want) return
        // Direction in device space: azimuth around the screen, elevation above
        // it; the light shines from there towards the glass.
        val az = Math.toRadians(Settings[P.SUN_AZ].toDouble())
        val el = Math.toRadians(Settings[P.SUN_EL].toDouble())
        keyDir[0] = (-Math.cos(el) * Math.cos(az)).toFloat()
        keyDir[1] = (-Math.cos(el) * Math.sin(az)).toFloat()
        keyDir[2] = (-Math.sin(el)).toFloat()
        keyDir[3] = 0f
        Matrix.multiplyMV(keyDir, 4, deviceSnapshot, 0, keyDir, 0)
        val lm = engine.lightManager
        val li = lm.getInstance(keyLight)
        lm.setDirection(li, keyDir[4], keyDir[5], keyDir[6])
        lm.setIntensity(li, Settings[P.SUN_INT])
    }

    private fun trackEye(dt: Float) {
        val d = deviceSnapshot
        val restEyeZ = defaultEyeZ
        var targetX = 0f
        var targetY = 0f
        var targetZ = restEyeZ
        val tracker = frontCamera
        val tracked = tracker != null && Settings.on(P.TRACK) &&
            SystemClock.uptimeMillis() - tracker.eyeTimeMs < Settings[P.LOST_MS].toLong()
        if (tracked && tracker != null) { // second test only for the smart cast
            targetX = tracker.eyeX
            targetY = tracker.eyeY
            targetZ = tracker.eyeZ
            // Remember where the eye is in the world, for when the face is lost.
            eyeAnchor[0] = d[0] * targetX + d[4] * targetY + d[8] * targetZ
            eyeAnchor[1] = d[1] * targetX + d[5] * targetY + d[9] * targetZ
            eyeAnchor[2] = d[2] * targetX + d[6] * targetY + d[10] * targetZ
            eyeAnchorValid = true
            everTracked = true
        } else if (Settings.on(P.GYRO)) {
            // No face: assume the head stays where it was last seen and let the
            // gyro move the phone around it.
            val restX = d[8] * restEyeZ
            val restY = d[9] * restEyeZ
            val restZ = d[10] * restEyeZ
            if (!eyeAnchorValid) {
                eyeAnchor[0] = restX
                eyeAnchor[1] = restY
                eyeAnchor[2] = restZ
                eyeAnchorValid = true
            } else if (!everTracked) {
                // Never had a face (no camera): there is no real position to hold
                // on to, so drift back to straight-on instead of staying skewed.
                val r = 1f - exp(-dt / 4f)
                eyeAnchor[0] += (restX - eyeAnchor[0]) * r
                eyeAnchor[1] += (restY - eyeAnchor[1]) * r
                eyeAnchor[2] += (restZ - eyeAnchor[2]) * r
            }
            targetX = d[0] * eyeAnchor[0] + d[1] * eyeAnchor[1] + d[2] * eyeAnchor[2]
            targetY = d[4] * eyeAnchor[0] + d[5] * eyeAnchor[1] + d[6] * eyeAnchor[2]
            targetZ = d[8] * eyeAnchor[0] + d[9] * eyeAnchor[1] + d[10] * eyeAnchor[2]
            // Keep the eye in front of the glass however far the phone is turned.
            targetZ = max(0.15f, targetZ)
            targetX = targetX.coerceIn(-0.5f, 0.5f)
            targetY = targetY.coerceIn(-0.5f, 0.5f)
        } else {
            eyeAnchorValid = false
        }

        if (Settings.on(P.LOCK_Z)) targetZ = restEyeZ
        targetX *= Settings[P.STRENGTH_X] * if (Settings.on(P.INVERT_X)) -1f else 1f
        targetY *= Settings[P.STRENGTH_Y] * if (Settings.on(P.INVERT_Y)) -1f else 1f

        // Sideways motion must feel immediate; distance is noisier, so it gets
        // a slower filter.
        val tauXY = Settings[P.SMOOTH_XY] * 0.001f
        val tauZ = Settings[P.SMOOTH_Z] * 0.001f
        val a = if (tauXY <= 0.001f) 1f else 1f - exp(-dt / tauXY)
        val az = if (tauZ <= 0.001f) 1f else 1f - exp(-dt / tauZ)
        eyeX += (targetX - eyeX) * a
        eyeY += (targetY - eyeY) * a
        eyeZ = max(0.12f, eyeZ + (targetZ - eyeZ) * az)
    }

    /**
     * Places the flashlight: centred, lens end touching the glass, tail leaning
     * back into the depth, sized so that from the default eye it covers the
     * configured share of the screen height.
     */
    private fun layoutFlashlight() {
        if (!::flashlight.isInitialized) return
        val box = flashlight.boundingBox
        val c = box.center
        val e = box.halfExtent
        val corner = FloatArray(4)
        val p = FloatArray(4)
        val m = FloatArray(16)
        val ys = FloatArray(8)
        val zs = FloatArray(8)
        val eye = defaultEyeZ
        val wanted = Settings[P.SIZE] * 2f * halfHeight
        var lo = 0.05f
        var hi = 8f
        repeat(30) {
            val scale = (lo + hi) * 0.5f
            // Orientation and size only; the offset is solved for below.
            Matrix.setIdentityM(m, 0)
            Matrix.rotateM(m, 0, Settings[P.ROLL], 0f, 0f, 1f)
            Matrix.rotateM(m, 0, Settings[P.LEAN], 1f, 0f, 0f)
            Matrix.rotateM(m, 0, Settings[P.SPIN], 0f, 1f, 0f)
            Matrix.scaleM(m, 0, scale, scale, scale)
            Matrix.translateM(m, 0, -c[0], -c[1], -c[2])

            var maxZ = -Float.MAX_VALUE
            for (i in 0 until 8) {
                corner[0] = c[0] + if (i and 1 == 0) -e[0] else e[0]
                corner[1] = c[1] + if (i and 2 == 0) -e[1] else e[1]
                corner[2] = c[2] + if (i and 4 == 0) -e[2] else e[2]
                corner[3] = 1f
                Matrix.multiplyMV(p, 0, m, 0, corner, 0)
                ys[i] = p[1]
                zs[i] = p[2]
                maxZ = max(maxZ, p[2])
            }
            // Push back until the nearest point sits at the configured gap
            // behind the glass.
            val dz = -maxZ - Settings[P.GAP] * 0.01f

            // Height on the screen plane as seen from the default eye, and the
            // vertical shift that centres it. Perspective makes the shift act
            // differently on near and far corners, hence the few refinements.
            var top = 0f
            var bottom = 0f
            var dy = 0f
            repeat(6) {
                top = -Float.MAX_VALUE
                bottom = Float.MAX_VALUE
                for (i in 0 until 8) {
                    val y = (ys[i] + dy) * eye / max(0.01f, eye - (zs[i] + dz))
                    top = max(top, y)
                    bottom = min(bottom, y)
                }
                dy -= (top + bottom) * 0.5f
            }
            if (top - bottom > wanted) hi = scale else lo = scale

            Matrix.setIdentityM(localMatrix, 0)
            Matrix.translateM(
                localMatrix, 0,
                Settings[P.OFFSET_X] * 0.01f, dy + Settings[P.OFFSET_Y] * 0.01f, dz,
            )
            Matrix.multiplyMM(flashlightLocal, 0, localMatrix, 0, m, 0)
        }
    }

    // ---- device orientation ----------------------------------------------

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(sensorRotation, event.values)
        // sensorRotation is row-major and maps device axes to a Z-up world.
        // Only the world needs converting to Filament's Y-up:
        // (x, y, z) -> (x, z, -y).
        val r = sensorRotation
        synchronized(deviceMatrix) {
            val m = deviceMatrix
            for (col in 0 until 3) {
                m[col * 4] = r[col]
                m[col * 4 + 1] = r[8 + col]
                m[col * 4 + 2] = -r[4 + col]
                m[col * 4 + 3] = 0f
            }
            m[12] = 0f
            m[13] = 0f
            m[14] = 0f
            m[15] = 1f
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ---- touch: tap the flashlight to switch it on ----------------------

    private fun onSurfaceTouch(event: MotionEvent): Boolean {
        // Drag turns the object; the settings are the single source of truth.
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) dragging = true
                if (dragging) {
                    val density = resources.displayMetrics.density
                    var spin = (Settings[P.SPIN] + (event.x - lastX) / density * 0.5f) % 360f
                    if (spin < 0f) spin += 360f
                    Settings[P.SPIN] = spin
                    Settings[P.LEAN] = Settings[P.LEAN] + (event.y - lastY) / density * 0.4f
                    layoutFlashlight()
                }
                lastX = event.x
                lastY = event.y
            }
        }
        return true
    }

    // ---- the real LED -----------------------------------------------------

    private fun findTorch() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            torchCameraId = manager.cameraIdList.firstOrNull { id ->
                val c = manager.getCameraCharacteristics(id)
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
        } catch (e: Exception) {
            Log.w(TAG, "No torch available", e)
        }
    }

    private fun setTorch(on: Boolean) {
        torchOn = on
        applyMaterialParams()

        val id = torchCameraId ?: return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            manager.setTorchMode(id, on)
        } catch (e: Exception) {
            // Some phones will not light the LED while any camera is open.
            // Give up the front camera for as long as the torch is on.
            if (on && frontCamera != null && !cameraPausedForTorch) {
                Log.w(TAG, "Torch refused, releasing the front camera", e)
                cameraPausedForTorch = true
                frontCamera?.pause()
                mainHandler.postDelayed({
                    if (torchOn) {
                        try {
                            manager.setTorchMode(id, true)
                        } catch (e2: Exception) {
                            Log.w(TAG, "Could not switch the torch", e2)
                        }
                    }
                }, 400)
            } else {
                Log.w(TAG, "Could not switch the torch", e)
            }
        }
        if (!on && cameraPausedForTorch) {
            cameraPausedForTorch = false
            frontCamera?.resume()
        }
    }

    // ---- lifecycle --------------------------------------------------------

    override fun onResume() {
        super.onResume()
        if (!running) return
        lastFrameNanos = 0L
        choreographer.postFrameCallback(this)
        val sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sensor != null) {
            sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        super.onPause()
        if (!running) return
        choreographer.removeFrameCallback(this)
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        if (torchOn) setTorch(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!running) return
        running = false
        choreographer.removeFrameCallback(this)
        frontCamera?.shutdown()
        store.shutdown()
        uiHelper.detach()

        if (::flashlight.isInitialized) assetLoader.destroyAsset(flashlight)
        resourceLoader.destroy()
        assetLoader.destroy()
        materialProvider.destroyMaterials()
        materialProvider.destroy()

        engine.destroySkybox(skybox)
        environment?.destroy()
        fallbackLight?.let { engine.destroyIndirectLight(it) }
        if (keyLight != 0) {
            engine.destroyEntity(keyLight)
            EntityManager.get().destroy(keyLight)
        }
        if (sun != 0) {
            engine.destroyEntity(sun)
            EntityManager.get().destroy(sun)
        }
        engine.destroyRenderer(renderer)
        engine.destroyView(view)
        engine.destroyScene(scene)
        val cameraEntity = camera.entity
        engine.destroyCameraComponent(cameraEntity)
        EntityManager.get().destroy(cameraEntity)
        engine.destroy()
    }
}
