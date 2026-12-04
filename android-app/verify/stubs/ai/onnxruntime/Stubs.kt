package ai.onnxruntime

import java.nio.FloatBuffer
import java.nio.LongBuffer

// ── Minimal ONNX Runtime stubs (compile-check only, NOT shipped) ─────────

class OrtEnvironment private constructor() {
    companion object {
        fun getEnvironment(): OrtEnvironment = OrtEnvironment()
    }
    fun createSession(path: String, options: OrtSession.SessionOptions): OrtSession = OrtSession()
}

class OrtSession {
    val inputNames: Set<String> = emptySet()
    fun run(inputs: Map<String, OnnxTensor>): Result = Result()
    fun close() {}

    class SessionOptions {
        fun setIntraOpNumThreads(n: Int): SessionOptions = this
    }

    class Result : Iterable<Map.Entry<String, OnnxTensor>> {
        operator fun get(index: Int): OnnxTensor = OnnxTensor()
        operator fun get(name: String): OnnxTensor = OnnxTensor()
        override fun iterator(): Iterator<Map.Entry<String, OnnxTensor>> =
            emptyList<Map.Entry<String, OnnxTensor>>().iterator()
        fun close() {}
    }
}

class OnnxTensor {
    val info: ShapeInfo = ShapeInfo()
    val floatBuffer: FloatBuffer = FloatBuffer.allocate(0)

    class ShapeInfo(val shape: LongArray = longArrayOf())

    companion object {
        fun createTensor(env: OrtEnvironment, data: FloatBuffer, shape: LongArray): OnnxTensor = OnnxTensor()
        fun createTensor(env: OrtEnvironment, data: LongBuffer, shape: LongArray): OnnxTensor = OnnxTensor()
    }

    fun close() {}
}
