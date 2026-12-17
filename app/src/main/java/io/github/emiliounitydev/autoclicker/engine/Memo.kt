package io.github.emiliounitydev.autoclicker.engine

import kotlin.math.abs

/**
 * Memoria de «ya visto» (paso `memo` + condiciones `memo:<clave>`), igual que
 * `vision.fingerprint` / `fp_same` / `fp_remembered` de la versión de PC.
 *
 * Huella = luminancia media de [GX]×[GY] celdas de la región (muestreo cada
 * 2 px del frame). Dos huellas son la misma tarjeta si casi todas las celdas
 * coinciden (un dígito distinto, p. ej. «2/8» → «3/8», ya las diferencia).
 */
class Memo(private val clock: () -> Long) {
    private class Entry(val fp: IntArray, val until: Long)
    private val store = HashMap<String, MutableList<Entry>>()
    private val pending = HashMap<String, IntArray?>()

    private fun list(key: String): MutableList<Entry> {
        val now = clock()
        val l = store.getOrPut(key) { mutableListOf() }
        l.removeAll { it.until <= now }
        while (l.size > 60) l.removeAt(0)
        return l
    }

    fun arm(key: String, fp: IntArray?) { pending[key] = fp }

    /** Recuerda la candidata; true si había una. */
    fun commit(key: String, ttlS: Int): Boolean {
        val fp = pending.remove(key) ?: return false
        list(key).add(Entry(fp, clock() + ttlS * 1000L))
        return true
    }

    /** ¿La región (±[reachPx] px del frame en vertical) coincide con alguna recordada? */
    fun has(f: Frame, key: String, x1: Double, y1: Double, x2: Double, y2: Double, reachPx: Double): Boolean {
        val l = list(key)
        if (l.isEmpty()) return false
        val r = maxOf(1, Math.round(reachPx).toInt())
        for (dy in -r..r) {
            val fp = fingerprint(f, x1, y1, x2, y2, dy) ?: continue
            if (l.any { same(fp, it.fp) }) return true
        }
        return false
    }

    companion object {
        const val GX = 40
        const val GY = 10

        /** Región ya en px del frame (sin truncar); `dy` en px del frame. */
        fun fingerprint(f: Frame, rx1: Double, ry1: Double, rx2: Double, ry2: Double, dy: Int = 0): IntArray? {
            val x1 = rx1.toInt(); val y1 = ry1.toInt() + dy
            val x2 = rx2.toInt(); val y2 = ry2.toInt() + dy
            if (x1 < 0 || y1 < 0 || x2 > f.width || y2 > f.height || x2 - x1 < GX || y2 - y1 < GY) return null
            val out = IntArray(GX * GY)
            for (cy in 0 until GY) {
                val ya = y1 + (y2 - y1) * cy / GY; val yb = y1 + (y2 - y1) * (cy + 1) / GY
                for (cx in 0 until GX) {
                    val xa = x1 + (x2 - x1) * cx / GX; val xb = x1 + (x2 - x1) * (cx + 1) / GX
                    var s = 0L; var n = 0
                    var y = ya
                    while (y < yb) {
                        var x = xa
                        val row = y * f.width
                        while (x < xb) {
                            val p = f.pixels[row + x]
                            s += ((p shr 16) and 0xff) * 299L + ((p shr 8) and 0xff) * 587L + (p and 0xff) * 114L
                            n++
                            x += 2
                        }
                        y += 2
                    }
                    out[cy * GX + cx] = if (n > 0) (s / (1000L * n)).toInt() else 0
                }
            }
            return out
        }

        fun same(a: IntArray, b: IntArray): Boolean {
            if (a.size != b.size) return false
            var big = 0; var tot = 0L
            for (i in a.indices) {
                val d = abs(a[i] - b[i])
                tot += d
                if (d > 20 && ++big > 1) return false
            }
            return tot.toDouble() / a.size < 6
        }
    }
}
