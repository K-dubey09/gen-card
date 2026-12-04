package android.graphics.drawable

// Framework stub (compile-check only, NOT shipped).

open class Drawable {
    open fun setColor(color: Int) {}
    open fun setAlpha(alpha: Int) {}
}

class GradientDrawable : Drawable() {
    override fun setColor(color: Int) {}
    fun setStroke(width: Int, color: Int) {}
    fun setStroke(width: Int, color: Int, dashWidth: Float, dashGap: Float) {}
    var cornerRadius: Float = 0f
    fun setCornerRadii(radii: FloatArray) {}
    fun setShape(shape: Int) {}
    companion object {
        const val RECTANGLE = 0
        const val OVAL = 1
    }
}
