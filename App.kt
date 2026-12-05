package com.gustavo.umk3

import android.app.Activity
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// =====================================================================
//  Ponte nativa (núcleo libretro snes9x)
// =====================================================================
object Native {
    init { System.loadLibrary("umk3native") }
    external fun loadCore(path: String, sysDir: String, saveDir: String): String
    external fun loadGame(romPath: String): Boolean
    external fun fps(): Double
    external fun sampleRate(): Double
    external fun setSurface(s: Surface?)
    external fun setInput(port: Int, mask: Int)
    external fun run(frames: Int, audio: ShortArray): Int
    external fun reset()
    external fun unload()
}

// Bits no padrão libretro
object Pad {
    const val B = 1 shl 0
    const val Y = 1 shl 1
    const val SELECT = 1 shl 2
    const val START = 1 shl 3
    const val UP = 1 shl 4
    const val DOWN = 1 shl 5
    const val LEFT = 1 shl 6
    const val RIGHT = 1 shl 7
    const val A = 1 shl 8
    const val X = 1 shl 9
    const val L = 1 shl 10
    const val R = 1 shl 11
}

object Cfg {
    const val PORT = 5555
    fun p(c: Context): SharedPreferences = c.getSharedPreferences("umk3", Context.MODE_PRIVATE)
    fun romFile(c: Context) = File(c.filesDir, "rom.sfc")
}

private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

private fun roundBg(color: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
        if (stroke > 0) setStroke(stroke, strokeColor)
    }

@Suppress("DEPRECATION")
private fun Activity.hideUi() {
    window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    if (Build.VERSION.SDK_INT >= 28) {
        val a = window.attributes
        a.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        window.attributes = a
    }
}

// =====================================================================
//  Multiplayer (lockstep por TCP)
// =====================================================================
object NetSession {
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var inp: DataInputStream? = null
    private val queue = LinkedBlockingQueue<Int>()
    @Volatile var alive = false

    fun attach(s: Socket) {
        close()
        s.tcpNoDelay = true
        socket = s
        out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64))
        val i = DataInputStream(BufferedInputStream(s.getInputStream()))
        inp = i
        queue.clear()
        alive = true
        Thread({
            try {
                while (alive) queue.put(i.readUnsignedShort())
            } catch (_: Exception) {
            }
            alive = false
            queue.offer(-1)
        }, "net-read").start()
    }

    fun send(mask: Int): Boolean = try {
        val o = out!!
        o.writeShort(mask)
        o.flush()
        true
    } catch (_: Exception) {
        false
    }

    fun recv(): Int = queue.poll(15, TimeUnit.SECONDS) ?: -1

    fun close() {
        alive = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        out = null
        inp = null
    }
}

// =====================================================================
//  Controles na tela (movíveis e redimensionáveis) — visual moderno "vidro"
// =====================================================================
enum class Ctl(val key: String) {
    DPAD("dpad"), A("a"), B("b"), X("x"), Y("y"),
    L("l"), R("r"), START("start"), SELECT("select"), FF("ff"), MENU("menu")
}

class ControlsView(ctx: Context, private val edit: Boolean) : View(ctx) {
    private val all = Ctl.values()
    private val base = all.size
    private val maxCombos = 12
    private var n = base
    private val cx = FloatArray(base + maxCombos)
    private val cy = FloatArray(base + maxCombos)
    private val cs = FloatArray(base + maxCombos) { 1f }
    private val down = BooleanArray(base + maxCombos)
    private val comboName = arrayOfNulls<String>(maxCombos)
    private val comboKeys = IntArray(maxCombos)
    private val comboSeq = arrayOfNulls<IntArray>(maxCombos)
    private val recSteps = ArrayList<Int>()
    private var recLastT = -1L
    private var recLastMask = 0
    private var u = 1f
    private var mask = 0
    private var lastDir = 0
    private var dragDx = 0f
    private var dragDy = 0f

    var selected = -1
    var style = 2          // fixo: Nintendo (A direita, B baixo, Y esquerda, X cima)
    var fastLevel = 1
    var opacity = 0.85f
    var onMask: ((Int) -> Unit)? = null
    var onFast: (() -> Unit)? = null
    var onMenu: (() -> Unit)? = null
    var onSelect: ((Int) -> Unit)? = null
    var onMacro: ((IntArray) -> Unit)? = null
    var recording = false
    var haptic = true

