package android.view

import android.content.Context

// Framework stubs (compile-check only, NOT shipped).
fun interface OnClickListener { fun onClick(v: View) }

open class View(val context: Context) {
    var visibility: Int = VISIBLE
    var isEnabled: Boolean = true
    open var layoutParams: ViewGroup.LayoutParams? = null
    open val parent: View? get() = null
    var minimumWidth: Int = 0

    val measuredHeight: Int get() = 100
    val measuredWidth: Int get() = 100

    open fun measure(widthSpec: Int, heightSpec: Int) {}
    open fun layout(l: Int, t: Int, r: Int, b: Int) {}
    open fun draw(canvas: android.graphics.Canvas) {}
    fun setOnClickListener(l: OnClickListener?) {}
    var background: android.graphics.drawable.Drawable? = null
    fun postDelayed(action: Runnable, delayMs: Long): Boolean = true
    fun post(action: Runnable): Boolean = true
    fun invalidate() {}
    fun requestLayout() {}
    fun setBackgroundColor(color: Int) {}
    fun setBackgroundResource(resId: Int) {}
    fun setPadding(l: Int, t: Int, r: Int, b: Int) {}

    object MeasureSpec {
        const val EXACTLY = 1073741824
        const val AT_MOST = -2147483648
        const val UNSPECIFIED = 0
        fun makeMeasureSpec(size: Int, mode: Int): Int = size or mode
        fun getSize(spec: Int): Int = spec and 0xFFFF
        fun getMode(spec: Int): Int = spec and 0xC0000000.toInt()
    }

    companion object {
        const val VISIBLE = 0
        const val INVISIBLE = 4
        const val GONE = 8
        const val FOCUS_DOWN = 130
    }
}

object Gravity {
    const val CENTER = 17
    const val CENTER_VERTICAL = 16
    const val CENTER_HORIZONTAL = 1
    const val START = 0x00800003
    const val END = 0x00800005
}

open class ViewGroup(context: Context) : View(context) {
    open fun addView(child: View) {}
    open fun addView(child: View, index: Int) {}
    open fun removeView(child: View) {}
    open fun removeAllViews() {}
    open fun getChildAt(index: Int): View? = null
    open fun indexOfChild(child: View): Int = -1
    open val childCount: Int get() = 0

    open class LayoutParams(width: Int, height: Int) {
        var width: Int = width
        var height: Int = height

        open fun setMargins(l: Int, t: Int, r: Int, b: Int) {}

        companion object {
            const val MATCH_PARENT = -1
            const val WRAP_CONTENT = -2
            const val FILL_PARENT = -1
        }
    }
}
