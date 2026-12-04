package android.graphics

// Framework stubs (compile-check only, NOT shipped).
enum class BitmapConfig { ARGB_8888, RGB_565, HARDWARE, ALPHA_8 }

class Bitmap internal constructor(
    val width: Int,
    val height: Int,
    val config: Config? = Config.ARGB_8888
) {
    enum class Config { ARGB_8888, RGB_565, HARDWARE, ALPHA_8 }
    enum class CompressFormat { PNG, JPEG, WEBP }

    val isRecycled: Boolean get() = false

    fun getPixel(x: Int, y: Int): Int = 0xFFFFFFFF.toInt()
    fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {}
    fun compress(format: CompressFormat, quality: Int, stream: java.io.OutputStream): Boolean = true
    fun recycle() {}
    fun copy(config: Config, mutable: Boolean): Bitmap? = Bitmap(width, height, config)
    fun sameAs(other: Bitmap): Boolean = false

    companion object {
        fun createBitmap(width: Int, height: Int, config: Config = Config.ARGB_8888): Bitmap =
            Bitmap(width, height, config)

        fun createBitmap(source: Bitmap, x: Int, y: Int, w: Int, h: Int): Bitmap =
            Bitmap(w, h, source.config ?: Config.ARGB_8888)

        fun createBitmap(
            source: Bitmap, x: Int, y: Int, w: Int, h: Int,
            matrix: Matrix?, filter: Boolean
        ): Bitmap = Bitmap(w, h, source.config ?: Config.ARGB_8888)

        fun createScaledBitmap(src: Bitmap, w: Int, h: Int, filter: Boolean): Bitmap =
            Bitmap(w, h, src.config ?: Config.ARGB_8888)
    }
}

class BitmapFactory {
    class Options {
        var inJustDecodeBounds: Boolean = false
        var inSampleSize: Int = 1
        var inPreferredConfig: Bitmap.Config = Bitmap.Config.ARGB_8888
        var outWidth: Int = 0
        var outHeight: Int = 0
    }

    companion object {
        fun decodeStream(stream: java.io.InputStream?, outPadding: Rect?, opts: Options? = null): Bitmap? =
            if (opts != null && opts.inJustDecodeBounds) { opts.outWidth = 100; opts.outHeight = 100; null }
            else Bitmap(100, 100)

        fun decodeFile(path: String, opts: Options? = null): Bitmap? = Bitmap(100, 100)

        fun decodeByteArray(data: ByteArray, offset: Int, length: Int, opts: Options? = null): Bitmap? =
            Bitmap(100, 100)
    }
}

class Canvas(val bitmap: Bitmap? = null) {
    fun drawColor(color: Int) {}
    fun drawBitmap(bmp: Bitmap, left: Float, top: Float, paint: Paint?) {}
    fun drawBitmap(bmp: Bitmap, matrix: Matrix?, paint: Paint?) {}
    fun drawBitmap(bmp: Bitmap, src: Rect?, dst: RectF?, paint: Paint?) {}
    fun drawRect(r: RectF, paint: Paint) {}
    fun drawRect(l: Float, t: Float, r: Float, b: Float, paint: Paint) {}
    fun drawRoundRect(r: RectF, rx: Float, ry: Float, paint: Paint) {}
    fun drawText(text: String, x: Float, y: Float, paint: Paint) {}
    fun save() {}
    fun restore() {}
    fun rotate(deg: Float, px: Float, py: Float) {}
    fun translate(dx: Float, dy: Float) {}
}

object Color {
    const val WHITE: Int = 0xFFFFFFFF.toInt()
    const val BLACK: Int = 0xFF000000.toInt()
    const val RED: Int = 0xFFFF0000.toInt()
    const val GREEN: Int = 0xFF00FF00.toInt()
    const val BLUE: Int = 0xFF0000FF.toInt()
    const val TRANSPARENT: Int = 0
    fun parseColor(s: String): Int = WHITE
    fun red(c: Int): Int = (c shr 16) and 0xFF
    fun green(c: Int): Int = (c shr 8) and 0xFF
    fun blue(c: Int): Int = c and 0xFF
    fun alpha(c: Int): Int = (c shr 24) and 0xFF
}

