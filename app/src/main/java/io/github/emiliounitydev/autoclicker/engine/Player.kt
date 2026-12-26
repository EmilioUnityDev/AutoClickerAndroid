package io.github.emiliounitydev.autoclicker.engine

import io.github.emiliounitydev.autoclicker.model.ClickStep
import io.github.emiliounitydev.autoclicker.model.ColorCondition
import io.github.emiliounitydev.autoclicker.model.DragStep
import io.github.emiliounitydev.autoclicker.model.IfImageStep
import io.github.emiliounitydev.autoclicker.model.Mapping
import io.github.emiliounitydev.autoclicker.model.MemoStep
import io.github.emiliounitydev.autoclicker.model.PluginStep
import io.github.emiliounitydev.autoclicker.model.Plugins
import io.github.emiliounitydev.autoclicker.model.RestartAppStep
import io.github.emiliounitydev.autoclicker.model.SnapshotStep
import io.github.emiliounitydev.autoclicker.model.Screen
import io.github.emiliounitydev.autoclicker.model.Sequence
import io.github.emiliounitydev.autoclicker.model.Step
import io.github.emiliounitydev.autoclicker.model.SubsequenceStep
import io.github.emiliounitydev.autoclicker.model.WaitImageStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** Lo que el reproductor necesita del dispositivo (servicio real o pruebas). */
interface DeviceIO {
    /** Coordenadas en píxeles de la pantalla real. */
    suspend fun tap(x: Int, y: Int, durationMs: Int)
    suspend fun drag(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, holdMs: Int, endHoldMs: Int = 0)
    suspend fun back()
    /** Cierra y vuelve a abrir la app `pkg`. false si no se pudo. */
    suspend fun restartApp(pkg: String, restMs: Long = 0): Boolean = false
    /** Memoria disponible del sistema en MB (null = no se sabe). */
    fun availableMemMb(): Long? = null
    /** Guarda una captura para aprender (ver SnapshotStep). */
    fun saveSnapshot(frame: Frame, label: String, context: List<String>, maxFiles: Int) {}
    /** Último fotograma (null si no hay captura activa). */
    fun frame(): Frame?
    val screenWidth: Int
    val screenHeight: Int
}

interface PlayerListener {
    fun status(text: String) {}
    fun step(step: Step) {}
    fun tapped(x: Int, y: Int) {}
}

class StopSequence(msg: String) : Exception(msg)
private class SkipIteration : Exception()
private class BreakLoop : Exception()

/**
 * Intérprete de secuencias, con la misma semántica que `player.py` de PC:
 * subsecuencias con repeticiones (null = ∞), esperas/condiciones de color con
 * `also`/`unless`, `on_timeout` continue/skip/break/stop y freno de pagos.
 */
