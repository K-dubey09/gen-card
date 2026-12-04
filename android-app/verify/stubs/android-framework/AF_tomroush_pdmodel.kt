package com.tom_roush.pdfbox.pdmodel

import java.io.InputStream

// Framework stub (compile-check only, NOT shipped).
class PDDocument private constructor() : AutoCloseable {
    val numberOfPages: Int get() = 1

    override fun close() {}

    companion object {
        fun load(stream: InputStream): PDDocument = PDDocument()
        fun load(file: java.io.File): PDDocument = PDDocument()
    }
}