    private val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val chev = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val selP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.04f
    }
    private val path = Path()
    private val path2 = Path()
    private val rect = RectF()
    private val rect2 = RectF()
    private var dpadPointer = -1
    private var dpadActive = false
    private var dpadKx = 0f
    private var dpadKy = 0f
    private var dpadDir = -1
    private val shCache = arrayOfNulls<Shader>(base + maxCombos)
    private val shKey = IntArray(base + maxCombos)

    private fun a(v: Int): Int = (v * opacity).toInt().coerceIn(0, 255)

    private fun defaultPos(i: Int): Pair<Float, Float> {
        val gx = 1.75f * u / max(width, 1)
        val gy = 1.75f * u / max(height, 1)
        return when (all[i]) {
            Ctl.DPAD -> 0.15f to 0.68f
            Ctl.A -> (0.86f + gx) to 0.66f
            Ctl.B -> 0.86f to (0.66f + gy)
            Ctl.Y -> (0.86f - gx) to 0.66f
            Ctl.X -> 0.86f to (0.66f - gy)
            Ctl.L -> 0.09f to 0.10f
            Ctl.R -> 0.91f to 0.10f
            Ctl.START -> 0.56f to 0.92f
            Ctl.SELECT -> 0.44f to 0.92f
            Ctl.FF -> 0.64f to 0.08f
            Ctl.MENU -> 0.36f to 0.08f
        }
    }

    fun load() {
        if (width == 0 || height == 0) return
        val p = Cfg.p(context)
        for (i in 0 until base) {
            val d = defaultPos(i)
            val k = all[i].key
            cx[i] = p.getFloat(k + "_x", d.first)
            cy[i] = p.getFloat(k + "_y", d.second)
            cs[i] = p.getFloat(k + "_s", 1f)
        }
        loadCombos(p)
        style = 2
        opacity = p.getFloat("opacity", 0.85f)
        haptic = p.getBoolean("haptic", true)
        invalidate()
    }

    private fun parseSeq(t: String): IntArray? {
        val out = ArrayList<Int>()
        for (part in t.split(";")) {
            val q = part.split(":")
            if (q.size != 2) continue
            val m = q[0].toIntOrNull() ?: continue
            val d = q[1].toIntOrNull() ?: continue
            out.add(m)
            out.add(d.coerceIn(1, 2000))
        }
        return if (out.isEmpty()) null else out.toIntArray()
    }

    private fun seqString(sq: IntArray?): String {
        if (sq == null) return ""
        return (0 until sq.size / 2).joinToString(";") { sq[it * 2].toString() + ":" + sq[it * 2 + 1] }
    }

    private fun loadCombos(p: SharedPreferences) {
        n = base
        val raw = p.getString("combos", "") ?: ""
        for (line in raw.split("\n")) {
            if (n - base >= maxCombos) break
            val f = line.split("|")
            if (f.size != 5 && f.size != 6) continue
            val keys = f[1].toIntOrNull() ?: continue
            val x = f[2].toFloatOrNull() ?: continue
            val y = f[3].toFloatOrNull() ?: continue
            val sc = f[4].toFloatOrNull() ?: continue
            comboName[n - base] = f[0]
            comboKeys[n - base] = keys
            comboSeq[n - base] = if (f.size == 6 && f[5].isNotEmpty()) parseSeq(f[5]) else null
            cx[n] = x
            cy[n] = y
            cs[n] = sc
            down[n] = false
            n++
        }
        if (selected >= n) selected = -1
    }

    fun save() {
        val e = Cfg.p(context).edit()
        for (i in 0 until base) {
            val k = all[i].key
            e.putFloat(k + "_x", cx[i])
            e.putFloat(k + "_y", cy[i])
            e.putFloat(k + "_s", cs[i])
        }
        e.putFloat("opacity", opacity)
        val sb = StringBuilder()
        for (j in 0 until n - base) {
            if (j > 0) sb.append("\n")
            sb.append(comboName[j] ?: "?").append("|").append(comboKeys[j]).append("|")
                .append(cx[base + j]).append("|").append(cy[base + j]).append("|").append(cs[base + j])
                .append("|").append(seqString(comboSeq[j]))
        }
        e.putString("combos", sb.toString())
        e.apply()
    }

    fun reset() {
        val e = Cfg.p(context).edit()
        for (c in all) {
            e.remove(c.key + "_x")
            e.remove(c.key + "_y")
            e.remove(c.key + "_s")
        }
        e.remove("opacity")
        e.remove("combos")
        e.apply()
        selected = -1
        load()
        onSelect?.invoke(selected)
    }

    fun selScale(): Float = if (selected >= 0) cs[selected] else 1f

    fun setSelScale(v: Float) {
        if (selected < 0) return
        cs[selected] = v.coerceIn(0.5f, 2.2f)
        invalidate()
    }

    fun applyAll() {
        if (selected < 0) return
        val v = cs[selected]
        for (i in 0 until n) cs[i] = v
        invalidate()
    }

    fun addCombo(name: String, keys: Int, seq: IntArray? = null): Boolean {
        if (n - base >= maxCombos) return false
        val j = n - base
        comboName[j] = name.replace("|", "").replace("\n", " ").take(6)
        comboKeys[j] = keys
        comboSeq[j] = seq
        cx[n] = 0.80f - 0.07f * (j / 3)
        cy[n] = 0.20f + 0.11f * (j % 3)
        cs[n] = 1f
        down[n] = false
        selected = n
        n++
        onSelect?.invoke(selected)
        invalidate()
        return true
    }

    fun removeSelectedCombo(): Boolean {
        if (selected < base || selected >= n) return false
        val j = selected - base
        for (k in j until n - base - 1) {
            comboName[k] = comboName[k + 1]
            comboKeys[k] = comboKeys[k + 1]
            comboSeq[k] = comboSeq[k + 1]
            cx[base + k] = cx[base + k + 1]
            cy[base + k] = cy[base + k + 1]
            cs[base + k] = cs[base + k + 1]
            down[base + k] = false
        }
        n--
        selected = -1
        onSelect?.invoke(-1)
        invalidate()
        return true
    }

    fun startRecording() {
        recording = true
        recSteps.clear()
        recLastT = -1L
        recLastMask = 0
        selected = -1
        onSelect?.invoke(-1)
        invalidate()
    }

    private fun endRecording() {
        recording = false
        mask = 0
        lastDir = 0
        java.util.Arrays.fill(down, false)
        invalidate()
    }

    fun cancelRecording() {
        endRecording()
    }

    fun releaseAll() {
        mask = 0
        lastDir = 0
        dpadPointer = -1
        dpadActive = false
        dpadDir = -1
        java.util.Arrays.fill(down, false)
        onMask?.invoke(0)
        invalidate()
    }

    fun stopRecording(): IntArray? {
        val now = android.os.SystemClock.uptimeMillis()
        if (recLastT >= 0 && recLastMask != 0 && recSteps.size / 2 < 80) {
            recSteps.add(recLastMask)
            recSteps.add((now - recLastT).toInt().coerceIn(16, 2000))
        }
        endRecording()
        return if (recSteps.isEmpty()) null else recSteps.toIntArray()
    }

    private fun recordStep(m: Int) {
        val t = android.os.SystemClock.uptimeMillis()
        if (recLastT < 0) {
            if (m == 0) return
            recLastT = t
            recLastMask = m
            return
        }
        if (recSteps.size / 2 >= 80) return
        var d = (t - recLastT).toInt().coerceAtLeast(16)
        if (recLastMask == 0) d = d.coerceAtMost(500)
        recSteps.add(recLastMask)
        recSteps.add(d.coerceAtMost(2000))
        recLastT = t
        recLastMask = m
    }

    fun setOpacityValue(v: Float) {
        opacity = v.coerceIn(0.3f, 1f)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        u = min(w, h) * 0.06f
        load()
    }

    private fun hw(i: Int): Float {
        if (i >= base) return 1.25f * u * cs[i]
        val b = when (all[i]) {
            Ctl.DPAD -> 3f
            Ctl.A, Ctl.B, Ctl.X, Ctl.Y -> 1.2f
            Ctl.L, Ctl.R -> 1.9f
            Ctl.START, Ctl.SELECT -> 1.4f
            Ctl.FF, Ctl.MENU -> 1.1f
        }
        return b * u * cs[i]
    }

    private fun hh(i: Int): Float {
        if (i >= base) return 1.25f * u * cs[i]
        val b = when (all[i]) {
            Ctl.DPAD -> 3f
            Ctl.A, Ctl.B, Ctl.X, Ctl.Y -> 1.2f
            Ctl.L, Ctl.R -> 0.95f
            Ctl.START, Ctl.SELECT -> 0.6f
            Ctl.FF, Ctl.MENU -> 0.7f
        }
        return b * u * cs[i]
    }

    private fun hit(i: Int, px: Float, py: Float): Boolean {
        val dx = px - cx[i] * width
        val dy = py - cy[i] * height
        if (i >= base) return hypot(dx, dy) <= hw(i) * 1.15f
        return when (all[i]) {
            Ctl.DPAD -> hypot(dx, dy) <= hw(i) * 1.25f
            Ctl.A, Ctl.B, Ctl.X, Ctl.Y -> hypot(dx, dy) <= hw(i) * 1.15f
            else -> abs(dx) <= hw(i) + 0.3f * u && abs(dy) <= hh(i) + 0.3f * u
        }
    }

    private fun bitOf(c: Ctl): Int = when (c) {
        Ctl.A -> Pad.A
        Ctl.B -> Pad.B
        Ctl.X -> Pad.X
        Ctl.Y -> Pad.Y
        Ctl.L -> Pad.L
        Ctl.R -> Pad.R
        Ctl.START -> Pad.START
        Ctl.SELECT -> Pad.SELECT
        else -> 0
    }

    private fun dpadBits(i: Int, px: Float, py: Float): Int {
        val dx = px - cx[i] * width
        val dy = py - cy[i] * height
        if (hypot(dx, dy) < hw(i) * 0.22f) {
            dpadDir = -1
            return 0
        }
        val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
        val pos = ((deg + 22.5) / 45.0 + 8.0) % 8.0
        var idx = floor(pos).toInt() % 8
        val f = pos - floor(pos)
        val last = dpadDir
        // histerese: perto da divisa entre duas direções, mantém a anterior (evita "tremer")
        if (last >= 0 && last != idx) {
            if (last == (idx + 7) % 8 && f < 0.22) idx = last
            else if (last == (idx + 1) % 8 && f > 0.78) idx = last
        }
        dpadDir = idx
        return when (idx) {
            0 -> Pad.RIGHT
            1 -> Pad.RIGHT or Pad.DOWN
            2 -> Pad.DOWN
            3 -> Pad.LEFT or Pad.DOWN
            4 -> Pad.LEFT
            5 -> Pad.LEFT or Pad.UP
            6 -> Pad.UP
            else -> Pad.RIGHT or Pad.UP
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (edit && !recording) return editTouch(e)
        val act = e.actionMasked
        val nd = BooleanArray(n)
        var m = 0
        var dpadSeen = false
        val dpi = Ctl.DPAD.ordinal
        if (act != MotionEvent.ACTION_CANCEL) {
            for (p in 0 until e.pointerCount) {
                val pid = e.getPointerId(p)
                if ((act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP) && p == e.actionIndex) {
                    if (pid == dpadPointer) dpadPointer = -1
                    continue
                }
                val px = e.getX(p)
                val py = e.getY(p)
                if (pid == dpadPointer || (dpadPointer == -1 && hit(dpi, px, py))) {
                    // este dedo é do D-pad: segue valendo mesmo se escorregar para fora dele
                    dpadPointer = pid
                    dpadSeen = true
                    dpadKx = px
                    dpadKy = py
                    nd[dpi] = true
                    m = m or dpadBits(dpi, px, py)
                    continue
                }
                for (i in 0 until n) {
                    if (i == dpi) continue
                    if (hit(i, px, py)) {
                        nd[i] = true
                        m = if (i >= base) m or comboKeys[i - base] else m or bitOf(all[i])
                    }
                }
            }
        } else {
            dpadPointer = -1
        }
        dpadActive = dpadSeen
        if (!dpadSeen) dpadDir = -1
        val ff = Ctl.FF.ordinal
        val mn = Ctl.MENU.ordinal
        var buzz = false
        for (i in 0 until n) if ((i >= base || all[i] != Ctl.DPAD) && nd[i] && !down[i]) buzz = true
        val dirNow = m and (Pad.UP or Pad.DOWN or Pad.LEFT or Pad.RIGHT)
        if (dirNow != 0 && dirNow != lastDir) buzz = true
        lastDir = dirNow
        if (buzz && haptic) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (nd[ff] && !down[ff]) onFast?.invoke()
        if (nd[mn] && !down[mn]) onMenu?.invoke()
        for (i in base until n) {
            if (nd[i] && !down[i]) {
                val sq = comboSeq[i - base]
                if (sq != null) onMacro?.invoke(sq)
            }
        }
        for (i in 0 until n) down[i] = nd[i]
        if (recording && m != mask) recordStep(m)
        if (m != mask) {
            mask = m
            onMask?.invoke(m)
        }
        invalidate()
        return true
    }

    private fun editTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                selected = -1
                for (i in n - 1 downTo 0) {
                    if (hit(i, e.x, e.y)) {
                        selected = i
                        dragDx = e.x - cx[i] * width
                        dragDy = e.y - cy[i] * height
                        break
                    }
                }
                onSelect?.invoke(selected)
            }
            MotionEvent.ACTION_MOVE -> if (selected >= 0) {
                cx[selected] = ((e.x - dragDx) / width).coerceIn(0.02f, 0.98f)
                cy[selected] = ((e.y - dragDy) / height).coerceIn(0.03f, 0.97f)
            }
        }
        invalidate()
        return true
    }

    // ---------- rótulos por estilo ----------
    private fun accent(c: Ctl): Int = when (style) {
        0 -> when (c) {
            Ctl.A -> 0xFFFF5252.toInt()
            Ctl.B -> 0xFF4CD964.toInt()
            Ctl.Y -> 0xFF4DA3FF.toInt()
            else -> 0xFFFFD33D.toInt()
        }
        1 -> when (c) {
            Ctl.A -> 0xFFFF6B6B.toInt()
            Ctl.B -> 0xFF5AA9FF.toInt()
            Ctl.Y -> 0xFFF48FB1.toInt()
            else -> 0xFF5FE3A1.toInt()
        }
        else -> 0xFFE6E6EE.toInt()
    }

    // Posições fixas do SNES: A = direita, B = baixo, Y = esquerda, X = cima
    private fun faceLetter(c: Ctl): String? = when (style) {
        0 -> when (c) { Ctl.A -> "B"; Ctl.B -> "A"; Ctl.Y -> "X"; else -> "Y" }
        2 -> when (c) { Ctl.A -> "A"; Ctl.B -> "B"; Ctl.Y -> "Y"; else -> "X" }
        else -> null
    }

    private fun labelOf(c: Ctl): String = when (c) {
        Ctl.L -> when (style) { 0 -> "LB"; 1 -> "L1"; else -> "L" }
        Ctl.R -> when (style) { 0 -> "RB"; 1 -> "R1"; else -> "R" }
        Ctl.START -> when (style) { 0 -> "MENU"; 1 -> "OPT"; else -> "START" }
        Ctl.SELECT -> when (style) { 0 -> "VIEW"; 1 -> "SHARE"; else -> "SEL" }
        Ctl.FF -> "\u25B6\u25B6 ${fastLevel}x"
        else -> "\u2630"
    }

    // ---------- desenho ----------
    private fun radial(i: Int, x: Float, y: Float, r: Float, k: Float, c1: Int, c2: Int): Shader {
        val key = ((((x.toInt() * 31 + y.toInt()) * 31 + r.toInt()) * 31 + c1) * 31) + c2
        val cached = shCache[i]
        if (cached != null && shKey[i] == key) return cached
        val sh = RadialGradient(x - r * 0.3f, y - r * 0.4f, r * k, c1, c2, Shader.TileMode.CLAMP)
        shCache[i] = sh
        shKey[i] = key
        return sh
    }

    private fun linear(i: Int, x: Float, y: Float, h: Float, c1: Int, c2: Int): Shader {
        val key = ((((x.toInt() * 31 + y.toInt()) * 31 + h.toInt()) * 31 + c1) * 31) + c2
        val cached = shCache[i]
        if (cached != null && shKey[i] == key) return cached
        val sh = LinearGradient(x, y - h, x, y + h, c1, c2, Shader.TileMode.CLAMP)
        shCache[i] = sh
        shKey[i] = key
        return sh
    }

    private var iconB: Bitmap? = null
    private var iconY: Bitmap? = null
    private var iconA: Bitmap? = null
    private var iconsTried = false
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val iconNormal = PorterDuffColorFilter(0xFFE6E6EE.toInt(), PorterDuff.Mode.SRC_IN)
    private val iconPressed = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)

    private fun loadIcons() {
        if (iconsTried) return
        iconsTried = true
        try {
            iconB = BitmapFactory.decodeResource(resources, R.drawable.ic_fist)
        } catch (_: Exception) {
        }
        try {
            iconY = BitmapFactory.decodeResource(resources, R.drawable.ic_burst)
        } catch (_: Exception) {
        }
        try {
            iconA = BitmapFactory.decodeResource(resources, R.drawable.ic_foot)
        } catch (_: Exception) {
        }
    }

    // desenha o ícone do botão (B = punho, Y = soco com explosão, A = pegada); false = botão sem ícone
    private fun drawIcon(cv: Canvas, ctl: Ctl, x: Float, y: Float, r: Float, on: Boolean): Boolean {
        loadIcons()
        val bm: Bitmap = (when (ctl) {
            Ctl.B -> iconB
            Ctl.Y -> iconY
            Ctl.A -> iconA
            else -> null
        }) ?: return false
        iconPaint.colorFilter = if (on) iconPressed else iconNormal
        iconPaint.alpha = a(255)
        val h = if (ctl == Ctl.Y) r * 0.84f else r * 0.66f
        rect.set(x - h, y - h, x + h, y + h)
        cv.drawBitmap(bm, null, rect, iconPaint)
        return true
    }

    private fun drawPsSymbol(cv: Canvas, c: Ctl, x: Float, y: Float, r: Float, color: Int) {
        chev.color = color
        chev.alpha = a(255)
        chev.strokeWidth = r * 0.16f
        val s = r * 0.42f
        when (c) {
            Ctl.A -> cv.drawCircle(x, y, s, chev)
            Ctl.B -> {
                cv.drawLine(x - s, y - s, x + s, y + s, chev)
                cv.drawLine(x - s, y + s, x + s, y - s, chev)
            }
            Ctl.Y -> cv.drawRect(x - s, y - s, x + s, y + s, chev)
            else -> {
                path2.reset()
                path2.moveTo(x, y - s * 1.1f)
                path2.lineTo(x + s * 1.05f, y + s * 0.8f)
                path2.lineTo(x - s * 1.05f, y + s * 0.8f)
                path2.close()
                cv.drawPath(path2, chev)
            }
        }
    }

    private fun drawFace(cv: Canvas, i: Int, x: Float, y: Float, r0: Float) {
        val ctl = all[i]
        val on = down[i]
        val acc = accent(ctl)
        val r = if (on) r0 * 0.94f else r0
        if (on) {
            glow.color = acc
            for (k in 3 downTo 1) {
                glow.alpha = a(24 * (4 - k))
                cv.drawCircle(x, y, r * (1f + 0.13f * k), glow)
            }
        }
        val c1 = if (on) Color.argb(a(200), Color.red(acc), Color.green(acc), Color.blue(acc))
        else Color.argb(a(85), 255, 255, 255)
        val c2 = Color.argb(a(if (on) 170 else 135), 10, 10, 18)
        glass.shader = radial(i, x, y, r, 1.45f, c1, c2)
        cv.drawCircle(x, y, r, glass)
        glass.shader = null
        rim.color = acc
        rim.alpha = a(if (on) 255 else 210)
        rim.strokeWidth = max(2f, u * 0.06f)
        cv.drawCircle(x, y, r, rim)
        if (drawIcon(cv, ctl, x, y, r, on)) return
        val letter = faceLetter(ctl)
        if (letter != null) {
            txt.color = if (on) Color.WHITE else acc
            txt.alpha = a(255)
            txt.textSize = r * 0.95f
            cv.drawText(letter, x, y - (txt.descent() + txt.ascent()) / 2f, txt)
        } else {
            drawPsSymbol(cv, ctl, x, y, r, if (on) Color.WHITE else acc)
        }
    }

    private fun drawPill(cv: Canvas, i: Int, x: Float, y: Float, w: Float, h: Float, label: String) {
        val on = down[i]
        val sc = if (on) 0.95f else 1f
        rect.set(x - w * sc, y - h * sc, x + w * sc, y + h * sc)
        if (on) {
            glow.color = Color.WHITE
            for (k in 2 downTo 1) {
                glow.alpha = a(26 * (3 - k))
                rect2.set(rect)
                rect2.inset(-h * 0.2f * k, -h * 0.2f * k)
                cv.drawRoundRect(rect2, h * 1.3f, h * 1.3f, glow)
            }
        }
        glass.shader = linear(
            i, x, y, h,
            Color.argb(a(if (on) 160 else 85), 255, 255, 255),
            Color.argb(a(if (on) 120 else 135), 10, 10, 18)
        )
        cv.drawRoundRect(rect, h, h, glass)
        glass.shader = null
        rim.color = Color.WHITE
        rim.alpha = a(if (on) 255 else 170)
        rim.strokeWidth = max(2f, u * 0.05f)
        cv.drawRoundRect(rect, h, h, rim)
        txt.color = Color.WHITE
        txt.alpha = a(if (on) 255 else 225)
        txt.textSize = min(h * 1.0f, (2f * w * 0.82f) / (label.length * 0.66f))
        cv.drawText(label, x, y - (txt.descent() + txt.ascent()) / 2f, txt)
    }

    private fun drawDpad(cv: Canvas, x: Float, y: Float, r: Float) {
        val t = r * 0.34f
        val cr = t * 0.9f
        path.reset()
        rect.set(x - r, y - t, x + r, y + t)
        path.addRoundRect(rect, cr, cr, Path.Direction.CW)
        rect.set(x - t, y - r, x + t, y + r)
        path.addRoundRect(rect, cr, cr, Path.Direction.CW)
        glass.shader = radial(
            Ctl.DPAD.ordinal, x, y, r, 1.5f,
            Color.argb(a(85), 255, 255, 255), Color.argb(a(135), 10, 10, 18)
        )
        cv.drawPath(path, glass)
        glass.shader = null
        rim.color = Color.WHITE
        rim.alpha = a(170)
        rim.strokeWidth = max(2f, u * 0.05f)
        cv.drawPath(path, rim)

        val dirs = intArrayOf(Pad.RIGHT, Pad.DOWN, Pad.LEFT, Pad.UP)
        for (k in 0 until 4) {
            val on = (mask and dirs[k]) != 0
            cv.save()
            cv.rotate(90f * k, x, y)
            if (on) {
                glow.color = Color.WHITE
                glow.alpha = a(95)
                rect.set(x + t * 0.2f, y - t, x + r, y + t)
                cv.drawRoundRect(rect, cr, cr, glow)
            }
            chev.color = Color.WHITE
            chev.alpha = a(if (on) 255 else 150)
            chev.strokeWidth = max(2f, r * 0.085f)
            path2.reset()
            path2.moveTo(x + r * 0.62f, y - t * 0.55f)
            path2.lineTo(x + r * 0.80f, y)
            path2.lineTo(x + r * 0.62f, y + t * 0.55f)
            cv.drawPath(path2, chev)
            cv.restore()
        }
        glow.color = Color.WHITE
        glow.alpha = a(60)
        cv.drawCircle(x, y, t * 0.32f, glow)
        if (dpadActive) {
            var kx = dpadKx - x
            var ky = dpadKy - y
            val d = hypot(kx, ky)
            val lim = r * 0.6f
            if (d > lim) {
                kx = kx / d * lim
                ky = ky / d * lim
            }
            glow.alpha = a(70)
            cv.drawCircle(x + kx, y + ky, t * 0.9f, glow)
            glow.alpha = a(180)
            cv.drawCircle(x + kx, y + ky, t * 0.5f, glow)
        }
    }

    private fun drawSelection(cv: Canvas, i: Int, x: Float, y: Float) {
        selP.color = 0xFFFFD54F.toInt()
        for (pass in 0..1) {
            selP.alpha = if (pass == 0) 80 else 255
            selP.strokeWidth = if (pass == 0) u * 0.3f else u * 0.1f
            if (i >= base) cv.drawCircle(x, y, hw(i) * 1.22f, selP)
            else when (all[i]) {
                Ctl.DPAD -> cv.drawCircle(x, y, hw(i) * 1.12f, selP)
                Ctl.A, Ctl.B, Ctl.X, Ctl.Y -> cv.drawCircle(x, y, hw(i) * 1.22f, selP)
                else -> {
                    val pad = u * 0.22f
                    rect.set(x - hw(i) - pad, y - hh(i) - pad, x + hw(i) + pad, y + hh(i) + pad)
                    cv.drawRoundRect(rect, hh(i) + pad, hh(i) + pad, selP)
                }
            }
        }
    }

    private fun drawCombo(cv: Canvas, i: Int, x: Float, y: Float) {
        val on = down[i]
        val acc = if (comboSeq[i - base] != null) 0xFF4DD0E1.toInt() else 0xFFFFC107.toInt()
        val r0 = hw(i)
        val r = if (on) r0 * 0.94f else r0
        if (on) {
            glow.color = acc
            for (k in 3 downTo 1) {
                glow.alpha = a(24 * (4 - k))
                rect2.set(x - r, y - r, x + r, y + r)
                rect2.inset(-r * 0.13f * k, -r * 0.13f * k)
                cv.drawRoundRect(rect2, r * 0.6f, r * 0.6f, glow)
            }
        }
        val c1 = if (on) Color.argb(a(200), Color.red(acc), Color.green(acc), Color.blue(acc))
        else Color.argb(a(85), 255, 255, 255)
        val c2 = Color.argb(a(if (on) 170 else 135), 10, 10, 18)
        glass.shader = radial(i, x, y, r, 1.45f, c1, c2)
        rect.set(x - r, y - r, x + r, y + r)
        cv.drawRoundRect(rect, r * 0.5f, r * 0.5f, glass)
        glass.shader = null
        rim.color = acc
        rim.alpha = a(if (on) 255 else 210)
        rim.strokeWidth = max(2f, u * 0.06f)
        cv.drawRoundRect(rect, r * 0.5f, r * 0.5f, rim)
        val label = comboName[i - base] ?: "?"
        txt.color = if (on) Color.WHITE else acc
        txt.alpha = a(255)
        txt.textSize = min(r * 0.8f, (2f * r * 0.8f) / (max(label.length, 1) * 0.66f))
        cv.drawText(label, x, y - (txt.descent() + txt.ascent()) / 2f, txt)
    }

    override fun onDraw(c: Canvas) {
        for (i in 0 until n) {
            val x = cx[i] * width
            val y = cy[i] * height
            if (i >= base) {
                drawCombo(c, i, x, y)
            } else {
                val ctl = all[i]
                when (ctl) {
                    Ctl.DPAD -> drawDpad(c, x, y, hw(i))
                    Ctl.A, Ctl.B, Ctl.X, Ctl.Y -> drawFace(c, i, x, y, hw(i))
                    else -> drawPill(c, i, x, y, hw(i), hh(i), labelOf(ctl))
                }
            }
            if (edit && i == selected) drawSelection(c, i, x, y)
        }
    }
}

