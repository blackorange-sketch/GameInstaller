package dev.gameinstaller.inno

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Розбір таблиць файлів Inno Setup 5.5.x (unicode). Порт tools/inno_extract.py.
 * Структури за innoextract (Daniel Scharrer, ліцензія zlib/libpng).
 */
class FileEntry(val source: String, val dest: String, val location: Long, val flags: Int)

class DataEntry(
    val slice: Int, val offset: Long, val foffset: Long, val size: Long, val csize: Long,
    val sha1: ByteArray, val flags: Int, val lastSlice: Int = slice,
) {
    val callFilter get() = flags and 0x10 != 0
    val encrypted get() = flags and 0x40 != 0
    val compressed get() = flags and 0x80 != 0
}

/** Unicode-збірки Inno пишуть рядки як UTF-16LE, ANSI-збірки — однобайтово. */
internal fun decodeTitle(b: ByteArray): String {
    if (b.isEmpty()) return ""
    val utf16 = b.size % 2 == 0 && (1 until b.size step 2).count { b[it] == 0.toByte() } >= b.size / 4
    if (utf16) return String(b, Charsets.UTF_16LE)
    return try {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString()
    } catch (_: Exception) { String(b, charset("windows-1251")) }
}

class InnoSetup(
    val slicesPerDisk: Int, val compression: Int,
    val files: List<FileEntry>, val data: List<DataEntry>, val title: String = "", val code: ByteArray = ByteArray(0),
    /** Папки з розділу [Dirs] (порожні теж), відносно {app}. */
    val dirs: List<String> = emptyList(),
) {
    /**
     * Файли, що ставляться в папку гри ({app}) і лежать у самому інсталяторі. Додатково — «патчер GOG» (мовні пакети):
     * у ньому файли лежать у {tmp}, а скрипт копіює їх у гру за таблицею «шлях → ім'я файлу в {tmp}»; цю таблицю читаємо зі скрипту.
     */
    fun appFiles(): List<Pair<String, DataEntry>> {
        val out = ArrayList<Pair<String, DataEntry>>()
        val tmp = HashMap<String, DataEntry>()
        for (f in files) {
            val d = f.dest
            if (f.location >= data.size) continue
            val e = data[f.location.toInt()]
            if (d.startsWith("{app}\\", ignoreCase = true)) out.add(d.substring(6) to e)
            else if (d.startsWith("{tmp}\\", ignoreCase = true)) tmp[d.substring(6).lowercase()] = e
        }
        if (out.isEmpty() && tmp.isNotEmpty()) for ((path, piece) in packTable()) tmp[piece.lowercase()]?.let { out.add(path to it) }
        return out
    }

    /** Патчер/мовний пакет: файли беруться з {tmp} за таблицею і ставляться в уже наявну гру. */
    fun isPack(): Boolean = files.none { it.dest.startsWith("{app}\\", ignoreCase = true) } && packTable().isNotEmpty()

    /** Пари (шлях у грі, ім'я файлу в {tmp}) зі скрипту патчера: «\\content\\content0\\rupc.w3speech», далі «rupc.w3speech.5». */
    fun packTable(): List<Pair<String, String>> {
        if (code.isEmpty()) return emptyList()
        val text = String(code, Charsets.ISO_8859_1)
        val re = Regex("""(\\[\x20-\x7e]*?\.w3speech).{1,40}?([A-Za-z0-9_]+\.w3speech(?:\.\d+)?)(?![\x20-\x7e])""", RegexOption.DOT_MATCHES_ALL)
        return re.findAll(text).map { it.groupValues[1].removePrefix("\\") to it.groupValues[2] }.toList()
    }
}

object InnoFiles {
    private class R(val b: ByteBuffer) {
        fun u8() = b.get().toInt() and 255
        fun u16() = b.short.toInt() and 0xFFFF
        fun u32() = b.int.toLong() and 0xFFFFFFFFL
        fun i32() = b.int
        fun u64() = b.long
        fun skip(n: Int) { b.position(b.position() + n) }
        fun raw(n: Int): ByteArray { require(n >= 0 && n <= b.remaining()) { "довжина поля $n поза межами заголовка" }; return ByteArray(n).also { b.get(it) } }
        fun bytes(): ByteArray = raw(u32().toInt())
        fun str() = String(bytes(), Charsets.UTF_16LE)
        fun flags(bits: Int): Int {
            var n = (bits + 7) / 8
            if (n == 3) n = 4
            var v = 0L
            for (i in 0 until n) v = v or (u8().toLong() shl (8 * i))
            return v.toInt()
        }
    }