class Player(
    private val seq: Sequence,
    private val io: DeviceIO,
    private val listener: PlayerListener,
    mode: Mapping.Mode? = null,
    /** Reloj en ms (inyectable para pruebas con tiempo virtual). */
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val src = Mapping.sourceScreen(seq)
    private val dst = Screen(io.screenWidth, io.screenHeight)
    private val mapper = Mapping.Mapper(src, dst, mode ?: Mapping.defaultMode(src, dst))

    suspend fun run(steps: List<Step> = seq.steps) {
        if (!Mapping.sameFormat(src, dst)) {
            listener.status("Aviso: secuencia de ${src.width}×${src.height} en pantalla " +
                "${io.screenWidth}×${io.screenHeight}; posiciones aproximadas (mapea la secuencia).")
        }
        try {
            runSteps(steps)
        } catch (_: SkipIteration) {
        } catch (_: BreakLoop) {
        }
    }

    private suspend fun runSteps(steps: List<Step>) {
        for (s in steps) {
            coroutineContext.ensureActive()
            val d = if (s is SubsequenceStep && s.delayMaxMs > s.delayBeforeMs)
                kotlin.random.Random.nextInt(s.delayBeforeMs, s.delayMaxMs + 1) else s.delayBeforeMs
            if (d > 0) delay(d.toLong())
            listener.step(s)
            when (s) {
                is ClickStep -> doClick(s)
                is DragStep -> doDrag(s)
                is SubsequenceStep -> doSub(s)
                is RestartAppStep -> doRestart(s)
                is WaitImageStep -> doWait(s)
                is IfImageStep -> doIf(s)
                is SnapshotStep -> doSnapshot(s)
                is MemoStep -> doMemo(s)
                is PluginStep -> {
                    // Saltar un paso que espera algo (p. ej. «wait_number») haría
                    // que lo siguiente se ejecutase antes de tiempo: se para.
                    if (Plugins.blocksIfMissing(s.type)) {
                        throw StopSequence("El paso «${s.type}» aún no existe en Android: secuencia detenida sin tocar.")
                    }
                    listener.status("Saltado: complemento «${s.pluginId}» no disponible.")
                }
            }
        }
    }

    // ------------------------------------------------------------ acciones
    // ------------------------------------------------------------ aprender
    /** Últimas acciones (para acompañar las capturas de aprendizaje). */
    private val recent = ArrayDeque<String>()
    private fun note(t: String) {
        val now = clock()
        recent.addLast("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(now))} $t")
        while (recent.size > 15) recent.removeFirst()
    }
    private var learnOn: SnapshotStep? = null
    private var lastSnap = Long.MIN_VALUE / 2
    private val streaks = HashMap<SnapshotStep, LongArray>()   // [inicio, última vez, guardada]

    private suspend fun doSnapshot(s: SnapshotStep) {
        learnOn = s
        val now = clock()
        val st = streaks.getOrPut(s) { longArrayOf(now, now, 0) }
        if (now - st[1] > 3000) { st[0] = now; st[2] = 0 }   // se cortó: racha nueva
        st[1] = now
        if (st[2] == 0L && now - st[0] >= s.afterMs) {
            st[2] = 1
            snap(s, "${s.name} (${(now - st[0]) / 1000} s)")
        }
    }

    private suspend fun snap(s: SnapshotStep, label: String) {
        val now = clock()
        if (now - lastSnap < s.minIntervalS * 1000L) return
        val f = io.frame() ?: return
        lastSnap = now
        listener.status("📸 Captura para aprender: $label")
        io.saveSnapshot(f, label, recent.toList(), s.maxFiles)
    }

    /** Muchos toques en el mismo sitio en poco tiempo = bucle sin avanzar. */
    private val taps = ArrayDeque<LongArray>()
    private suspend fun checkRepeats(x: Int, y: Int) {
        val s = learnOn ?: return
        val now = clock()
        taps.addLast(longArrayOf(now, x.toLong(), y.toLong()))
        while (taps.isNotEmpty() && now - taps.first()[0] > 120_000) taps.removeFirst()
        val same = taps.count { kotlin.math.abs(it[1] - x) <= 20 && kotlin.math.abs(it[2] - y) <= 20 }
        if (same >= 25) {
            taps.clear()
            snap(s, "toques repetidos en ($x, $y)")
        }
    }

    private suspend fun doClick(s: ClickStep) {
        if (s.button == "right") {
            checkGuards(null)
            io.back()
            return
        }
        val x = mapper.x(s.x)
        val y = mapper.y(s.y, s.anchorY)
        checkGuards(x to y)
        listener.tapped(x, y)
        note("toque ($x, $y)")
        checkRepeats(x, y)
        io.tap(x, y, s.durationMs)
    }

    private suspend fun doDrag(s: DragStep) {
        val x1 = mapper.x(s.x1); val y1 = mapper.y(s.y1, s.anchorY)
        checkGuards(x1 to y1)
        listener.tapped(x1, y1)
        note("arrastre ($x1, $y1)")
        io.drag(x1, y1, mapper.x(s.x2), mapper.y(s.y2, s.anchorY), s.durationMs, s.holdMs, s.endHoldMs)
    }

    private var lastRestart: Long? = null

    private suspend fun doRestart(s: RestartAppStep) {
        val now = clock()
        val last = lastRestart ?: now.also { lastRestart = it }
        if (s.pkg.isEmpty()) return
        val byTime = now - last >= s.everyMin * 60_000L
        // Por memoria: como mucho uno cada 5 min (tras reiniciar tarda en liberarse).
        val avail = if (s.belowMb > 0) io.availableMemMb() else null
        val byMem = avail != null && avail < s.belowMb && now - last >= 5 * 60_000L
        if (!byTime && !byMem) return
        lastRestart = now
        listener.status("♻ Reiniciando el juego (llevaba ${(now - last) / 60_000} min" +
            (if (byMem) ", memoria libre $avail MB" else "") + ")…")
        // El juego queda cerrado un rato al azar antes de abrirlo (por memoria
        // o por tiempo).
        val restMs = if (s.restMax > 0)
            kotlin.random.Random.nextLong(s.restMin * 60_000L, s.restMax * 60_000L + 1) else 0L
        if (restMs > 0) listener.status("♻ Juego cerrado ${restMs / 60_000} min (" +
            (if (byMem) "falta de memoria" else "${s.everyMin} min jugando") + ")…")
        if (!io.restartApp(s.pkg, restMs)) {
            listener.status("♻ No se pudo reiniciar el juego; se sigue.")
            return
        }
        // Los 60 min de juego cuentan desde que se vuelve a abrir (no desde
        // que se cerró: el descanso no cuenta como juego).
        lastRestart = clock()
        try {
            runSteps(s.steps)
        } catch (_: SkipIteration) {
        } catch (_: BreakLoop) {
        }
    }

    private suspend fun doSub(s: SubsequenceStep) {
        var i = 0
        while (s.repeats == null || i < s.repeats!!) {
            coroutineContext.ensureActive()
            i++
            try {
                runSteps(s.steps)
            } catch (_: SkipIteration) {
                continue
            } catch (_: BreakLoop) {
                break
            }
        }
    }

    private suspend fun doWait(s: WaitImageStep) {
        val deadline = clock() + s.timeoutMs
        var lastStatus = 0L
        while (true) {
            coroutineContext.ensureActive()
            val (ok, fr) = evaluate(s.condition, s.also, s.unless)
            if (ok) return
            val now = clock()
            if (now - lastStatus > 1000) {
                listener.status("Esperando «${s.name}»… (${(deadline - now).coerceAtLeast(0) / 1000}s, f=${"%.2f".format(fr)})")
                lastStatus = now
            }
            if (now >= deadline) {
                when (s.onTimeout) {
                    "continue" -> return
                    "skip" -> throw SkipIteration()
                    "break" -> throw BreakLoop()
                    else -> {
                        listener.status("Tiempo agotado esperando «${s.name}».")
                        throw StopSequence("Tiempo agotado esperando «${s.name}»")
                    }
                }
            }
            delay(s.pollMs.toLong().coerceAtLeast(20))
        }
    }

    private suspend fun doIf(s: IfImageStep) {
        val (ok, fr) = evaluate(s.condition, s.also, s.unless)
        listener.status("Condición «${s.name}»: ${if (ok) "sí" else "no"} (f=${"%.2f".format(fr)})")
        if (ok && s.thenSteps.isNotEmpty()) note("✓ ${s.name}")
        runSteps(if (ok) s.thenSteps else s.elseSteps)
    }

    // -------------------------------------------------------------- visión
    private suspend fun frameOrWait(): Frame {
        // Hasta 60 s: si Android corta la captura (reinicio del juego), la app
        // la pide de nuevo sola y tarda unos segundos en volver.
        repeat(600) {
            io.frame()?.let { return it }
            delay(100)
        }
        throw StopSequence("Sin captura de pantalla: concede el permiso de captura.")
    }

    private suspend fun evaluate(c: ColorCondition, also: List<ColorCondition>, unless: List<ColorCondition>): Pair<Boolean, Double> {
        val f = frameOrWait()
        val sx = f.width.toDouble() / io.screenWidth
        val sy = f.height.toDouble() / io.screenHeight
        val memoU = unless.filter { it.color.startsWith("memo:") }
        val res = Vision.evalStep(f, mapper.cond(c), also.map { mapper.cond(it) },
            (if (memoU.isEmpty()) unless else unless - memoU.toSet()).map { mapper.cond(it) }, sx, sy)
        if (!res.first || memoU.isEmpty()) return res
        val reach = 16.0 * io.screenWidth / src.width * sy    // ±16 px de la secuencia, en px del frame
        for (m in memoU) {
            val mc = mapper.cond(m)
            if (memo.has(f, m.color.substring(5), mc.x1 * sx, mc.y1 * sy, mc.x2 * sx, mc.y2 * sy, reach)) return false to res.second
        }
        return res
    }

    // ------------------------------------------------------------ memoria
    private val memo = Memo(clock)

    private suspend fun doMemo(s: MemoStep) {
        when (s.op) {
            "arm" -> {
                val f = frameOrWait()
                val sx = f.width.toDouble() / io.screenWidth
                val sy = f.height.toDouble() / io.screenHeight
                memo.arm(s.key, Memo.fingerprint(f, mapper.x(s.x1) * sx, mapper.y(s.y1, s.anchorY) * sy,
                    mapper.x(s.x2) * sx, mapper.y(s.y2, s.anchorY) * sy))
            }
            "commit" -> if (memo.commit(s.key, s.ttlS)) {
                note("🧠 recordada (${s.key})")
                listener.status("Memoria «${s.key}»: ${s.name}")
            }
        }
    }

    /** Freno de emergencia: si hay una pantalla prohibida, parar sin tocar. */
    private fun checkGuards(point: Pair<Int, Int>?) {
        if (seq.guards.isEmpty()) return
        val f = io.frame() ?: return
        val sx = f.width.toDouble() / io.screenWidth
        val sy = f.height.toDouble() / io.screenHeight
        for (g in seq.guards) {
            if (g.conditions.isEmpty()) continue
            if (g.conditions.all { Vision.eval(f, mapper.cond(it), sx, sy).first }) {
                val a = g.allow
                if (a != null && point != null) {
                    val ax1 = mapper.x(a[0]); val ay1 = mapper.y(a[1])
                    val ax2 = mapper.x(a[2]); val ay2 = mapper.y(a[3])
                    if (point.first in ax1..ax2 && point.second in ay1..ay2) continue
                }
                listener.status("⛔ FRENO: «${g.name}» en pantalla — secuencia detenida sin tocar.")
                throw StopSequence("Freno: ${g.name}")
            }
        }
    }
}