// =====================================================================
//  Menu principal
// =====================================================================
class MenuActivity : Activity() {
    private lateinit var romText: TextView
    private var hostServer: ServerSocket? = null

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val RED = 0xFFE01B24.toInt()
    private val GOLD = 0xFFFFC107.toInt()
    private val GRAY = 0xFF9A9AA6.toInt()

    private lateinit var romSub: TextView
    private lateinit var romDot: View
    private lateinit var romBtn: Button
    private lateinit var playBtn: TextView
    private lateinit var logo: ImageView
    private var floatAnim: ValueAnimator? = null

    private fun glass(radiusDp: Int = 20): GradientDrawable =
        roundBg(0x14FFFFFF, dp(radiusDp), dp(1), 0x2EFFFFFF)

    private fun lp(w: Int, h: Int, top: Int = 0, weight: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight).apply { topMargin = top }

    @Suppress("ClickableViewAccessibility")
    private fun pressable(v: View): View {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
        return v
    }

    private fun txt(t: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun section(t: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(View(this@MenuActivity).apply { background = roundBg(RED, dp(2)) }, LinearLayout.LayoutParams(dp(4), dp(16)))
        addView(txt(t, 12f, 0xFFE0E0E8.toInt(), true).apply { letterSpacing = 0.22f }, lp(WRAP, WRAP).apply { leftMargin = dp(10) })
    }

    private fun tile(icon: String, title: String, sub: String, onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(6), dp(12), dp(6), dp(12))
        background = glass(18)
        isClickable = true
        addView(txt(icon, 26f, Color.WHITE).apply { gravity = Gravity.CENTER })
        addView(txt(title, 13f, Color.WHITE, true).apply { gravity = Gravity.CENTER }, lp(WRAP, WRAP, dp(6)))
        addView(txt(sub, 10f, GRAY).apply { gravity = Gravity.CENTER }, lp(WRAP, WRAP, dp(2)))
        setOnClickListener { onClick() }
        pressable(this)
    }

