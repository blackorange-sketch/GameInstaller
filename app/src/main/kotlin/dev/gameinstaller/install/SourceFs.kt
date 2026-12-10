package dev.gameinstaller.install

import dev.gameinstaller.iso.IsoSet
import java.io.File
import java.io.IOException

/**
 * Джерело файлів інсталятора: звичайна папка або набір образів ISO.
 * Усі шляхи відносні, з '/' як роздільником, регістр не важливий (як у Windows).
 */
interface SourceFs {
    fun exists(rel: String): Boolean
    fun size(rel: String): Long
    /** Файли в [dir] за шаблоном * і ?; шляхи в результаті відносні до [dir]. */
    fun find(dir: String, pattern: String, recurse: Boolean): List<String>
    fun readBytes(rel: String): ByteArray
    /** Перші [max] байт файлу (заголовок Inno лежить на початку exe; весь великий exe в пам'ять не читаємо). */
    fun readHead(rel: String, max: Int): ByteArray
    fun copyTo(rel: String, dest: File, cancelled: () -> Boolean, onBytes: (Long) -> Unit)
    /** Справжній файл на диску, якщо джерело це папка. */
    fun localFile(rel: String): File?
}

/** Скільки байт початку exe читаємо для розбору заголовка Inno. */
const val HEAD_MAX = 24 * 1024 * 1024

fun normRel(s: String): String = s.replace('\\', '/').trim('/').replace(Regex("/+"), "/")

fun globRegex(pattern: String): Regex =
    Regex("^" + pattern.map { when (it) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(it.toString()) } }.joinToString("") + "$", RegexOption.IGNORE_CASE)

class FolderFs(private val root: File) : SourceFs {
    private fun child(dir: File, name: String): File? =
        dir.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }

    private fun resolve(rel: String): File? {
        var cur = root
        for (part in normRel(rel).split('/').filter { it.isNotEmpty() }) cur = child(cur, part) ?: return null
        return cur
    }

    override fun exists(rel: String) = resolve(rel)?.isFile == true
    override fun size(rel: String) = resolve(rel)?.length() ?: 0L
    override fun localFile(rel: String) = resolve(rel)?.takeIf { it.isFile }
    override fun readBytes(rel: String) = (localFile(rel) ?: throw IOException("Немає файлу $rel")).readBytes()
    override fun readHead(rel: String, max: Int): ByteArray {
        val f = localFile(rel) ?: throw IOException("Немає файлу $rel")
        java.io.RandomAccessFile(f, "r").use { r ->
            val b = ByteArray(minOf(f.length(), max.toLong()).toInt())
            r.readFully(b)
            return b
        }
    }

    override fun find(dir: String, pattern: String, recurse: Boolean): List<String> {
        val base = resolve(dir)?.takeIf { it.isDirectory } ?: return emptyList()
        val re = globRegex(pattern)
        val out = ArrayList<String>()
        fun walk(d: File, prefix: String) {
            for (f in d.listFiles().orEmpty().sortedBy { it.name }) {
                if (f.isDirectory) { if (recurse) walk(f, prefix + f.name + "/") }
                else if (re.matches(f.name)) out.add(prefix + f.name)
            }
        }
        walk(base, "")
        return out
    }

    override fun copyTo(rel: String, dest: File, cancelled: () -> Boolean, onBytes: (Long) -> Unit) {
        val src = localFile(rel) ?: throw IOException("Немає файлу $rel")
        dest.parentFile?.mkdirs()
        src.inputStream().use { i -> dest.outputStream().use { o ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                if (cancelled()) throw InterruptedException()
                val n = i.read(buf); if (n < 0) break
                o.write(buf, 0, n); onBytes(n.toLong())
            }
        } }
    }
}

/** [inner]: папка в образах, відносно якої рахуються шляхи (там, де лежить інсталятор). */
class IsoFs(private val set: IsoSet, inner: String) : SourceFs {
    private val prefix = normRel(inner).let { if (it.isEmpty()) "" else "$it/" }

    private fun entry(rel: String) = set.entries[(prefix + normRel(rel)).lowercase()]
    override fun exists(rel: String) = entry(rel) != null
    override fun size(rel: String) = entry(rel)?.size ?: 0L
    override fun localFile(rel: String): File? = null
    override fun readBytes(rel: String): ByteArray {
        val e = entry(rel) ?: throw IOException("В образах немає $rel")
        return e.image.readAll(e)
    }
    override fun readHead(rel: String, max: Int): ByteArray {
        val e = entry(rel) ?: throw IOException("В образах немає $rel")
        return e.image.readHead(e, max)
    }

    override fun find(dir: String, pattern: String, recurse: Boolean): List<String> {
        val d = normRel(dir)
        val base = (prefix + d).let { if (d.isEmpty()) prefix else "$it/" }.lowercase()
        val re = globRegex(pattern)
        return set.entries.values.mapNotNull { e ->
            val p = e.path
            if (!p.lowercase().startsWith(base)) return@mapNotNull null
            val rest = p.substring(base.length)
            if (!recurse && '/' in rest) return@mapNotNull null
            if (re.matches(rest.substringAfterLast('/'))) rest else null
        }.sorted()
    }

