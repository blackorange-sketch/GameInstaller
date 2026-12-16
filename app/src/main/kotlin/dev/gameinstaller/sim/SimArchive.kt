package dev.gameinstaller.sim

import dev.gameinstaller.install.SourceFs
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Кілька файлів-томів (Setup.exe, pack2.pak, …), що читаються як один віртуальний файл. */
class SimVolumes(val files: List<File>) {
    val sizes = files.map { it.length() }
    val total = sizes.sum()

    fun read(off: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        var done = 0
        var a = off
        var base = 0L
        for (i in files.indices) {
            val end = base + sizes[i]
            if (done < len && a >= base && a < end) {
                RandomAccessFile(files[i], "r").use { raf ->
                    while (done < len && a < end) {
                        raf.seek(a - base)
                        val n = raf.read(out, done, minOf((len - done).toLong(), end - a).toInt())
                        if (n <= 0) break
                        done += n; a += n
                    }
                }
            }
            base = end
        }
        require(done == len) { "читання поза межами томів ($off+$len з ${total})" }
        return out
    }
}

/**
 * Інсталятор Smart Install Maker. У кінці останнього тому лежить трейлер з 0x24 байтів (чотири зсуви u64, прапорець, лічильники, байт 0xF1),
 * далі рядки/таблиці, «runtime» і вміст. Вміст — один CAB без сигнатури «MSCF» (або «сирі» файли для старих збірок).
 */
class SimArchive(
    val volumes: List<File>,
    val total: Long,
    val contentOffset: Long,
    val contentLen: Long,
    val rawMode: Boolean,
    /** Вміст ріжеться на незалежні CAB-шматки по [chunk] байтів ([chunks] повних + останній неповний [rest]); 0 — один CAB. */
    val chunk: Long = 0, val chunks: Int = 0, val rest: Long = 0,
    /** Відносні шляхи файлів за індексом (порожній = пропустити). */
    val paths: List<String>,
    val title: String = "",
    /** Папки, які інсталятор створює без файлів (за таблицями install/uninstall). */
    val dirs: List<String> = emptyList(),
)

object Sim {
    private const val SIG = 0xF1
    private val NAME = "Smart Install Maker v.".toByteArray(Charsets.ISO_8859_1)
    private val MASKS = mapOf(
        "01" to "ProgramFiles", "02" to "WindowsDir", "03" to "SystemDir", "04" to "InstallPath", "05" to "TempDir", "06" to "Desktop",
        "07" to "QuickLaunch", "08" to "ProgramsDir", "09" to "StartMenu", "10" to "MyDocuments", "11" to "Favorites", "12" to "SendTo",
        "13" to "UserProfile", "14" to "StartUp", "15" to "FontsDir", "16" to "CommonFiles", "17" to "SystemDrive", "18" to "CurrentDirectory",
        "20" to "UserName", "21" to "Language", "22" to "ComputerName", "26" to "AppData", "27" to "CommonAppData", "28" to "CommonDesktop",
        "29" to "CommonDocuments", "30" to "CommonFavourites", "31" to "CommonPrograms", "32" to "CommonStartMenu", "33" to "CommonStartup",
        "34" to "Templates", "35" to "CommonTemplates", "36" to "ProgramFiles64",
    )