    private fun pickRom() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, 1)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = 0xFF07070C.toInt()
        window.navigationBarColor = 0xFF040406.toInt()

        val root = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF07070C.toInt(), 0xFF1A0508.toInt(), 0xFF040406.toInt())
            )
        }
        // brilho avermelhado atrás do logo
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(210).toFloat()
                colors = intArrayOf(0x99D32F2F.toInt(), 0x00000000)
                setGradientCenter(0.5f, 0.5f)
            }
        }, FrameLayout.LayoutParams(dp(420), dp(420), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = -dp(70) })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(34), dp(20), dp(28))
        }
        scroll.addView(col, FrameLayout.LayoutParams(MATCH, WRAP))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))

        // ---- cabeçalho ----
        logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_fg)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        col.addView(logo, lp(dp(190), dp(190)))

        val title = txt("MORTAL KOMBAT", 32f, RED, true).apply {
            letterSpacing = 0.1f
            gravity = Gravity.CENTER
            setShadowLayer(18f, 0f, 4f, 0xAA000000.toInt())
        }
        title.post {
            title.paint.shader = LinearGradient(
                0f, 0f, 0f, title.textSize * 1.1f,
                intArrayOf(0xFFFFE082.toInt(), 0xFFFF7043.toInt(), 0xFFD50000.toInt()), null, Shader.TileMode.CLAMP
            )
            title.invalidate()
        }
        col.addView(title, lp(WRAP, WRAP, -dp(10)))

        val subRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        subRow.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0x00FFC107, GOLD))
        }, lp(0, dp(2), 0, 1f))
        subRow.addView(txt("ULTIMATE 3", 20f, GOLD, true).apply {
            letterSpacing = 0.4f
            setPadding(dp(14), 0, dp(14), 0)
        })
        subRow.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(GOLD, 0x00FFC107))
        }, lp(0, dp(2), 0, 1f))
        col.addView(subRow, lp(MATCH, WRAP, dp(2)))

        col.addView(txt("SNES  \u2022  EUROPA (PAL)", 11f, GRAY).apply {
            letterSpacing = 0.15f
            setPadding(dp(14), dp(5), dp(14), dp(5))
            background = roundBg(0x14FFFFFF, dp(12), dp(1), 0x26FFFFFF)
        }, lp(WRAP, WRAP, dp(12)))

        // ---- cartão da ROM ----
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(14), dp(14))
            background = glass(20)
        }
        romDot = View(this)
        card.addView(romDot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(12) })
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        romText = txt("", 15f, Color.WHITE, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        romSub = txt("", 12f, GRAY)
        info.addView(romText)
        info.addView(romSub)
        card.addView(info, LinearLayout.LayoutParams(0, WRAP, 1f))
        romBtn = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            setPadding(dp(18), 0, dp(18), 0)
            background = roundBg(0x33FFFFFF, dp(20), dp(1), 0x55FFFFFF)
            setOnClickListener { pickRom() }
        }
        card.addView(romBtn, LinearLayout.LayoutParams(WRAP, dp(40)))
        col.addView(card, lp(MATCH, WRAP, dp(24)))

        // ---- jogar ----
        playBtn = txt("\u25B6   JOGAR", 22f, Color.WHITE, true).apply {
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
            setShadowLayer(8f, 0f, 3f, 0x99000000.toInt())
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFFE53935.toInt(), 0xFFB71C1C.toInt(), 0xFF7F0000.toInt())
            ).apply {
                cornerRadius = dp(36).toFloat()
                setStroke(dp(2), GOLD)
            }
            isClickable = true
            setOnClickListener { if (needRom()) launch("single") }
        }
        pressable(playBtn)
        col.addView(playBtn, lp(MATCH, dp(72), dp(16)))

        // ---- multiplayer ----
        col.addView(section("MULTIPLAYER"), lp(MATCH, WRAP, dp(28)))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(tile("\uD83D\uDC65", "Local 2P", "2\u00BA com controle") { if (needRom()) launch("local") }, lp(0, dp(104), 0, 1f))
        row.addView(tile("\uD83D\uDCE1", "Hospedar", "Criar sala") { host() }, lp(0, dp(104), 0, 1f).apply { leftMargin = dp(10); rightMargin = dp(10) })
        row.addView(tile("\uD83C\uDF10", "Entrar", "Digitar o IP") { join() }, lp(0, dp(104), 0, 1f))
        col.addView(row, lp(MATCH, WRAP, dp(10)))
        col.addView(txt("Online: o anfitri\u00E3o passa o IP do celular (porta ${Cfg.PORT}).", 11f, 0xFF7C7C88.toInt()).apply {
            gravity = Gravity.CENTER
        }, lp(MATCH, WRAP, dp(8)))

        // ---- controles ----
        col.addView(section("CONTROLES"), lp(MATCH, WRAP, dp(24)))
        val ctl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = glass(20)
            isClickable = true
            setOnClickListener { startActivity(Intent(this@MenuActivity, EditorActivity::class.java)) }
        }
        ctl.addView(txt("\uD83C\uDFAE", 26f, Color.WHITE))
        val ct = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ct.addView(txt("Controles na tela", 15f, Color.WHITE, true))
        ct.addView(txt("Mover, redimensionar e criar combos", 12f, GRAY))
        ctl.addView(ct, LinearLayout.LayoutParams(0, WRAP, 1f).apply { leftMargin = dp(14) })
        ctl.addView(txt("\u203A", 28f, GRAY))
        pressable(ctl)
        col.addView(ctl, lp(MATCH, WRAP, dp(10)))

        // ---- rodapé ----
        val ver = try {
            "v" + (packageManager.getPackageInfo(packageName, 0).versionName ?: "")
        } catch (_: Exception) {
            ""
        }
        col.addView(txt("Use sua pr\u00F3pria ROM  \u2022  N\u00FAcleo snes9x (libretro)  $ver", 11f, 0xFF5E5E68.toInt()).apply {
            gravity = Gravity.CENTER
        }, lp(MATCH, WRAP, dp(28)))

        setContentView(root)
        refreshRom()

        // entrada suave dos elementos
        for (i in 0 until col.childCount) {
            val v = col.getChildAt(i)
            v.alpha = 0f
            v.translationY = dp(18).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(60L * i).setDuration(380)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    private fun refreshRom() {
        val f = Cfg.romFile(this)
        val ok = f.exists() && f.length() > 0
        romText.text = if (ok) (Cfg.p(this).getString("rom_name", "rom.sfc") ?: "rom.sfc") else "Nenhuma ROM"
        romSub.text = if (ok) "Pronta para jogar" else "Escolha o arquivo .sfc para come\u00E7ar"
        romDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (ok) 0xFF4CAF50.toInt() else 0xFFE53935.toInt())
        }
        romBtn.text = if (ok) "Trocar" else "Escolher"
        playBtn.alpha = if (ok) 1f else 0.55f
    }

    private fun needRom(): Boolean {
        val f = Cfg.romFile(this)
        if (!f.exists() || f.length() == 0L) {
            toast("Escolha a ROM primeiro.")
            return false
        }
        return true
    }

    private fun launch(mode: String) {
        startActivity(Intent(this, GameActivity::class.java).putExtra("mode", mode))
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data
        if (req != 1 || res != RESULT_OK || uri == null) return
        Thread {
            try {
                val name = queryName(uri)
                val tmp = File(filesDir, "rom.tmp")
                contentResolver.openInputStream(uri)!!.use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o) } }
                if (tmp.length() < 262144L || tmp.length() > 8L * 1024 * 1024) {
                    tmp.delete()
                    runOnUiThread { toast("Esse arquivo n\u00E3o parece uma ROM de SNES.") }
                } else {
                    val rom = Cfg.romFile(this)
                    tmp.copyTo(rom, overwrite = true)
                    tmp.delete()
                    Cfg.p(this).edit().putString("rom_name", name).apply()
                    val ok = looksLikeUmk3(rom)
                    runOnUiThread {
                        refreshRom()
                        toast(if (ok) "ROM carregada!" else "Aviso: n\u00E3o reconheci como Ultimate MK3, mas voc\u00EA pode tentar jogar.")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Erro ao copiar a ROM: ${e.message}") }
            }
        }.start()
    }

    private fun queryName(uri: Uri): String {
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) return c.getString(i)
            }
        } catch (_: Exception) {
        }
        return "rom.sfc"
    }

    private fun looksLikeUmk3(f: File): Boolean {
        return try {
            val d = f.readBytes()
            for (off in intArrayOf(0, 512)) for (base in intArrayOf(0x7FC0, 0xFFC0)) {
                val s = off + base
                if (s + 21 <= d.size) {
                    val t = String(d, s, 21, Charsets.ISO_8859_1).uppercase()
                    if (t.contains("MORTAL") || t.contains("KOMBAT") || t.contains("MK3") || t.contains("MK 3")) return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun localIp(): String {
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (a in Collections.list(ni.inetAddresses)) {
                    if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress ?: ""
                }
            }
        } catch (_: Exception) {
        }
        return "n\u00E3o encontrado"
    }

    private fun host() {
        if (!needRom()) return
        val dlg = AlertDialog.Builder(this)
            .setTitle("Hospedando partida")
            .setMessage("Seu IP: ${localIp()}\nPorta: ${Cfg.PORT}\n\nPe\u00E7a para o amigo tocar em \"Entrar online\" e digitar esse IP.\n\nAguardando conex\u00E3o...")
            .setCancelable(false)
            .setNegativeButton("Cancelar") { _, _ -> try { hostServer?.close() } catch (_: Exception) {} }
            .show()
        Thread {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(Cfg.PORT))
                hostServer = ss
                val s = ss.accept()
                ss.close()
                runOnUiThread {
                    dlg.dismiss()
                    NetSession.attach(s)
                    launch("host")
                }
            } catch (_: Exception) {
                runOnUiThread { if (dlg.isShowing) dlg.dismiss() }
            }
        }.start()
    }

    private fun join() {
        if (!needRom()) return
        val prefs = Cfg.p(this)
        val et = EditText(this).apply {
            hint = "IP do anfitri\u00E3o (ex: 192.168.0.10)"
            setText(prefs.getString("last_ip", ""))
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("Entrar online")
            .setView(box)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Conectar") { _, _ ->
                val ip = et.text.toString().trim()
                if (ip.isEmpty()) {
                    toast("Digite o IP.")
                } else {
                    prefs.edit().putString("last_ip", ip).apply()
                    toast("Conectando...")
                    Thread {
                        try {
                            val s = Socket()
                            s.connect(InetSocketAddress(ip, Cfg.PORT), 10000)
                            runOnUiThread {
                                NetSession.attach(s)
                                launch("guest")
                            }
                        } catch (e: Exception) {
                            runOnUiThread { toast("N\u00E3o consegui conectar: ${e.message}") }
                        }
                    }.start()
                }
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        refreshRom()
        floatAnim?.cancel()
        floatAnim = ValueAnimator.ofFloat(-dp(5).toFloat(), dp(5).toFloat()).apply {
            duration = 2200
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { logo.translationY = it.animatedValue as Float }
            start()
        }
    }

    override fun onPause() {
        super.onPause()
        floatAnim?.cancel()
    }
}

