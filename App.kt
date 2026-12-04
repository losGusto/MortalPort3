package com.gustavo.umk3

import android.app.Activity
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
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
        if (hypot(dx, dy) < hw(i) * 0.22f) return 0
        val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
        val idx = ((floor((deg + 22.5) / 45.0).toInt() % 8) + 8) % 8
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
        if (act != MotionEvent.ACTION_CANCEL) {
            for (p in 0 until e.pointerCount) {
                if ((act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_POINTER_UP) && p == e.actionIndex) continue
                val px = e.getX(p)
                val py = e.getY(p)
                for (i in 0 until n) {
                    if (hit(i, px, py)) {
                        nd[i] = true
                        m = if (i >= base) m or comboKeys[i - base] else if (all[i] == Ctl.DPAD) m or dpadBits(i, px, py) else m or bitOf(all[i])
                    }
                }
            }
        }
        val ff = Ctl.FF.ordinal
        val mn = Ctl.MENU.ordinal
        var buzz = false
        for (i in 0 until n) if ((i >= base || all[i] != Ctl.DPAD) && nd[i] && !down[i]) buzz = true
        val dirNow = m and (Pad.UP or Pad.DOWN or Pad.LEFT or Pad.RIGHT)
        if (dirNow != 0 && dirNow != lastDir) buzz = true
        lastDir = dirNow
        if (buzz) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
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
            Ctl.B -> 0xFF5AA9F