    private fun reader(a: ByteArray) = R(ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN))
    private fun winver(r: R) = r.skip(20)  // діапазон версій Windows (min + only-below)

    fun parse(r1: InnoHeader.Result): InnoSetup {
        // число прапорців заголовка залежить від збірки Inno (5.5.x показують однаковий підпис): пробуємо варіанти
        val ver = Regex("""\((\d+)\.(\d+)\.(\d+)""").find(r1.setupId)?.groupValues?.drop(1)?.map { it.toInt() } ?: listOf(5, 5, 0)
        val first = if (ver[0] * 10000 + ver[1] * 100 + ver[2] >= 50507) 41 else 49
        var err: Throwable? = null
        for (bits in listOf(first, 41, 49, 33).distinct()) {
            try { return parseOnce(r1, bits) } catch (e: Throwable) { err = e }
        }
        throw err ?: IllegalStateException("заголовок Inno не розібрано")
    }

    private fun parseOnce(r1: InnoHeader.Result, flagBits: Int): InnoSetup {
        val r = reader(r1.header)
        // версія Inno з підпису («Inno Setup Setup Data (5.5.7) (u)»): 5.5.6+ має ще один рядок, 5.5.7+ — без image_back_color
        val ver = Regex("""\((\d+)\.(\d+)\.(\d+)""").find(r1.setupId)?.groupValues?.drop(1)?.map { it.toInt() } ?: listOf(5, 5, 0)
        val v = ver[0] * 10000 + ver[1] * 100 + ver[2]
        val newer = v >= 50507
        var title = ""
        var code = ByteArray(0)
        val nStr = if (v >= 50506) 32 else 31
        repeat(nStr) { k -> val b = r.bytes(); if (k == 0) title = decodeTitle(b); if (k == nStr - 1) code = b }  // рядки заголовка; останній — скомпільований скрипт
        val cnt = IntArray(6) { r.u32().toInt() }                  // language, message, permission, type, component, task
        val dirs = r.u32().toInt(); val nFiles = r.u32().toInt(); val nData = r.u32().toInt()
        repeat(7) { r.u32() }                                      // icon, ini, registry, delete, uninstall_delete, run, uninstall_run
        winver(r)
        r.u32(); r.u32(); if (!newer) r.u32()                      // кольори (image_back_color до 5.5.7)
        r.skip(20 + 8 + 8)                                         // хеш і сіль пароля, extra disk space
        val spd = r.u32().toInt()
        r.skip(1 + 1 + 1 + 2 + if (newer) 1 else 0)
        val compression = r.u8()
        r.skip(2 + 2 + 8)
        r.flags(flagBits)

        repeat(cnt[0]) { repeat(10) { r.bytes() }; r.u32(); r.skip(16); r.skip(1) }
        repeat(cnt[1]) { r.bytes(); r.bytes(); r.i32() }
        repeat(cnt[2]) { r.bytes() }
        repeat(cnt[3]) { repeat(4) { r.bytes() }; winver(r); r.skip(2); r.u64() }
        repeat(cnt[4]) { repeat(5) { r.bytes() }; r.u64(); r.i32(); r.skip(1); winver(r); r.skip(1); r.u64() }
        repeat(cnt[5]) { repeat(6) { r.bytes() }; r.i32(); r.skip(1); winver(r); r.skip(1) }
        val dirNames = ArrayList<String>()
        repeat(dirs) {
            val n = r.str()                      // DirName, напр. «{app}\saves»
            repeat(6) { r.bytes() }; r.u32(); winver(r); r.skip(2); r.skip(1)
            val m = Regex("""^\{app\}[\\/]+(.+)$""", RegexOption.IGNORE_CASE).find(n.trim())
            if (m != null && '{' !in m.groupValues[1]) dirNames.add(m.groupValues[1].replace('\\', '/').trimEnd('/'))
        }

        val files = ArrayList<FileEntry>(nFiles)
        repeat(nFiles) {
            val source = r.str()
            val dest = r.str()
            r.bytes(); r.bytes()               // install_font_name, strong_assembly_name
            repeat(6) { r.bytes() }            // умови (components, tasks, languages, check, after/before install)
            winver(r)
            val loc = r.u32()
            r.u32(); r.u64(); r.skip(2)        // attributes, external_size, permission
            val fl = r.flags(32); r.u8()       // прапорці та тип
            files.add(FileEntry(source, dest, loc, fl))
        }
        require(files.all { it.location == 0xFFFFFFFFL || it.location < nData }) { "невірна розкладка заголовка (прапорців: $flagBits)" }

        val d = reader(r1.data)
        val data = ArrayList<DataEntry>(nData)
        repeat(nData) {
            val first = d.u32().toInt(); val last = d.u32().toInt()
            val offset = d.u32()
            val foffset = d.u64(); val size = d.u64(); val csize = d.u64()
            val sha1 = d.raw(20)
            d.skip(8 + 8)                      // timestamp, версія файлу
            data.add(DataEntry(first, offset, foffset, size, csize, sha1, d.flags(9), last))
        }
        return InnoSetup(spd, compression, files, data, title, code, dirNames)
    }
}