// =====================================================================
//  Tela do jogo
// =====================================================================
class GameActivity : Activity() {
    private lateinit var sv: SurfaceView
    private lateinit var controls: ControlsView
    @Volatile private var touchMask = 0
    @Volatile private var padKeys = 0
    @Volatile private var padAxis = 0
    @Volatile private var padMask = 0
    @Volatile private var paused = false
    @Volatile private var running = false
    @Volatile private var fastLevel = 1
    @Volatile private var resetReq = false
    @Volatile private var pendingMacro: IntArray? = null
    private var mode = "single"
    private var thread: Thread? = null
    private var dialogOpen = false
    private val isNet get() = mode == "host" || mode == "guest"

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        mode = intent.getStringExtra("mode") ?: "single"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val core = File(applicationInfo.nativeLibraryDir, "libsnes9x_libretro_android.so").absolutePath
        val err = Native.loadCore(core, filesDir.absolutePath, filesDir.absolutePath)
        if (err.isNotEmpty()) {
            Toast.makeText(this, "Erro no n\u00FAcleo: $err", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (!Native.loadGame(Cfg.romFile(this).absolutePath)) {
            Toast.makeText(this, "N\u00E3o consegui abrir a ROM.", Toast.LENGTH_LONG).show()
            Native.unload()
            finish()
            return
        }

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        sv = SurfaceView(this)
        root.addView(sv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { Native.setSurface(h.surface) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { Native.setSurface(null) }
        })
        controls = ControlsView(this, false)
        root.addView(controls, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addOnLayoutChangeListener { _, l, t, r, bt, _, _, _, _ ->
            val hh = bt - t
            val ww = r - l
            if (hh > 0 && ww > 0) {
                val w = min(ww, hh * 4 / 3)
                val lp = sv.layoutParams
                if (lp.width != w || lp.height != hh) {
                    lp.width = w
                    lp.height = hh
                    sv.post { sv.layoutParams = lp }
                }
            }
        }
        controls.onMask = { touchMask = it }
        controls.onMacro = { pendingMacro = it }
        controls.onFast = {
            if (!isNet) {
                fastLevel = if (fastLevel >= 3) 1 else fastLevel + 1
                controls.fastLevel = fastLevel
            }
        }
        controls.onMenu = { showMenu() }
        setContentView(root)
        hideUi()

        running = true
        thread = Thread({ emuLoop() }, "emu").also {
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }
    }

    private fun sleepNs(ns: Long) {
        if (ns > 0) Thread.sleep(ns / 1_000_000L, (ns % 1_000_000L).toInt())
    }

    private fun emuLoop() {
        val fps = Native.fps().let { if (it < 10.0) 60.0 else it }
        val sr = Native.sampleRate().toInt().let { if (it < 8000) 32040 else it }
        val frameNs = (1e9 / fps).toLong()
        val bytesPerFrame = (sr / fps).toInt() * 4
        fun makeTrack(): AudioTrack? = try {
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
                )
                .setBufferSizeInBytes(
                    max(
                        AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT),
                        bytesPerFrame * 6
                    )
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            t.play()
            t
        } catch (_: Exception) {
            null
        }
        var track: AudioTrack? = makeTrack()

        val buf = ShortArray(16384)
        val delay = 4
        val lq = ArrayDeque<Int>()
        repeat(delay) { lq.addLast(0) }
        var frame = 0
        var next = System.nanoTime()
        var lastSpeed = 1
        var wasPaused = false
        var macro: IntArray? = null
        var macroIdx = 0
        var macroLeft = 0
        val framesOf = { ms: Int -> (ms * fps / 1000.0 + 0.5).toInt().coerceAtLeast(2) }
        try {
            while (running) {
                if (paused) {
                    if (!wasPaused) {
                        try { track?.release() } catch (_: Exception) {}
                        track = null
                        wasPaused = true
                    }
                    Thread.sleep(25)
                    next = System.nanoTime()
                    continue
                }
                if (wasPaused) {
                    track = makeTrack()
                    wasPaused = false
                    next = System.nanoTime()
                }
                if (resetReq) {
                    Native.reset()
                    resetReq = false
                    macro = null
                }

                val pm = pendingMacro
                if (pm != null) {
                    pendingMacro = null
                    macro = pm
                    macroIdx = 0
                    macroLeft = framesOf(pm[1])
                }
                val mc = macro
                val macroMask = if (mc != null) mc[macroIdx * 2] else 0
                val local = touchMask or macroMask or (if (mode == "local") 0 else padMask)
                val p0: Int
                val p1: Int
                if (isNet) {
                    if (!NetSession.send(local)) { onNetLost(); break }
                    lq.addLast(local)
                    val la = lq.removeFirst()
                    val ra = if (frame < delay) 0 else NetSession.recv()
                    if (ra < 0) { onNetLost(); break }
                    if (mode == "host") { p0 = la; p1 = ra } else { p0 = ra; p1 = la }
                } else {
                    p0 = local
                    p1 = if (mode == "local") padMask else 0
                }
                Native.setInput(0, p0)
                Native.setInput(1, p1)

                val speed = if (isNet) 1 else fastLevel
                if (speed != lastSpeed) {
                    next = System.nanoTime()
                    lastSpeed = speed
                }
                val n = Native.run(speed, buf)
                if (mc != null) {
                    macroLeft -= speed
                    if (macroLeft <= 0) {
                        macroIdx++
                        if (macroIdx * 2 >= mc.size) macro = null else macroLeft = framesOf(mc[macroIdx * 2 + 1])
                    }
                }
                val tk = track
                if (speed == 1 && n > 0 && tk != null) {
                    val wr = tk.write(buf, 0, n, AudioTrack.WRITE_NON_BLOCKING)
                    if (wr == AudioTrack.ERROR_DEAD_OBJECT || wr == AudioTrack.ERROR_INVALID_OPERATION) {
                        try { tk.release() } catch (_: Exception) {}
                        track = makeTrack()
                    }
                }

                next += frameNs
                val d = next - System.nanoTime()
                if (d > 0) {
                    sleepNs(d)
                } else if (d < -frameNs * 6) {
                    next = System.nanoTime()
                }
                frame++
            }
        } catch (_: InterruptedException) {
        }
        try { track?.stop(); track?.release() } catch (_: Exception) {}
    }

    private fun onNetLost() {
        if (!running) return
        runOnUiThread {
            Toast.makeText(this, "Conex\u00E3o perdida.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun showMenu() {
        if (dialogOpen) return
        dialogOpen = true
        if (!isNet) paused = true
        val items = if (isNet) arrayOf("Continuar", "Mover/redimensionar controles", "Sair")
        else arrayOf("Continuar", "Mover/redimensionar controles", "Reiniciar jogo", "Sair")
        AlertDialog.Builder(this)
            .setTitle("Menu")
            .setItems(items) { _, w ->
                when (items[w]) {
                    "Mover/redimensionar controles" -> startActivity(Intent(this, EditorActivity::class.java))
                    "Reiniciar jogo" -> resetReq = true
                    "Sair" -> finish()
                }
            }
            .setOnDismissListener {
                dialogOpen = false
                releaseInputs()
                if (!isNet) paused = false
                hideUi()
            }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        showMenu()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_MODE) {
            if (e.action == KeyEvent.ACTION_DOWN) showMenu()
            return true
        }
        val bit = when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> Pad.B
            KeyEvent.KEYCODE_BUTTON_B -> Pad.A
            KeyEvent.KEYCODE_BUTTON_X -> Pad.Y
            KeyEvent.KEYCODE_BUTTON_Y -> Pad.X
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L2 -> Pad.L
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R2 -> Pad.R
            KeyEvent.KEYCODE_BUTTON_SELECT -> Pad.SELECT
            KeyEvent.KEYCODE_BUTTON_START -> Pad.START
            KeyEvent.KEYCODE_DPAD_UP -> Pad.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> Pad.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> Pad.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> Pad.RIGHT
            else -> 0
        }
        if (bit == 0) return super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_DOWN) padKeys = padKeys or bit
        else if (e.action == KeyEvent.ACTION_UP) padKeys = padKeys and bit.inv()
        padMask = padKeys or padAxis
        return true
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if ((e.source and InputDevice.SOURCE_JOYSTICK) != 0 && e.action == MotionEvent.ACTION_MOVE) {
            val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val x = if (abs(hx) > 0.5f) hx else e.getAxisValue(MotionEvent.AXIS_X)
            val y = if (abs(hy) > 0.5f) hy else e.getAxisValue(MotionEvent.AXIS_Y)
            var m = 0
            if (x < -0.5f) m = m or Pad.LEFT
            if (x > 0.5f) m = m or Pad.RIGHT
            if (y < -0.5f) m = m or Pad.UP
            if (y > 0.5f) m = m or Pad.DOWN
            padAxis = m
            padMask = padKeys or padAxis
            return true
        }
        return super.dispatchGenericMotionEvent(e)
    }

