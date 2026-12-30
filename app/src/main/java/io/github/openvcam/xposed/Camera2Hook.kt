package io.github.openvcam.xposed

import android.app.Application
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.util.ArraySet
import android.util.Log
import android.view.Surface
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.openvcam.model.CameraLensFilter
import java.lang.reflect.Field
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

object Camera2Hook {
    private const val TAG = "OpenVCam-Cam2"

    private data class SurfaceMeta(
        val width: Int,
        val height: Int,
        val format: Int
    )

    private class DeviceSession(
        val dummyTexture: SurfaceTexture,
        val dummySurface: Surface,
        val feeders: MutableList<LocalSurfaceFeeder> = mutableListOf(),
        val hostStreams: MutableList<String> = mutableListOf()
    ) {
        fun release() {
            feeders.forEach { it.stop() }
            feeders.clear()
            hostStreams.forEach(StreamClient::detach)
            hostStreams.clear()
            runCatching { dummySurface.release() }
            runCatching { dummyTexture.release() }
        }
    }

    private val surfaceMetaMap = ConcurrentHashMap<Int, SurfaceMeta>()
    private val deviceSessions = ConcurrentHashMap<Int, DeviceSession>()

    @Volatile
    private var surfaceSetField: Field? = null

    fun install(module: XposedModule) {
        hookImageReader(module)
        hookCaptureResult3A(module)
        hookCameraDeviceImpl(module)
    }

    private fun registerReaderMeta(reader: ImageReader) {
        runCatching {
            val surface = reader.surface ?: return
            surfaceMetaMap[System.identityHashCode(surface)] = SurfaceMeta(
                width = reader.width,
                height = reader.height,
                format = reader.imageFormat
            )
        }
    }

