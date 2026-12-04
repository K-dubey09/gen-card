package android.net

// Framework stub (compile-check only, NOT shipped).
open class Uri private constructor(private val v: String) {
    val lastPathSegment: String? get() = v.substringAfterLast('/').ifEmpty { null }

    override fun toString(): String = v
    override fun equals(other: Any?): Boolean = other is Uri && other.v == v
    override fun hashCode(): Int = v.hashCode()

    companion object {
        fun parse(s: String): Uri = Uri(s)
        fun fromFile(f: java.io.File): Uri = Uri("file://${f.absolutePath}")
    }
}