    override fun copyTo(rel: String, dest: File, cancelled: () -> Boolean, onBytes: (Long) -> Unit) {
        val e = entry(rel) ?: throw IOException("В образах немає $rel")
        e.image.copyTo(e, dest, cancelled, onBytes)
    }
}

/** Результат пошуку інсталятора: усі знайдені інсталятори Inno (шляхи) або опис того, що не підійшло. */
class InstallerSearch(val found: List<String>, val report: String)

/** Шукає виконувані файли Inno Setup у корені fs: setup.exe і start.exe першими, далі решта. */
fun findInstallerExes(fs: SourceFs, check: (ByteArray) -> String?): InstallerSearch {
    val exes = fs.find("", "*.exe", false).sortedWith(compareBy({
        when (it.lowercase()) { "setup.exe" -> 0; "start.exe" -> 1; else -> 2 }
    }, { it }))
    val rep = StringBuilder()
    val ok = ArrayList<String>()
    for (name in exes.take(12)) {
        val size = fs.size(name)
        dev.gameinstaller.Trace.t("exe $name, ${size shr 10} КБ")
        val err = try { check(fs.readHead(name, HEAD_MAX)) } catch (e: Throwable) { "читання: ${e.message}" }
        if (err == null) ok.add(name) else {
            rep.append("$name (${size shr 10} КБ): $err; ")
            runCatching { rep.append("сигнатури: ").append(Sniff.markers(fs.readHead(name, HEAD_MAX))).append("; ") }
        }
    }
    if (ok.isEmpty()) runCatching {
        val others = fs.find("", "*", false).filter { !it.endsWith(".exe", true) }.take(6)
        if (others.isNotEmpty()) rep.append("початки інших файлів: ").append(others.joinToString { n ->
            n + "=" + Sniff.head(fs.readHead(n, 16))
        }).append("; ")
    }
    if (exes.isEmpty()) {
        val all = fs.find("", "*", true)
        rep.append("жодного .exe у цій папці; файлів усього ${all.size}")
        if (all.isNotEmpty()) rep.append(": ").append(all.take(12).joinToString())
    }
    return InstallerSearch(ok, rep.toString())
}

/** Той самий [fs], але шляхи рахуються від підпапки [dir] (де лежить інсталятор). */
class SubFs(private val fs: SourceFs, dir: String) : SourceFs {
    private val d = normRel(dir)
    private fun p(rel: String) = if (d.isEmpty()) normRel(rel) else "$d/${normRel(rel)}"
    override fun exists(rel: String) = fs.exists(p(rel))
    override fun size(rel: String) = fs.size(p(rel))
    override fun find(dir: String, pattern: String, recurse: Boolean) = fs.find(p(dir).trimEnd('/'), pattern, recurse)
    override fun readBytes(rel: String) = fs.readBytes(p(rel))
    override fun readHead(rel: String, max: Int) = fs.readHead(p(rel), max)
    override fun copyTo(rel: String, dest: File, cancelled: () -> Boolean, onBytes: (Long) -> Unit) = fs.copyTo(p(rel), dest, cancelled, onBytes)
    override fun localFile(rel: String) = fs.localFile(p(rel))
}


/** Діагностика невідомих інсталяторів: які відомі сигнатури є в голові exe. */
object Sniff {
    private val marks = listOf(
        "NSIS" to "NullsoftInst", "7z" to "7z\u00bc\u00af'\u001c", "RAR" to "Rar!\u001a\u0007", "ZIP" to "PK\u0003\u0004",
        "CAB" to "MSCF", "InstallShield" to "InstallShield", "InstallShield(ISSetup)" to "ISSetupStream", "WiX Burn" to ".wixburn",
        "Inno" to "Inno Setup", "Inno(rDlPtS)" to "rDlPtS", "FreeArc" to "ArC\u0001", "UPX" to "UPX!", "SetupFactory" to "Setup Factory",
        "AdvancedInstaller" to "Advanced Installer", "Wise" to "WiseMain", "InstallAware" to "InstallAware", "SmartInstallMaker" to "Smart Install Maker",
        "InstallCreator" to "Install Creator", "Squirrel/Electron" to "app.asar", "PAK/Quake" to "PACK", "IS3 cab" to "\u0013\u0000\u0000\u0000",
    )

    fun markers(b: ByteArray): String {
        val t = String(b, Charsets.ISO_8859_1)
        val found = marks.mapNotNull { (n, m) -> t.indexOf(m).takeIf { it >= 0 }?.let { "$n@$it" } }
        return if (found.isEmpty()) "відомих не знайдено" else found.joinToString(",")
    }

    fun head(b: ByteArray) = b.take(8).joinToString("") { "%02x".format(it) } + "/" +
        String(b.take(8).map { if (it in 32..126) it.toInt().toChar() else '.' }.toCharArray())
}