    /** Діагностика останнього розбору (потрапляє в журнал). */
    val diag = StringBuilder()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Повертає розібраний архів або null, якщо [setupRel] — не SIM (або джерело не є звичайною папкою). */
    fun open(fs: SourceFs, setupRel: String): SimArchive? {
        val exe = fs.localFile(setupRel) ?: return null
        if (exe.length() < 0x2000) return null
        val dir = setupRel.substringBeforeLast('/', "")
        val paks = runCatching { fs.find(dir, "*.pak", false) }.getOrDefault(emptyList())
            .mapNotNull { n -> Regex("""(?i)^pack(\d+)\.pak$""").find(n.substringAfterLast('/'))?.let { it.groupValues[1].toInt() to (if (dir.isEmpty()) n else "$dir/$n") } }
            .sortedBy { it.first }
            .mapNotNull { fs.localFile(it.second) }
        diag.setLength(0)
        for (f in listOf(exe) + paks) runCatching {
            val l = f.length(); val tl = SimVolumes(listOf(f)).read(l - 0x24, 0x24)
            diag.append("${f.name}: ${l} Б, хвіст ${hex(tl)}\n")
        }
        val tries = ArrayList<List<File>>()
        if (paks.isNotEmpty()) tries.add(listOf(exe) + paks)
        tries.add(listOf(exe))
        for (files in tries) {
            val r = runCatching { tryOpen(files) }.onFailure { diag.append("спроба ${files.size} томів: ${it.message}\n") }.getOrNull()
            if (r != null) { diag.append("обрано ${files.size} томів\n"); return r }
            diag.append("спроба ${files.size} томів: не підійшла\n")
        }
        return null
    }

