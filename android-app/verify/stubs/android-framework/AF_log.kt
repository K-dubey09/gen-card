package android.util

// Framework stub (compile-check only, NOT shipped).
object Log {
    fun v(tag: String, msg: String): Int = 0
    fun d(tag: String, msg: String): Int = 0
    fun i(tag: String, msg: String): Int = 0
    fun w(tag: String, msg: String): Int = 0
    fun w(tag: String, msg: String, tr: Throwable): Int = 0
    fun e(tag: String, msg: String): Int = 0
    fun e(tag: String, msg: String, tr: Throwable): Int = 0
}

class Size(val width: Int, val height: Int)

class AttributeSet private constructor() {
    companion object { val EMPTY = AttributeSet() }
}