    private fun hookImageReader(module: XposedModule) {
        runCatching {
            val getSurfaceMethod = ImageReader::class.java.getDeclaredMethod("getSurface")
            module.hook(getSurfaceMethod).intercept { chain ->
                val result = chain.proceed()
                val reader = chain.thisObject as? ImageReader
                val surface = result as? Surface
                if (reader != null && surface != null) {
                    surfaceMetaMap[System.identityHashCode(surface)] = SurfaceMeta(
                        width = reader.width,
                        height = reader.height,
                        format = reader.imageFormat
                    )
                }
                result
            }
        }.onFailure {
            module.log(Log.WARN, TAG, "ImageReader.getSurface hook failed: ${it.message}")
        }

        runCatching {
            ImageReader::class.java.declaredMethods
                .filter { it.name == "newInstance" }
                .forEach { method ->
                    module.hook(method).intercept { chain ->
                        val result = chain.proceed()
                        (result as? ImageReader)?.let { registerReaderMeta(it) }
                        result
                    }
                }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val builderClass = Class.forName("android.media.ImageReader\$Builder")
                val buildMethod = builderClass.getDeclaredMethod("build")
                module.hook(buildMethod).intercept { chain ->
                    val result = chain.proceed()
                    (result as? ImageReader)?.let { registerReaderMeta(it) }
                    result
                }
            }
        }
    }
    private fun hookCaptureResult3A(module: XposedModule) {
        runCatching {
            val getMethod = CaptureResult::class.java.getDeclaredMethod("get", CaptureResult.Key::class.java)
            module.hook(getMethod).intercept { chain ->
                val result = chain.proceed()
                if (!RemoteConfigBridge.isActive()) return@intercept result
                val key = chain.args.getOrNull(0) as? CaptureResult.Key<*> ?: return@intercept result
                when (key.name) {
                    CaptureResult.CONTROL_AF_STATE.name -> CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
                    CaptureResult.CONTROL_AE_STATE.name -> CameraMetadata.CONTROL_AE_STATE_CONVERGED
                    CaptureResult.CONTROL_AWB_STATE.name -> CameraMetadata.CONTROL_AWB_STATE_CONVERGED
                    else -> result
                }
            }
        }
    }

    private fun hookCameraDeviceImpl(module: XposedModule) {
        val deviceImplClass = runCatching {
            Class.forName("android.hardware.camera2.impl.CameraDeviceImpl")
        }.getOrNull() ?: return

        val targetNames = setOf(
            "createCaptureSession",
            "createCaptureSessionInternal",
            "createCaptureSessionByOutputConfigurations"
        )

        val createMethods = deviceImplClass.declaredMethods.filter { m ->
            m.name in targetNames && m.parameterTypes.any {
                it == List::class.java || (Build.VERSION.SDK_INT >= 28 && it == SessionConfiguration::class.java)
            }
        }

        for (method in createMethods) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .intercept { chain ->
                    val active = RemoteConfigBridge.isActive()
                    val device = chain.thisObject ?: return@intercept chain.proceed()
                    val lensOk = shouldHookDevice(device)
                    if (!active || !lensOk) return@intercept chain.proceed()

                    val origArgs = chain.args.toTypedArray()
                    val paramTypes = method.parameterTypes

                    val sessionConfigIdx = if (Build.VERSION.SDK_INT >= 28) {
                        paramTypes.indexOfFirst { it == SessionConfiguration::class.java }
                    } else -1

                    val listIndices = paramTypes.indices.filter { paramTypes[it] == List::class.java }

                    val rawItems: List<*>? = when {
                        sessionConfigIdx >= 0 && Build.VERSION.SDK_INT >= 28 -> {
                            (origArgs[sessionConfigIdx] as? SessionConfiguration)?.outputConfigurations
                        }
                        listIndices.isNotEmpty() -> {
                            val idx = listIndices.firstOrNull { i ->
                                val c = origArgs.getOrNull(i) as? List<*>
                                c != null && c.any { it is OutputConfiguration || it is Surface }
                            } ?: listIndices.first()
                            origArgs.getOrNull(idx) as? List<*>
                        }
                        else -> null
                    }

                    if (rawItems.isNullOrEmpty()) return@intercept chain.proceed()
                    val targetSurfaces = mutableListOf<Surface>()
                    var isOutputConfigList = false
                    for (item in rawItems) {
                        when (item) {
                            is OutputConfiguration -> {
                                isOutputConfigList = true
                                item.surfaces.forEach { s -> if (s != null && s.isValid) targetSurfaces.add(s) }
                            }
                            is Surface -> if (item.isValid) targetSurfaces.add(item)
                        }
                    }
                    if (targetSurfaces.isEmpty()) return@intercept chain.proceed()

                    val deviceKey = System.identityHashCode(device)
                    deviceSessions.remove(deviceKey)?.release()

                    val previewMeta = targetSurfaces.firstNotNullOfOrNull { surfaceMetaMap[System.identityHashCode(it)] }
                    val dummyTex = SurfaceTexture(false).apply {
                        setDefaultBufferSize((previewMeta?.width ?: 640).coerceIn(320, 1920), (previewMeta?.height ?: 480).coerceIn(240, 1080))
                    }
                    val dummySurface = Surface(dummyTex)
                    val session = DeviceSession(dummyTex, dummySurface)

                    for (surface in targetSurfaces) {
                        val meta = surfaceMetaMap[System.identityHashCode(surface)]
                        if (RemoteConfigBridge.isUsbLive()) {
                            val id = StreamClient.attach(surface, meta?.width ?: 1280, meta?.height ?: 720, meta?.format ?: ImageFormat.PRIVATE)
                                ?: run { session.release(); return@intercept chain.proceed() }
                            session.hostStreams.add(id)
                            continue
                        }
                        val feeder = LocalSurfaceFeeder(surface, meta?.width ?: 1280, meta?.height ?: 720, meta?.format ?: ImageFormat.PRIVATE)
                        feeder.start()
                        session.feeders.add(feeder)
                    }
                    deviceSessions[deviceKey] = session

                    if (sessionConfigIdx >= 0 && Build.VERSION.SDK_INT >= 28) {
                        val oldCfg = origArgs[sessionConfigIdx] as SessionConfiguration
                        origArgs[sessionConfigIdx] = SessionConfiguration(oldCfg.sessionType, listOf(OutputConfiguration(dummySurface)), oldCfg.executor, oldCfg.stateCallback)
                    } else if (listIndices.isNotEmpty()) {
                        val idx = listIndices.firstOrNull { i ->
                            val c = origArgs.getOrNull(i) as? List<*>
                            c != null && c.any { it is OutputConfiguration || it is Surface }
                        } ?: listIndices.first()
                        origArgs[idx] = if (isOutputConfigList) listOf(OutputConfiguration(dummySurface)) else listOf(dummySurface)
                    }

                    Log.i(TAG, "Redirected ${session.feeders.size + session.hostStreams.size} Camera2 surface(s)")
                    chain.proceed(origArgs)
                }
        }

        val submitMethods = deviceImplClass.declaredMethods.filter { m ->
            m.name == "submitCaptureRequest" && m.parameterTypes.isNotEmpty() && m.parameterTypes[0] == List::class.java
        }

        for (method in submitMethods) {
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .intercept { chain ->
                    val device = chain.thisObject ?: return@intercept chain.proceed()
                    val session = deviceSessions[System.identityHashCode(device)] ?: return@intercept chain.proceed()
                    val requests = chain.args[0] as? List<*> ?: return@intercept chain.proceed()
                    val originals = IdentityHashMap<CaptureRequest, ArraySet<Surface>>()
                    try {
                        for (reqObj in requests) {
                            val req = reqObj as? CaptureRequest ?: continue
                            swapRequestSurfaces(req, session.dummySurface)?.let { originals[req] = it }
                        }
                        return@intercept chain.proceed()
                    } finally {
                        for ((req, origSet) in originals) restoreRequestSurfaces(req, origSet)
                    }
                }
        }

        runCatching {
            val closeMethod = deviceImplClass.getDeclaredMethod("close")
            module.hook(closeMethod).intercept { chain ->
                (chain.thisObject)?.let { deviceSessions.remove(System.identityHashCode(it))?.release() }
                chain.proceed()
            }
        }

        module.log(Log.INFO, TAG, "Hooked ${createMethods.size} createCaptureSession*, ${submitMethods.size} submitCaptureRequest")
    }

    private fun shouldHookDevice(device: Any): Boolean {
        val usbLive = RemoteConfigBridge.isUsbLive()
        val filter = if (usbLive) RemoteConfigBridge.usbTargetLens() else RemoteConfigBridge.currentState.lensFilter
        if (filter == CameraLensFilter.ALL) return true
        val cameraId = (device as? CameraDevice)?.id ?: return !usbLive
        val facing = runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? Application ?: return !usbLive
            val cm = app.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return !usbLive
            cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING)
        }.getOrNull() ?: return !usbLive
        return when (filter) {
            CameraLensFilter.ALL -> true
            CameraLensFilter.BACK -> facing == CameraCharacteristics.LENS_FACING_BACK
            CameraLensFilter.FRONT -> facing == CameraCharacteristics.LENS_FACING_FRONT
        }
    }

    private fun getSurfaceSetField(): Field? {
        surfaceSetField?.let { return it }
        return runCatching {
            CaptureRequest::class.java.getDeclaredField("mSurfaceSet").apply { isAccessible = true }
        }.getOrNull().also { surfaceSetField = it }
    }

    @Suppress("UNCHECKED_CAST")
    private fun swapRequestSurfaces(req: CaptureRequest, dummySurface: Surface): ArraySet<Surface>? {
        val field = getSurfaceSetField() ?: return null
        return runCatching {
            val current = field.get(req) as? ArraySet<Surface> ?: return null
            val copy = ArraySet(current)
            val replacement = ArraySet<Surface>(1).apply { add(dummySurface) }
            field.set(req, replacement)
            copy
        }.getOrNull()
    }

    private fun restoreRequestSurfaces(req: CaptureRequest, origSet: ArraySet<Surface>) {
        val field = getSurfaceSetField() ?: return
        runCatching { field.set(req, origSet) }
    }
}
