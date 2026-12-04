package android.content.res

// Framework stubs (compile-check only, NOT shipped).
class DisplayMetrics { var density: Float = 2.0f }

class AssetManager

class Resources {
    val displayMetrics: DisplayMetrics = DisplayMetrics()
    fun getString(id: Int): String = ""
    fun getIdentifier(name: String, defType: String, defPackage: String): Int = 0
}
