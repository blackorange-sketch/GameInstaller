package dev.gameinstaller.inno

import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMAInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.InflaterInputStream

/** Розпаковує файли {app}, що лежать у самому контейнері Inno (Setup-1a.bin тощо). */
object InnoExtractor {

    fun sliceName(base: String, slice: Int, spd: Int): String =
        if (spd <= 1) "$base-${slice + 1}.bin"
        else "$base-${slice / spd + 1}${('a' + slice % spd)}.bin"

    private fun findIgnoreCase(dir: File, name: String): File? =
        dir.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }

    private class Limited(inp: InputStream, private var left: Long) : FilterInputStream(inp) {
        override fun read(): Int {
            if (left <= 0) return -1
            val b = super.read(); if (b >= 0) left--; return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

    /** Чанк може тягнутися через кілька файлів-слайсів: після кінця файлу читаємо наступний слайс (дані в ньому з зсуву 12). */
    private class SliceChain(private val firstSlice: Int, private val lastSlice: Int, offset: Long, private val open: (Int) -> File?) : InputStream() {
        private var idx = firstSlice
        private var raf: RandomAccessFile? = null
        private var s: InputStream? = null
        init { openAt(firstSlice, offset) }
        private fun openAt(i: Int, off: Long) {
            close1()
            val f = open(i) ?: throw IOException("Немає файлу слайсу №${i + 1}")
            val r = RandomAccessFile(f, "r"); r.seek(off)
            raf = r; s = java.io.BufferedInputStream(java.nio.channels.Channels.newInputStream(r.channel), 1 shl 18)
        }
        private fun close1() { try { raf?.close() } catch (_: Throwable) { }; raf = null; s = null }
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (true) {
                val n = s?.read(b, off, len) ?: -1
                if (n >= 0) return n
                if (idx >= lastSlice) return -1
                idx++; openAt(idx, 12L)
            }
        }
        override fun close() { close1() }
    }

    private fun chunkStream(src: InputStream, compression: Int, e: DataEntry): InputStream {
        val magic = ByteArray(4); readFully(src, magic)
        require(magic.contentEquals(byteArrayOf('z'.code.toByte(), 'l'.code.toByte(), 'b'.code.toByte(), 0x1a))) { "Пошкоджений чанк" }
        val raw: InputStream = Limited(src, e.csize)
        if (!e.compressed) return raw
        return when (compression) {
            1 -> InflaterInputStream(raw)
            3 -> {                       // LZMA1: props(1) + dict(4)
                val h = ByteArray(5); readFully(raw, h)
                val dict = ByteBuffer.wrap(h, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
                LZMAInputStream(raw, -1L, h[0], dict)
            }
            4 -> {                       // LZMA2: 1 байт розміру словника
                val b = raw.read()
                if (NativeLzma2.available) return NativeLzma2Stream(raw, b)
                val maxDict = Int.MAX_VALUE and 15.inv()
                val dict = if (b == 40) maxDict else ((2L or (b and 1).toLong()) shl (b / 2 + 11)).coerceAtMost(maxDict.toLong()).toInt()
                LZMA2InputStream(raw, dict)
            }
            else -> throw IOException("Метод стиснення $compression (bzip2/інші) не підтримується")
        }
    }

    private fun readFully(i: InputStream, b: ByteArray) {
        var p = 0
        while (p < b.size) { val n = i.read(b, p, b.size - p); if (n < 0) throw IOException("Несподіваний кінець даних"); p += n }
    }

    private fun skipFully(i: InputStream, n0: Long) {
        var n = n0
        val buf = ByteArray(1 shl 16)
        while (n > 0) { val r = i.read(buf, 0, minOf(n, buf.size.toLong()).toInt()); if (r < 0) throw IOException("Несподіваний кінець даних"); n -= r }
    }

    /** Прямий фільтр CALL/JMP (Inno ≥ 5.3.9): повертає розфільтровані байти блоку 64 КБ. */
    private class Exe5309(private val src: InputStream) {
        private var base = 0L
        fun next(out: ByteArray): Int {
            val len = fill(out)
            if (len <= 0) return len
            var i = 0
            while (i < len) {
                val b = out[i].toInt() and 255; i++
                if (b != 0xE8 && b != 0xE9) continue
                val idx = i - 1
                if (idx > 0xFFFB) continue            // інструкція перетинає межу блоку
                if (i + 4 > len) break                // хвіст файлу: залишається як є
                val offset = base + i + 4
                if ((out[i + 3].toInt() and 255).let { it == 0 || it == 0xFF }) {
                    val addr = (offset and 0xFFFFFF).toInt()
                    var rel = (out[i].toInt() and 255) or ((out[i + 1].toInt() and 255) shl 8) or ((out[i + 2].toInt() and 255) shl 16)
                    rel = (rel - addr)
                    out[i] = rel.toByte(); out[i + 1] = (rel shr 8).toByte(); out[i + 2] = (rel shr 16).toByte()
                    if (rel and 0x800000 != 0) out[i + 3] = (out[i + 3].toInt().inv()).toByte()
                }
                i += 4
            }
            base += len
            return len
        }
        private fun fill(b: ByteArray): Int {
            var p = 0
            while (p < b.size) { val n = src.read(b, p, b.size - p); if (n < 0) break; p += n }
            return if (p == 0) -1 else p
        }
    }

    /**
     * @param base ім'я без розширення (з Setup.exe → «Setup»), для пошуку слайсів Setup-1a.bin тощо
     * @return кількість розпакованих файлів
     */
    fun extractApp(
        openSlice: (String) -> File?, base: String, setup: InnoSetup, destDir: File,
        log: (String) -> Unit, cancelled: () -> Boolean,
        accept: (String) -> Boolean = { true }, onBytes: (Long) -> Unit = {},
    ): Int {
        val items = setup.appFiles().filter { accept(it.first) }
        if (items.isEmpty()) return 0
        // групуємо за чанками (слайс + зсув), щоб розпаковувати кожен чанк один раз
        val byChunk = items.groupBy { it.second.slice to it.second.offset }.entries.toList()
        val count = java.util.concurrent.atomic.AtomicInteger()
        val lock = Any()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)

        fun doChunk(key: Pair<Int, Long>, list: List<Pair<String, DataEntry>>) {
            if (cancelled() || failure.get() != null) return
            val sliceFile = sliceName(base, key.first, setup.slicesPerDisk)
            // GOG та інші: файли слайсів називаються base-1.bin, base-2.bin… попри slices_per_disk > 1
            fun sliceAt(i: Int): File? = synchronized(lock) { openSlice(sliceName(base, i, setup.slicesPerDisk)) ?: openSlice("$base-${i + 1}.bin") }
            if (sliceAt(key.first) == null) throw IOException("Немає файлу $sliceFile (або $base-${key.first + 1}.bin)")
            val first = list.first().second
            require(!first.encrypted) { "Зашифровані дані Inno не підтримуються" }
            var streamRef: InputStream? = null
            var chain: InputStream? = null
            try {
            run {
                val c = SliceChain(key.first, maxOf(first.lastSlice, key.first), first.offset) { sliceAt(it) }
                chain = c
                val stream = chunkStream(c, setup.compression, first)
                streamRef = stream
                var pos = 0L
                val sorted = list.sortedBy { it.second.foffset }
                val written = HashMap<Long, File>()      // кілька записів можуть вказувати на одні дані
                for ((rel, e) in sorted) {
                    if (cancelled() || failure.get() != null) return
                    val out = File(destDir, rel.replace('\\', '/'))
                    require(out.canonicalPath.startsWith(destDir.canonicalPath)) { "Небезпечний шлях: $rel" }
                    out.parentFile?.mkdirs()
                    val prev = written[e.foffset]
                    if (prev != null) { prev.copyTo(out, overwrite = true); count.incrementAndGet(); continue }
                    if (e.foffset > pos) { skipFully(stream, e.foffset - pos); pos = e.foffset }
                    require(e.foffset == pos) { "Порядок файлів у чанку порушено" }
                    if (out.isFile && out.length() == e.size) {
                        // уже розпаковано раніше (відновлення після збою): дані пропускаємо без запису
                        skipFully(stream, e.size); pos += e.size; onBytes(e.size); written[e.foffset] = out; count.incrementAndGet(); continue
                    }
                    val sha = MessageDigest.getInstance("SHA-1")
                    val part = File(out.path + ".part")
                    part.outputStream().buffered(1 shl 16).use { os ->
                        if (e.callFilter) {
                            val f = Exe5309(Limited(stream, e.size))
                            val buf = ByteArray(0x10000)
                            while (true) { val n = f.next(buf); if (n < 0) break; os.write(buf, 0, n); sha.update(buf, 0, n) }
                        } else {
                            val buf = ByteArray(1 shl 16)
                            var left = e.size
                            while (left > 0) {
                                val n = stream.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                                if (n < 0) throw IOException("Несподіваний кінець даних у $rel")
                                os.write(buf, 0, n); sha.update(buf, 0, n); left -= n
                            }
                        }
                    }
                    pos += e.size
                    onBytes(e.size)
                    require(sha.digest().contentEquals(e.sha1)) { part.delete(); "Не збігається SHA-1: $rel" }
                    if (out.exists()) out.delete()
                    require(part.renameTo(out)) { "Не вдалося перейменувати ${part.name}" }
                    written[e.foffset] = out
                    count.incrementAndGet()
                    log(rel)
                }
            }
            } finally { try { streamRef?.close() } catch (_: Throwable) { }; try { chain?.close() } catch (_: Throwable) { } }   // звільняє нативний словник
        }

        // чанки незалежні: розпаковуємо паралельно; кількість потоків обмежує пам'ять (кожному потрібен словник LZMA)
        val dict = dictBytes(setup.compression, openSlice, base, setup, items.first().second)
        val byMem = (Runtime.getRuntime().maxMemory() * 6 / 10 / maxOf(dict, 16L shl 20)).toInt()
        val workers = minOf(Runtime.getRuntime().availableProcessors(), 6, maxOf(1, byMem), byChunk.size)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(workers)
        try {
            val futs = byChunk.map { (k, l) ->
                pool.submit(Runnable { try { doChunk(k, l) } catch (t: Throwable) { failure.compareAndSet(null, t) } })
            }
            futs.forEach { it.get() }
        } finally { pool.shutdownNow() }
        failure.get()?.let { throw it }
        return count.get()
    }

    /** Розмір словника LZMA першого чанка (щоб порахувати, скільки потоків витримає пам'ять). */
    private fun dictBytes(compression: Int, openSlice: (String) -> File?, base: String, setup: InnoSetup, e: DataEntry): Long = try {
        if (compression != 3 && compression != 4) 0L else {
            val f = openSlice(sliceName(base, e.slice, setup.slicesPerDisk)) ?: openSlice("$base-${e.slice + 1}.bin")
            RandomAccessFile(f!!, "r").use { raf ->
                raf.seek(e.offset + 4)
                if (compression == 4) { val b = raf.read(); ((2L or (b and 1).toLong()) shl (b / 2 + 11)) }
                else { val h = ByteArray(5); raf.readFully(h); (ByteBuffer.wrap(h, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL) }
            }
        }
    } catch (_: Throwable) { 64L shl 20 }
}