    private fun tryOpen(files: List<File>): SimArchive? {
        val all = SimVolumes(files)
        // трейлер лежить наприкінці Setup.exe (першого тому); packN.pak — це продовження вмісту без власного трейлера
        val v = SimVolumes(listOf(files[0]))
        if (v.total < 0x2000) return null
        val t = ByteBuffer.wrap(v.read(v.total - 0x24, 0x24)).order(ByteOrder.LITTLE_ENDIAN)
        val strings = t.getLong(); val rtLen = t.getLong(); val rtOff = t.getLong(); val cOff = t.getLong()
        t.get() // runtime_is_cab
        t.get() // nr_of_runtime
        val nStr = t.get().toInt() and 0xFF
        val sig = t.get().toInt() and 0xFF
        if (sig != SIG) return null
        fun ok(o: Long) = o in 0x1000L..0xFFFFFFFFL
        if (!ok(strings) || !ok(rtOff) || !ok(cOff) || strings >= rtOff || cOff < rtOff + rtLen) return null
        val end = v.total - 0x24
        if (cOff >= end || rtOff > end) return null
        if (!v.read(strings, NAME.size).contentEquals(NAME)) return null
        val size = rtOff - strings
        if (size <= 0 || size > (64L shl 20)) return null

        val sr = v.read(strings, size.toInt())
        var p = 0
        fun str(): ByteArray {
            val s = p
            while (p < sr.size && sr[p] != 0.toByte()) p++
            val r = if (s <= sr.size) sr.copyOfRange(s, minOf(p, sr.size)) else ByteArray(0)
            p++
            return r
        }
        val header = List(nStr) { str() }
        diag.append("рядки заголовка: " + header.take(14).withIndex().joinToString(" | ") { "${it.index}=" + String(it.value, Charsets.ISO_8859_1).take(40) } + "\n")
        val title = header.take(16).map { String(it, charset("windows-1251")).trim() }.firstOrNull { t ->
            t.length in 3..60 && t.any { it.isLetter() } && t.none { it.isISOControl() || it in "\\/:*?\"<>|" } &&
                !t.equals("true", true) && !t.equals("false", true) && t.toDoubleOrNull() == null &&
                !t.startsWith("Smart Install Maker", true) && !t.startsWith("http", true) && !t.startsWith("@")
        } ?: ""
        fun sc(k: Int) = header.getOrNull(k)?.let { String(it, Charsets.ISO_8859_1).trim().toIntOrNull() } ?: 0

        val spec = listOf(
            Triple(4, 98, ""), Triple(7, 50, "registry"), Triple(3, 96, ""), Triple(2, 31, "fonts"), Triple(8, 54, "shortcuts"),
            Triple(3, 67, "filenames"), Triple(2, 93, ""), Triple(6, 40, "install"), Triple(6, 25, "uninstall"), Triple(6, 24, "ini"),
            Triple(2, 45, ""), Triple(2, 20, ""), Triple(4, 26, "languages"),
        )
        val tables = HashMap<String, List<List<ByteArray>>>()
        for ((cols, idx, name) in spec) {
            val c = sc(idx)
            if (c <= 0) continue
            if (c > 1_000_000) return null
            val tb = List(c) { List(cols) { str() } }
            if (name.isNotEmpty()) tables[name] = tb
        }
        val names = tables["filenames"] ?: return null
        if (names.isEmpty() || names[0].size < 2) return null

        val lid = tables["languages"]?.firstOrNull()?.getOrNull(2)?.let { String(it, Charsets.ISO_8859_1).trim().toIntOrNull() }
        val charset = when (lid) {
            1049, 1058, 1059, 1026, 1087, 1092 -> charset("windows-1251")
            1045, 1029, 1038, 1060, 1050, 1051, 1048, 1052 -> charset("windows-1250")
            else -> charset("windows-1252")
        }
        val paths = names.map { row -> normPath(String(row[1], charset)) }

        diag.append("strings=$strings rtOff=$rtOff rtLen=$rtLen cOff=$cOff end=$end nStr=$nStr h95=${sc(95)} h117=${sc(117)} h118=${sc(118)} files=${names.size} lang=$lid\n")
        for (tn in listOf("install", "uninstall")) tables[tn]?.let { tb ->
            diag.append("таблиця $tn: ${tb.size} рядків\n")
            tb.take(10).forEachIndexed { i, row -> diag.append("  $tn[$i] " + row.joinToString(" | ") { String(it, charset).take(60) } + "\n") }
        }
        // порожні папки: усі значення таблиць install/uninstall під $InstallPath, схожі на папку (без розширення)
        val fileSet = paths.filter { it.isNotEmpty() }.toHashSet()
        val dirSet = LinkedHashSet<String>()
        for (tn in listOf("install", "uninstall")) tables[tn]?.forEach { row ->
            for (cell in row) {
                val c = String(cell, charset)
                if (!c.contains("@\$&%04")) continue
                val n = normPath(c)
                if (n.isEmpty() || n in fileSet) continue
                if (n.substringAfterLast('/').contains('.')) continue
                dirSet.add(n)
            }
        }
        val raw = sc(117) + sc(118) == 0
        val contentLen = all.total - 0x24 - cOff
        val chunk = sc(95).toLong(); val nch = sc(117); val rest = sc(118).toLong()
        val chunked = chunk > 0 && nch > 0
        if (chunked) {
            val want = chunk * nch + rest
            diag.append("шматків $nch×$chunk + $rest = $want; вміст у томах $contentLen\n")
            if (want != contentLen) return null
        } else if (files.size > 1) return null
        return SimArchive(volumes = files, total = all.total, contentOffset = cOff, contentLen = contentLen, rawMode = raw,
            paths = paths, title = title, dirs = dirSet.toList(), chunk = if (chunked) chunk else 0L, chunks = if (chunked) nch else 0, rest = if (chunked) rest else 0L)
    }

    fun normPath(s: String): String {
        var t = s
        for ((k, n) in MASKS) t = t.replace("@\$&%$k", "\$" + n)
        val segs = t.replace('/', '\\').split('\\').filter { it.isNotEmpty() && it != "." && it != ".." }.toMutableList()
        if (segs.isEmpty()) return ""
        val first = segs[0]
        when {
            first == "\$InstallPath" || first == "InstallPath" -> segs.removeAt(0)
            first.startsWith("\$") -> segs[0] = "_" + first.substring(1)
            first.length == 2 && first[1] == ':' -> segs[0] = "_Drive" + first[0].uppercaseChar()
        }
        return segs.joinToString("/") { it.replace(Regex("""[<>:"|?*\u0000-\u001f]"""), "_") }
    }
}
