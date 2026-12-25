package dev.hyperdesk

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.hyperdesk.shell.ShellClient
import dev.hyperdesk.shell.ShellServer.Pointer

/**
 * Turns the phone's screen into a touchpad and keyboard for the monitor.
 * One finger moves the pointer, tap clicks, double-tap-and-hold drags, two fingers scroll, two-finger tap right-clicks.
 */
class TouchpadActivity : Activity() {
    /**
     * Zero-UI translucent activity launched on Display 0 to force Android's WindowManager
     * to transfer global display focus back from the external monitor to the phone.
     */
    class FocusGrabberActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            finish()
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val BTN_LEFT = 272
        private const val BTN_RIGHT = 273

        @Volatile private var instance: TouchpadActivity? = null

        /** Bring the touchpad to the front on the phone with its keyboard up. */
        fun showKeyboard(ctx: Context) {
            val a = instance
            if (a != null && a.resumed) a.setKeyboard(true) else open(ctx, keyboard = true)
        }

        fun hideKeyboard() { instance?.setKeyboard(false) }

        fun open(ctx: Context, keyboard: Boolean = false) {
            val i = Intent(ctx, TouchpadActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra("keyboard", keyboard)
            val o = ActivityOptions.makeBasic()
            o.launchDisplayId = 0
            try { ctx.startActivity(i, o.toBundle()) } catch (_: Exception) {}
        }

        fun grabDisplayFocus(ctx: Context) {
            val i = Intent(ctx, FocusGrabberActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            val o = ActivityOptions.makeBasic()
            o.launchDisplayId = 0
            try { ctx.startActivity(i, o.toBundle()) } catch (_: Exception) {}
        }
    }

    private lateinit var typer: EditText
    private var status: TextView? = null
    private var dim = true
    private var resumed = false
    private var wantKeyboard = false
    private var keepKeyboardOpen = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("keyboard", false)) {
            wantKeyboard = true
            keepKeyboardOpen = true
            if (resumed) setKeyboard(true)
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && keepKeyboardOpen) {
            typer.visibility = View.VISIBLE
            typer.requestFocus()
            typer.postDelayed({
                if (keepKeyboardOpen) {
                    typer.requestFocus()
                    getSystemService(InputMethodManager::class.java)?.showSoftInput(typer, InputMethodManager.SHOW_FORCED)
                }
            }, 60)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun setKeyboard(show: Boolean) {
        keepKeyboardOpen = show
        val imm = getSystemService(InputMethodManager::class.java)
        if (show) {
            typer.visibility = View.VISIBLE
            typer.requestFocus()
            if (hasWindowFocus()) {
                typer.postDelayed({
                    if (keepKeyboardOpen) {
                        typer.requestFocus()
                        imm.showSoftInput(typer, InputMethodManager.SHOW_FORCED)
                    }
                }, 80)
            } else {
                // Global focus is currently on the external monitor; pull it back to Display 0
                grabDisplayFocus(this)
            }
        } else {
            typer.visibility = View.GONE
            imm.hideSoftInputFromWindow(typer.windowToken, 0)
        }
    }

    private fun restoreFocusAfterSend() {
        if (!keepKeyboardOpen) return
        typer.postDelayed({
            if (!keepKeyboardOpen) return@postDelayed
            if (hasWindowFocus()) {
                typer.requestFocus()
                getSystemService(InputMethodManager::class.java)?.showSoftInput(typer, InputMethodManager.SHOW_FORCED)
            } else {
                grabDisplayFocus(this)
            }
        }, 280)
    }

    private fun sendComposedText() {
        val d = desk() ?: return
        val text = typer.text.toString()
        if (text.isNotEmpty()) {
            d.typeText(text)
            typer.text.clear()
        } else {
            d.sendKey(KeyEvent.KEYCODE_ENTER)
        }
        restoreFocusAfterSend()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun desk() = DeskService.instance?.desk

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        instance = this
        wantKeyboard = intent.getBooleanExtra("keyboard", false)
        if (wantKeyboard) keepKeyboardOpen = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF000000.toInt())
        root.setPadding(dp(12), dp(12), dp(12), dp(12))

        val pad = PadView(this)
        root.addView(pad, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Input field shown when the keyboard is active: type full phrases, press Enter to send to the monitor.
        typer = EditText(this)
        typer.hint = "Текст для отправки (Enter — отправить)..."
        typer.setHintTextColor(0xFF6B7280.toInt())
        typer.setTextColor(0xFFFFFFFF.toInt())
        typer.textSize = 15f
        typer.setPadding(dp(14), dp(10), dp(14), dp(10))
        typer.background = GradientDrawable().apply {
            setColor(0xFF15171B.toInt())
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x33FFFFFF)
        }
        typer.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        typer.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_SEND
        typer.visibility = if (keepKeyboardOpen) View.VISIBLE else View.GONE

        typer.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DEL && event.action == KeyEvent.ACTION_DOWN && typer.text.isEmpty()) {
                desk()?.sendKey(KeyEvent.KEYCODE_DEL)
                restoreFocusAfterSend()
                return@setOnKeyListener true
            }
            false
        }
        typer.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                sendComposedText()
                true
            } else {
                false
            }
        }
        val typerLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        typerLp.setMargins(dp(4), dp(8), dp(4), 0)
        root.addView(typer, typerLp)

        val buttons = LinearLayout(this)
        buttons.orientation = LinearLayout.HORIZONTAL
        fun button(text: String, weight: Float, onTouch: ((Boolean) -> Unit)? = null, onClick: (() -> Unit)? = null): TextView {
            val b = TextView(this)
            b.text = text
            b.gravity = Gravity.CENTER
            b.setTextColor(0xFFB8BDC6.toInt())
            b.textSize = 14f
            b.background = GradientDrawable().apply { setColor(0xFF15171B.toInt()); cornerRadius = dp(14).toFloat(); setStroke(dp(1), 0x24FFFFFF) }
            if (onTouch != null) b.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.alpha = 0.6f; onTouch(true) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.alpha = 1f; onTouch(false) }
                }
                true
            }
            if (onClick != null) b.setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(0, dp(58), weight)
            lp.setMargins(dp(4), dp(10), dp(4), 0)
            buttons.addView(b, lp)
            return b
        }
        button("Левая кнопка", 2f, onTouch = { down -> ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, if (down) 1 else 0) })
        button("Правая кнопка", 2f, onTouch = { down -> ShellClient.pointer(Pointer.BUTTON, BTN_RIGHT, if (down) 1 else 0) })
        button("Клавиатура", 1.6f, onClick = ::toggleKeyboard)
        button("Димер", 1f, onClick = { dim = !dim; applyDim() })
        root.addView(buttons)

        val frame = FrameLayout(this)
        frame.addView(root)
        status = TextView(this).apply {
            setTextColor(0xFF6B7280.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            isClickable = false
        }
        frame.addView(status, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply { leftMargin = dp(40); rightMargin = dp(40); bottomMargin = dp(60) })
        setContentView(frame)
        frame.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        applyDim()
    }

    private fun applyDim() {
        val lp = window.attributes
        lp.screenBrightness = if (dim) 0.03f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun toggleKeyboard() {
        val actuallyVisible = window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
        if (keepKeyboardOpen && !actuallyVisible) {
            setKeyboard(true)
        } else {
            setKeyboard(!keepKeyboardOpen)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (wantKeyboard || keepKeyboardOpen) {
            wantKeyboard = false
            setKeyboard(true)
        }
        val d = desk()
        when {
            d == null -> status?.text = "Подключите монитор чтобы использовать телефон в качестве тачпада."
            !ShellClient.connected -> status?.text = "Оконный помощник не запущен. Запустите его в настройках HyperDesk."
            else -> {
                status?.text = "Тачпад\nТап - клик левой кнопкой мыши\nДвойной тап и удержание - перетащить\nДвижения двумя пальцами - листать\nТап двумя пальцами - клик правой кнопкой мыши"
                ShellClient.request("pointer_start", d.id) { r -> if (r == null) status?.text = "Не удалось создать виртуальную мышь." }
            }
        }
    }

    /** The touch surface. Relative motion with a little acceleration, so slow moves are precise and flicks cover the monitor. */
    private inner class PadView(ctx: Context) : View(ctx) {
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0B0C0E.toInt() }
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var lastX = 0f
        private var lastY = 0f
        private var downTime = 0L
        private var moved = false
        private var fingers = 0
        private var maxFingers = 0
        private var lastTapUp = 0L
        private var dragging = false
        private var scrollX = 0f
        private var scrollY = 0f
        private var remX = 0f
        private var remY = 0f

        override fun onDraw(c: Canvas) {
            val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
            c.drawRoundRect(r, dp(22).toFloat(), dp(22).toFloat(), fill)
            r.inset(dp(1).toFloat(), dp(1).toFloat())
            c.drawRoundRect(r, dp(22).toFloat(), dp(22).toFloat(), outline)
        }

        private fun centroid(e: MotionEvent): Pair<Float, Float> {
            var x = 0f; var y = 0f
            for (i in 0 until e.pointerCount) { x += e.getX(i); y += e.getY(i) }
            return x / e.pointerCount to y / e.pointerCount
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val now = SystemClock.uptimeMillis()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y
                    downTime = now
                    moved = false
                    fingers = 1; maxFingers = 1
                    remX = 0f; remY = 0f
                    if (now - lastTapUp < 280) {
                        dragging = true
                        ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 1)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    fingers = e.pointerCount - if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) 1 else 0
                    maxFingers = maxOf(maxFingers, e.pointerCount)
                    val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
                    var x = 0f; var y = 0f; var n = 0
                    for (i in 0 until e.pointerCount) if (i != skip) { x += e.getX(i); y += e.getY(i); n++ }
                    if (n > 0) { lastX = x / n; lastY = y / n }
                    scrollX = 0f; scrollY = 0f
                }
                MotionEvent.ACTION_MOVE -> {
                    val (x, y) = centroid(e)
                    val dx = x - lastX
                    val dy = y - lastY
                    if (!moved && kotlin.math.hypot(e.x - lastX, e.y - lastY) < slop && e.pointerCount == 1 && kotlin.math.hypot(dx, dy) < slop) return true
                    moved = true
                    lastX = x; lastY = y
                    if (e.pointerCount >= 2) {
                        scrollX += dx; scrollY += dy
                        val step = dp(14).toFloat()
                        val v = (scrollY / step).toInt()
                        val h = (scrollX / step).toInt()
                        if (v != 0 || h != 0) {
                            ShellClient.pointer(Pointer.SCROLL, v, -h)
                            scrollY -= v * step
                            scrollX -= h * step
                        }
                    } else {
                        val speed = kotlin.math.hypot(dx, dy) / resources.displayMetrics.density
                        val gain = (1.3f + speed * 0.09f).coerceAtMost(4.2f)
                        remX += dx * gain
                        remY += dy * gain
                        val ix = remX.toInt()
                        val iy = remY.toInt()
                        if (ix != 0 || iy != 0) {
                            ShellClient.pointer(Pointer.MOVE, ix, iy)
                            remX -= ix
                            remY -= iy
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 0)
                        lastTapUp = 0
                    } else if (!moved && now - downTime < 260 && e.actionMasked == MotionEvent.ACTION_UP) {
                        val button = if (maxFingers >= 2) BTN_RIGHT else BTN_LEFT
                        ShellClient.pointer(Pointer.BUTTON, button, 1)
                        ShellClient.pointer(Pointer.BUTTON, button, 0)
                        lastTapUp = if (maxFingers >= 2) 0 else now
                    }
                    fingers = 0
                }
            }
            return true
        }
    }
}
