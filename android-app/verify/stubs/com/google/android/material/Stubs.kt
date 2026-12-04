package com.google.android.material.bottomnavigation

import android.content.Context
import android.view.View

// ── Minimal Material stubs (compile-check only, NOT shipped) ─────────────

class MenuItem {
    val itemId: Int = 0
}

object LabelVisibilityMode {
    const val LABEL_VISIBILITY_LABELED: Int = 1
}

class BottomNavigationView(context: Context) : View(context) {
    fun inflateMenu(resId: Int) {}
    var labelVisibilityMode: Int = 0
    fun setOnItemSelectedListener(listener: (MenuItem) -> Boolean) {}
}
