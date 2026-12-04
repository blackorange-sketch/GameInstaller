package dev.gameinstaller.inno

import java.io.IOException
import java.io.InputStream

/** Нативний LZMA2 (LZMA SDK) через JNI; якщо бібліотеки немає, використовується Java-варіант. */
object NativeLzma2 {
    val available: Boolean = try { System.loadLibrary("gilzma"); true } catch (_: Throwable) { false }

    @JvmStatic external fun init(prop: Int): Long
    @JvmStatic external fun free(h: Long)
    @JvmStatic external fun decode(h: Long, inb: ByteArray, inOff: Int, inLen: Int, out: ByteArray, outOff: Int, outLen: Int, res: LongArray): Int
}

class NativeLzma2Stream(private val src: InputStream, prop: Int) : InputStream() {
    private var h = NativeLzma2.init(prop)
    private val inBuf = ByteArray(1 shl 18)
    private var inPos = 0
    private var inLen = 0
    private var srcEnded = false
    private var eof = false
    private val res = LongArray(3)

    init { if (h == 0L) throw IOException("LZMA2: не вдалося виділити пам'ять під словник") }

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            if (eof || h == 0L) return -1
            if (inPos >= inLen && !srcEnded) {
                val n = src.read(inBuf, 0, inBuf.size)
                if (n < 0) srcEnded = true else { inLen = n; inPos = 0 }
            }
            val avail = if (inLen > inPos) inLen - inPos else 0
            val r = NativeLzma2.decode(h, inBuf, inPos, avail, b, off, len, res)
            if (r != 0) throw IOException("LZMA2: помилка розпаковки (код $r)")
            val used = res[0].toInt()
            val out = res[1].toInt()
            inPos += used
            if (out > 0) return out
            if (res[2].toInt() == 1) { eof = true; return -1 }       // кінець потоку (маркер)
            if (used == 0 && (srcEnded || avail > 0)) {
                if (srcEnded) { eof = true; return -1 }
                throw IOException("LZMA2: розпакувальник не просувається")
            }
        }
    }

    /** Звільняє словник (не закриває вхідний потік). */
    override fun close() { if (h != 0L) { NativeLzma2.free(h); h = 0L } }
}
