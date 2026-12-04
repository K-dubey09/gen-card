package com.googlecode.tesseract.android

import android.graphics.Bitmap
import android.graphics.Rect

// ── Minimal Tesseract4Android stubs (compile-check only, NOT shipped) ────
// Mirrors the tess-two-compatible API documented by Adaptech Tesseract4Android.

class TessBaseAPI {
    object PageIteratorLevel {
        const val RIL_BLOCK = 0
        const val RIL_PARA = 1
        const val RIL_TEXTLINE = 2
        const val RIL_WORD = 3
        const val RIL_SYMBOL = 4
    }

    fun init(dataPath: String, language: String): Boolean = true
    fun setImage(image: Bitmap) {}
    fun getUTF8Text(): String? = ""
    fun getResultIterator(): ResultIterator? = null
    fun recycle() {}
}

class ResultIterator {
    fun begin() {}
    fun next(level: Int): Boolean = false
    fun getUTF8Text(level: Int): String? = ""
    fun confidence(level: Int): Float = 0f
    fun getBoundingRect(level: Int): android.graphics.Rect = android.graphics.Rect()
    fun delete() {}
}