class Matrix {
    fun postScale(sx: Float, sy: Float): Boolean = true
    fun postScale(sx: Float, sy: Float, px: Float, py: Float): Boolean = true
    fun postTranslate(dx: Float, dy: Float): Boolean = true
    fun postRotate(deg: Float): Boolean = true
    fun postRotate(deg: Float, px: Float, py: Float): Boolean = true
    fun preScale(sx: Float, sy: Float): Boolean = true
    fun setScale(sx: Float, sy: Float) {}
    fun setScale(sx: Float, sy: Float, px: Float, py: Float) {}
    fun setTranslate(dx: Float, dy: Float) {}
    fun setConcat(a: Matrix, b: Matrix): Boolean = true
    fun reset() {}
    fun mapRect(r: RectF): Boolean = true
}

open class Paint {
    companion object {
        const val ANTI_ALIAS_FLAG = 1
        const val FILTER_BITMAP_FLAG = 2
        const val DITHER_FLAG = 4
        const val NORMAL = 0
        const val BOLD = 1
        const val ITALIC = 2
    }

    var color: Int = Color.BLACK
    var textSize: Float = 16f
    var strokeWidth: Float = 1f
    var isAntiAlias: Boolean = false
    var isFakeBoldText: Boolean = false
    var textAlign: Align = Align.LEFT
    var style: Style = Style.FILL
    var shader: Shader? = null
    var alpha: Int = 255

    constructor()
    constructor(flags: Int)

    enum class Align { LEFT, CENTER, RIGHT }
    enum class Style { FILL, STROKE, FILL_AND_STROKE }

    fun setTypeface(tf: Typeface?): Paint = this
    fun measureText(text: String): Float = text.length * 10f
    fun setShader(shader: Shader?): Shader? = shader
}

class TextPaint : Paint {
    constructor() : super()
    constructor(flags: Int) : super(flags)
}

class Typeface private constructor() {
    companion object {
        const val NORMAL = 0
        const val BOLD = 1
        const val ITALIC = 2
        val DEFAULT: Typeface = Typeface()
        val DEFAULT_BOLD: Typeface = Typeface()
        val MONOSPACE: Typeface = Typeface()
        val SANS_SERIF: Typeface = Typeface()
        val SERIF: Typeface = Typeface()
        fun create(family: Typeface?, style: Int): Typeface = Typeface()
        fun createFromAsset(am: android.content.res.AssetManager, path: String): Typeface = Typeface()
    }
}

open class Shader {
    enum class TileMode { CLAMP, REPEAT, MIRROR }
}

class LinearGradient(
    x0: Float, y0: Float, x1: Float, y1: Float,
    color0: Int, color1: Int, tile: Shader.TileMode
) : Shader()

class RadialGradient(
    x: Float, y: Float, radius: Float,
    color0: Int, color1: Int, tile: Shader.TileMode
) : Shader()

class Rect(var left: Int = 0, var top: Int = 0, var right: Int = 0, var bottom: Int = 0) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun set(l: Int, t: Int, r: Int, b: Int) { left = l; top = t; right = r; bottom = b }
}

class RectF(
    var left: Float = 0f, var top: Float = 0f,
    var right: Float = 0f, var bottom: Float = 0f
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun set(l: Float, t: Float, r: Float, b: Float) { left = l; top = t; right = r; bottom = b }
}

object ImageDecoder {
    class Source internal constructor()
    class ImageInfo { val size: android.util.Size = android.util.Size(100, 100) }
    fun interface OnHeaderDecodedListener {
        fun onHeaderDecoded(decoder: Decoder, info: ImageInfo, source: Source)
    }
    class Decoder {
        fun setMutableRequired(mutable: Boolean) {}
        fun setTargetSampleSize(sampleSize: Int) {}
        fun setTargetSize(w: Int, h: Int) {}
    }

    fun createSource(res: android.content.ContentResolver, uri: android.net.Uri): Source = Source()
    fun decodeBitmap(src: Source, listener: OnHeaderDecodedListener? = null): Bitmap = Bitmap(100, 100)
}