    private fun releaseInputs() {
        padKeys = 0
        padAxis = 0
        padMask = 0
        touchMask = 0
        if (::controls.isInitialized) controls.releaseAll()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideUi() else releaseInputs()
    }

    override fun onResume() {
        super.onResume()
        if (::controls.isInitialized) {
            controls.load()
            controls.fastLevel = fastLevel
        }
        releaseInputs()
        if (!dialogOpen) paused = false
    }

    override fun onPause() {
        super.onPause()
        releaseInputs()
        if (!isNet) paused = true
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        NetSession.close()
        val t = thread
        try { t?.join(3000) } catch (_: Exception) {}
        if (t == null || !t.isAlive) Native.unload()
    }
}

// =====================================================================
//  Editor de controles (acessado pelo menu e pelo jogo)
// =====================================================================
class EditorActivity : Activity() {
    private var panelRef: View? = null
    private var recBarRef: View? = null
    private var cvRef: ControlsView? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val gold = 0xFFFFC107.toInt()
        val root = FrameLayout(this)
        root.addView(object : View(this) {
            private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = 0xFF3A3A48.toInt()
                strokeWidth = 4f
            }
            private val t = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF3A3A48.toInt()
                textAlign = Paint.Align.CENTER
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.3f
            }
            override fun onDraw(c: Canvas) {
                c.drawColor(0xFF0C0C12.toInt())
                val h = height.toFloat()
                val w = min(width.toFloat(), h * 4f / 3f)
                val l = (width - w) / 2f
                c.drawRoundRect(l, 0f, l + w, h, 24f, 24f, box)
                t.textSize = h * 0.045f
                c.drawText("TELA DO JOGO", width / 2f, h * 0.30f, t)
            }
        })
        val cv = ControlsView(this, true)
        root.addView(cv)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = roundBg(0xE6101018.toInt(), dp(20), dp(1), 0x40FFFFFF)
        }
        panel.addView(TextView(this).apply {
            text = "MOVER CONTROLES"
            setTextColor(gold)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.18f
            gravity = Gravity.CENTER
        })
        panel.addView(TextView(this).apply {
            text = "Arraste um bot\u00E3o para mover. Use a barra para mudar o tamanho."
            setTextColor(0xFFA8A8B4.toInt())
            textSize = 11f
            gravity = Gravity.CENTER
        })

        fun tint(sb: SeekBar) {
            sb.progressTintList = ColorStateList.valueOf(gold)
            sb.thumbTintList = ColorStateList.valueOf(gold)
        }
        val sizeLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        val sizeBar = SeekBar(this).apply { max = 170; isEnabled = false }
        tint(sizeBar)
        val opLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        }
        val opBar = SeekBar(this).apply { max = 70 }
        tint(opBar)

        val noSel = "Tamanho: toque num bot\u00E3o"
        sizeLabel.text = noSel
        val op0 = Cfg.p(this).getFloat("opacity", 0.85f)
        opBar.progress = ((op0 * 100).toInt() - 30).coerceIn(0, 70)
        opLabel.text = "Opacidade: ${(op0 * 100).toInt()}%"

        cv.onSelect = { i ->
            if (i >= 0) {
                val pct = (cv.selScale() * 100).toInt()
                sizeBar.isEnabled = true
                sizeBar.progress = (pct - 50).coerceIn(0, 170)
                sizeLabel.text = "Tamanho: $pct%"
            } else {
                sizeBar.isEnabled = false
                sizeLabel.text = noSel
            }
        }
        sizeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    cv.setSelScale((50 + p) / 100f)
                    sizeLabel.text = "Tamanho: ${50 + p}%"
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        opBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    cv.setOpacityValue((30 + p) / 100f)
                    opLabel.text = "Opacidade: ${30 + p}%"
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        panel.addView(sizeLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        panel.addView(sizeBar)
        panel.addView(opLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        panel.addView(opBar)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun mk(text: String, bg: Int, stroke: Int, action: () -> Unit) {
            val bt = Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                background = roundBg(bg, dp(12), dp(1), stroke)
                stateListAnimator = null
                setOnClickListener { action() }
            }
            row.addView(bt, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(3); rightMargin = dp(3) })
        }
        mk("Aplicar a todos", 0xFF22222B.toInt(), 0xFF4A4A56.toInt()) {
            if (cv.selected >= 0) cv.applyAll()
            else Toast.makeText(this, "Selecione um controle primeiro.", Toast.LENGTH_SHORT).show()
        }
        mk("Restaurar", 0xFF22222B.toInt(), 0xFF4A4A56.toInt()) {
            cv.reset()
            val o = (cv.opacity * 100).toInt()
            opBar.progress = (o - 30).coerceIn(0, 70)
            opLabel.text = "Opacidade: $o%"
            Toast.makeText(this, "Controles restaurados", Toast.LENGTH_SHORT).show()
        }
        mk("Salvar", 0xFFC62828.toInt(), gold) { cv.save(); finish() }
        panel.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun mk2(text: String, bg: Int, stroke: Int, action: () -> Unit): Button {
            val bt = Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                background = roundBg(bg, dp(12), dp(1), stroke)
                stateListAnimator = null
                setOnClickListener { action() }
            }
            row2.addView(bt, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(3); rightMargin = dp(3) })
            return bt
        }
        mk2("+ Combo", 0xFF1E3A28.toInt(), 0xFF4CAF50.toInt()) { showComboChoice(cv) }
        mk2("Excluir", 0xFF3A1E1E.toInt(), 0xFFE57373.toInt()) {
            if (!cv.removeSelectedCombo()) Toast.makeText(this, "Selecione uma combina\u00E7\u00E3o criada por voc\u00EA.", Toast.LENGTH_SHORT).show()
        }
        fun hapticLabel(): String =
            if (Cfg.p(this).getBoolean("haptic", true)) "Vibra\u00E7\u00E3o \u2713" else "Vibra\u00E7\u00E3o \u2717"
        val hb = mk2(hapticLabel(), 0xFF22222B.toInt(), 0xFF4A4A56.toInt()) { }
        hb.setOnClickListener {
            val on = !Cfg.p(this).getBoolean("haptic", true)
            Cfg.p(this).edit().putBoolean("haptic", on).apply()
            hb.text = hapticLabel()
            cv.haptic = on
        }
        panel.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val pw = (resources.displayMetrics.widthPixels * 0.46f).toInt()
        root.addView(panel, FrameLayout.LayoutParams(pw, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(40) })

        val recBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundBg(0xE6401010.toInt(), dp(20), dp(1), 0xFFE57373.toInt())
            visibility = View.GONE
        }
        recBar.addView(TextView(this).apply {
            text = "\u25CF GRAVANDO  \u2014  toque nos bot\u00F5es na ordem do combo"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        })
        fun mk3(text: String, bg: Int, action: () -> Unit) {
            val bt = Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                background = roundBg(bg, dp(12), dp(1), 0xFF6A6A76.toInt())
                stateListAnimator = null
                setOnClickListener { action() }
            }
            recBar.addView(bt, LinearLayout.LayoutParams(dp(110), dp(40)).apply { leftMargin = dp(8) })
        }
        mk3("\u25A0 Parar", 0xFFC62828.toInt()) { finishRecording(cv) }
        mk3("Cancelar", 0xFF2A2A36.toInt()) { cancelRecording(cv) }
        root.addView(recBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(10) })
        panelRef = panel
        cvRef = cv
        recBarRef = recBar
        setContentView(root)
        hideUi()
    }

    private fun showComboChoice(cv: ControlsView) {
        val items = arrayOf("Gravar sequ\u00EAncia (recomendado)", "Teclas ao mesmo tempo (A+B)")
        AlertDialog.Builder(this)
            .setTitle("Criar combina\u00E7\u00E3o")
            .setItems(items) { _, w -> if (w == 0) startRecording(cv) else showComboDialog(cv) }
            .show()
    }

    private fun startRecording(cv: ControlsView) {
        Toast.makeText(this, "Fa\u00E7a o combo tocando nos bot\u00F5es (o tempo \u00E9 gravado). Depois toque em Parar.", Toast.LENGTH_LONG).show()
        panelRef?.visibility = View.GONE
        recBarRef?.visibility = View.VISIBLE
        cv.startRecording()
    }

    private fun cancelRecording(cv: ControlsView) {
        cv.cancelRecording()
        recBarRef?.visibility = View.GONE
        panelRef?.visibility = View.VISIBLE
    }

    private fun finishRecording(cv: ControlsView) {
        val seq = cv.stopRecording()
        recBarRef?.visibility = View.GONE
        panelRef?.visibility = View.VISIBLE
        if (seq == null) {
            Toast.makeText(this, "Nada foi gravado.", Toast.LENGTH_SHORT).show()
            return
        }
        val et = EditText(this).apply {
            hint = "Nome do combo (at\u00E9 6 letras)"
            setText("COMBO")
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("Combo gravado (${seq.size / 2} passos)")
            .setView(box)
            .setNegativeButton("Descartar", null)
            .setPositiveButton("Criar") { _, _ ->
                val nm = et.text.toString().trim().ifEmpty { "COMBO" }
                if (cv.addCombo(nm, 0, seq)) {
                    Toast.makeText(this, "Combo criado! Arraste para posicionar e toque em Salvar.", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Limite de 12 combina\u00E7\u00F5es atingido.", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showComboDialog(cv: ControlsView) {
        val names = arrayOf("A", "B", "X", "Y", "L", "R", "START", "SELECT", "\u2191", "\u2193", "\u2190", "\u2192")
        val bits = intArrayOf(Pad.A, Pad.B, Pad.X, Pad.Y, Pad.L, Pad.R, Pad.START, Pad.SELECT, Pad.UP, Pad.DOWN, Pad.LEFT, Pad.RIGHT)
        val boxes = ArrayList<CheckBox>()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val et = EditText(this).apply {
            hint = "Nome do bot\u00E3o (opcional, at\u00E9 6 letras)"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        col.addView(et)
        col.addView(TextView(this).apply {
            text = "Marque de 2 at\u00E9 6 teclas que ser\u00E3o apertadas juntas:"
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        })
        var rowL: LinearLayout? = null
        for (i in names.indices) {
            if (i % 3 == 0) {
                rowL = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                col.addView(rowL)
            }
            val cb = CheckBox(this).apply { text = names[i] }
            boxes.add(cb)
            cb.setOnCheckedChangeListener { b, checked ->
                if (checked && boxes.count { it.isChecked } > 6) {
                    b.isChecked = false
                    Toast.makeText(this, "M\u00E1ximo de 6 teclas por combina\u00E7\u00E3o.", Toast.LENGTH_SHORT).show()
                }
            }
            rowL!!.addView(cb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val sv = ScrollView(this)
        sv.addView(col)
        AlertDialog.Builder(this)
            .setTitle("Criar combina\u00E7\u00E3o")
            .setView(sv)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Criar") { _, _ ->
                var mask = 0
                val picked = ArrayList<String>()
                for (i in names.indices) {
                    if (boxes[i].isChecked) {
                        mask = mask or bits[i]
                        picked.add(names[i])
                    }
                }
                if (picked.size < 2 || picked.size > 6) {
                    Toast.makeText(this, "Marque de 2 at\u00E9 6 teclas.", Toast.LENGTH_SHORT).show()
                } else {
                    var nm = et.text.toString().trim()
                    if (nm.isEmpty()) nm = picked.joinToString("+")
                    if (!cv.addCombo(nm, mask)) {
                        Toast.makeText(this, "Limite de 12 combina\u00E7\u00F5es atingido.", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Criada! Arraste para posicionar e toque em Salvar.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

    override fun onPause() {
        super.onPause()
        cvRef?.save()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideUi()
    }
}
