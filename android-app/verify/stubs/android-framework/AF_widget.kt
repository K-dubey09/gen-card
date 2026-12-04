package android.widget

import android.content.Context
import android.view.View
import android.view.ViewGroup

// Framework stubs (compile-check only, NOT shipped).
interface SpinnerAdapter

class AdapterView<T> private constructor() {
    interface OnItemSelectedListener {
        fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long)
        fun onNothingSelected(parent: AdapterView<*>?)
    }
}

open class TextView(context: Context) : View(context) {
    var text: CharSequence = ""
    var textSize: Float = 14f
    var typeface: android.graphics.Typeface = android.graphics.Typeface.DEFAULT
    var gravity: Int = 0
    val paint: android.graphics.Paint get() = android.graphics.Paint()

    // String overload only — avoids the JVM signature clash with the
    // property's synthetic setText(CharSequence) while keeping
    // `etContent.setText("...")` resolvable from Kotlin sources.
    fun setText(t: String) { text = t }

    fun setTextColor(color: Int) {}
    fun setTypeface(tf: android.graphics.Typeface, style: Int) {}
    fun append(t: CharSequence) {}
    fun setTextIsSelectable(selectable: Boolean) {}
}

open class Button(context: Context) : TextView(context)

open class EditText(context: Context) : TextView(context) {
    fun setHint(hint: CharSequence) {}
}

open class CheckBox(context: Context) : TextView(context) {
    var isChecked: Boolean = false
}

open class RadioButton(context: Context) : TextView(context) {
    var isChecked: Boolean = false
}

class RadioGroup(context: Context) : LinearLayout(context) {
    fun check(id: Int) {}
}

open class ProgressBar(context: Context, attrs: android.util.AttributeSet? = null, style: Int = 0) : View(context) {
    var max: Int = 100
    var progress: Int = 0
    var isIndeterminate: Boolean = false
}

open class ScrollView(context: Context) : ViewGroup(context) {
    fun fullScroll(direction: Int): Boolean = true
    companion object { const val FOCUS_DOWN = 130 }
}

open class Spinner(context: Context, mode: Int = 0) : View(context) {
    var adapter: SpinnerAdapter? = null
    var selectedItem: Any? = null
    var selectedItemPosition: Int = 0
    fun setSelection(position: Int) {}
    var onItemSelectedListener: AdapterView.OnItemSelectedListener? = null
}

class ArrayAdapter<T>(
    context: Context,
    resource: Int,
    items: List<T>
) : SpinnerAdapter {
    constructor(context: Context, resource: Int, items: Array<T>) : this(context, resource, items.toList())

    val values: List<T> = items
}

open class LinearLayout(context: Context) : ViewGroup(context) {
    var orientation: Int = HORIZONTAL
    var gravity: Int = 0

    fun setWeightSum(sum: Float) {}

    companion object {
        const val HORIZONTAL = 0
        const val VERTICAL = 1
    }

    class LayoutParams(width: Int, height: Int) : ViewGroup.LayoutParams(width, height) {
        var weight: Float = 0f
        var gravity: Int = 0
        constructor(width: Int, height: Int, weight: Float) : this(width, height) { this.weight = weight }
        override fun setMargins(l: Int, t: Int, r: Int, b: Int) {}

        companion object {
            const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
            const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT
        }
    }
}

open class ImageView(context: Context) : View(context) {
    var adjustViewBounds: Boolean = false
    fun setImageBitmap(bmp: android.graphics.Bitmap?) {}
}

object Toast {
    const val LENGTH_SHORT = 0
    const val LENGTH_LONG = 1
    fun makeText(ctx: Context, msg: CharSequence, duration: Int): ToastShape = ToastShape()
    class ToastShape { fun show() {} }
}
