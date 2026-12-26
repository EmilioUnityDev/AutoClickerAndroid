package io.github.emiliounitydev.autoclicker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import io.github.emiliounitydev.autoclicker.Diag
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Servicio de accesibilidad: inyecta gestos (toques y arrastres) y la tecla
 * Atrás. Solo lee una pantalla: el diálogo del sistema que pide permiso de
 * captura, y solo justo después de pedirlo la propia app (ver Consent), para
 * pulsar «Compartir pantalla».
 */
class ClickerAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        Diag.log("accesibilidad", "conectada · ${Diag.memory()}")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        Diag.log("accesibilidad", "DESVINCULADA por el sistema (onUnbind) · ${Diag.memory()}")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Diag.log("accesibilidad", "DESTRUIDA (onDestroy) · ${Diag.memory()}")
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onLowMemory() {
        Diag.log("accesibilidad", "aviso de POCA MEMORIA del sistema · ${Diag.memory()}")
        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        Diag.log("accesibilidad", "onTrimMemory ${Diag.trimName(level)} · ${Diag.memory()} · ${Diag.system(this)}")
        super.onTrimMemory(level)
    }

    private var lastDump = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !Consent.armed(this)) return
        // El diálogo de captura es de SystemUI en AOSP, pero HyperOS puede
        // mostrarlo desde otro paquete y no siempre es la ventana activa:
        // se miran todas las ventanas mientras la marca esté puesta.
        val roots = buildList {
            rootInActiveWindow?.let { add(it) }
            runCatching { windows }.getOrNull()?.forEach { w -> w.root?.let { add(it) } }
        }
        for (root in roots) for (t in Consent.ACCEPT) {
            val node = root.findAccessibilityNodeInfosByText(t)
                .firstOrNull { it.text?.toString()?.trim().equals(t, ignoreCase = true) } ?: continue
            var n: android.view.accessibility.AccessibilityNodeInfo? = node
            while (n != null && !n.isClickable) n = n.parent
            if (n?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) {
                Consent.disarm(this)
                Diag.log("captura", "diálogo de captura aceptado automáticamente («$t», ${root.packageName})")
                return
            }
        }
        // Sin botón conocido: anotar los textos visibles (una vez cada 3 s)
        // para poder añadir el de esta versión del sistema.
        val now = System.currentTimeMillis()
        if (now - lastDump > 3000) {
            lastDump = now
            val texts = mutableListOf<String>()
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 25 || texts.size > 40) return
                n.text?.toString()?.takeIf { it.isNotBlank() && it.length < 40 }?.let { texts += it }
                for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
            }
            roots.forEach { walk(it, 0) }
            Diag.log("captura", "esperando el diálogo de captura (${event.packageName}): ${texts.distinct().take(20)}")
        }
    }
    override fun onInterrupt() {
        Diag.log("accesibilidad", "interrumpida (onInterrupt)")
    }

    suspend fun tap(x: Int, y: Int, durationMs: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(1).toLong()))
    }

    suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, holdMs: Int, endHoldMs: Int = 0): Boolean {
        if (endHoldMs > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // (Pausa inicial opcional) + desplazamiento + dedo quieto en el punto
            // final antes de soltar: trazos encadenados; sin inercia al soltar.
            val start = Path().apply { moveTo(x1.toFloat(), y1.toFloat()) }
            var stroke = if (holdMs > 0) {
                GestureDescription.StrokeDescription(start, 0, holdMs.toLong(), true).also { if (!dispatch(it)) return false }
            } else null
            val move = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
            stroke = stroke?.continueStroke(move, 0, durationMs.coerceAtLeast(1).toLong(), true)
                ?: GestureDescription.StrokeDescription(move, 0, durationMs.coerceAtLeast(1).toLong(), true)
            if (!dispatch(stroke)) return false
            val still = Path().apply { moveTo(x2.toFloat(), y2.toFloat()) }
            return dispatch(stroke.continueStroke(still, 0, endHoldMs.toLong(), false))
        }
        if (holdMs > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Mantener pulsado y luego desplazarse: dos trazos encadenados.
            val p1 = Path().apply { moveTo(x1.toFloat(), y1.toFloat()) }
            val hold = GestureDescription.StrokeDescription(p1, 0, holdMs.toLong(), true)
            if (!dispatch(hold)) return false
            val p2 = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
            return dispatch(hold.continueStroke(p2, 0, durationMs.coerceAtLeast(1).toLong(), false))
        } else {
            val p = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
            return dispatch(GestureDescription.StrokeDescription(p, 0, durationMs.coerceAtLeast(1).toLong()))
        }
    }

    suspend fun back() {
        performGlobalAction(GLOBAL_ACTION_BACK)
        delay(150)
    }

    suspend fun home() {
        performGlobalAction(GLOBAL_ACTION_HOME)
        delay(150)
    }

    private suspend fun dispatch(stroke: GestureDescription.StrokeDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val g = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    companion object {
        @Volatile
        var instance: ClickerAccessibilityService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }
}

/** Tamaño real de la pantalla (incluye barras del sistema), en vertical. */
object ScreenInfo {
    fun size(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    fun density(ctx: Context): Int = ctx.resources.displayMetrics.densityDpi
}
