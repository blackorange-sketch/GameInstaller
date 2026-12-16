package dev.gameinstaller.install

import android.content.Context
import android.os.StatFs
import dev.gameinstaller.PathUtil
import dev.gameinstaller.inno.ExternalCopier
import dev.gameinstaller.inno.InnoExtractor
import dev.gameinstaller.inno.InnoFiles
import dev.gameinstaller.inno.InnoHeader
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

class ArchiveJob(val path: String, val password: String)


/** Запускає unarc (libunarc.so із nativeLibraryDir) для кожного архіву по черзі. */
class Installer(private val ctx: Context) {
    companion object { const val WORKERS = 4 }
    @Volatile private var cancelled = false
    private val procs = java.util.concurrent.CopyOnWriteArrayList<Process>()

    fun cancel() { cancelled = true; procs.forEach { it.destroy() } }

    private val summary = Regex("""(\d+) files?, (\d+) bytes""")
    private val written = Regex("""^@@ (\d+)""")
    private val extracting = Regex("""^Extracting (.+) \((\d+) bytes\)""")

    private fun unarcBin(): File {
        val f = File(ctx.applicationInfo.nativeLibraryDir, "libunarc.so")
        require(f.exists()) { "У збірці немає libunarc.so (unarc). Зберіть APK через CI." }
        return f
    }

    /** Тимчасові файли зовнішніх розпакувальників (srep) — поруч із грою, а не у внутрішній пам'яті. */
    @Volatile private var tmpDir: File? = null

    /** Видаляє залишки тимчасових папок unarc (freearcNNN), якщо його зупинили примусово. */
    private fun cleanTemp(extra: File?) {
        for (d in listOfNotNull(ctx.cacheDir, extra)) {
            d.listFiles()?.forEach { if (it.isDirectory && it.name.startsWith("freearc")) it.deleteRecursively() }
        }
    }

    /** arc.ini для unarc: підключає srep (libsrep.so з nativeLibraryDir) як зовнішній розпакувальник. */
    private fun arcIni(): File? {
        val srep = File(ctx.applicationInfo.nativeLibraryDir, "libsrep.so")
        if (!srep.exists()) return null
        val ini = File(ctx.cacheDir, "arc.ini")
        ini.writeText(
            "[External compressor:srep]\n" +
            "unpackcmd = ${srep.path} -d '\$\$arcpackedfile\$\$.tmp' '\$\$arcdatafile\$\$.tmp'\n" +
            "datafile = \$\$arcdatafile\$\$.tmp\n" +
            "packedfile = \$\$arcpackedfile\$\$.tmp\n"
        )
        return ini
    }

    /** @param idleSec якщо > 0 і unarc мовчить довше, процес зупиняється (повертає -2): так видно непідтримуваний метод стиснення. */
    private fun run(args: List<String>, idleSec: Int = 0, env: Map<String, String> = emptyMap(), onLine: (String) -> Unit): Int {
        val pb = ProcessBuilder(listOf(unarcBin().path) + args).redirectErrorStream(true)
        pb.environment()["TMPDIR"] = (tmpDir ?: ctx.cacheDir).path
        arcIni()?.let { pb.environment()["GI_ARC_INI"] = it.path }
        pb.environment().putAll(env)
        val p = pb.start()
        procs.add(p)
        // Вимірюємо, скільки процесорного часу з'їв unarc (/proc/<pid>/stat): видно, чи він впирається в одне ядро
        val pid = try { p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(p) } catch (_: Throwable) { -1 }
        val cpuTicks = java.util.concurrent.atomic.AtomicLong(0)
        val startMs = System.currentTimeMillis()
        val sampler = if (pid > 0) kotlin.concurrent.thread(isDaemon = true, name = "cpu-sampler") {
            try {
                while (true) {
                    Thread.sleep(2000)
                    val f = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')
                    cpuTicks.set((f[11].toLongOrNull() ?: 0L) + (f[12].toLongOrNull() ?: 0L))
                }
            } catch (_: Throwable) { }
        } else null
        val last = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val wd = if (idleSec > 0) kotlin.concurrent.thread(isDaemon = true, name = "unarc-watchdog") {
            try {
                while (true) {
                    Thread.sleep(5000)
                    if (System.currentTimeMillis() - last.get() > idleSec * 1000L) { timedOut.set(true); p.destroyForcibly(); break }
                }
            } catch (_: InterruptedException) { }
        } else null
        try {
            BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    last.set(System.currentTimeMillis())
                    onLine(line)
                }
            }
        } catch (e: java.io.IOException) {
            // процес зупинено (скасування або таймер-запобіжник) — потік закрито
            if (!cancelled && !timedOut.get()) throw e
        }
        val code = p.waitFor()
        wd?.interrupt()
        sampler?.interrupt()
        val wallMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1)
        if (cpuTicks.get() > 0 && wallMs > 5000) onLine("@@CPU ${cpuTicks.get() * 10 * 100 / wallMs}")
        procs.remove(p)
        return if (timedOut.get()) -2 else code
    }

    @Volatile private var startMs = 0L

    /** Підсумок: скільки файлів і байтів, час, який exe запускати; потім позначає встановлення завершеним. */
    private fun finishOk(destDir: File) {
        try {
            var files = 0L; var bytes = 0L
            val exes = ArrayList<String>()
            destDir.walkTopDown().maxDepth(6).filter { it.isFile }.forEach { f ->
                files++; bytes += f.length()
                val rel = f.relativeTo(destDir).path
                if (f.name.endsWith(".exe", true) && rel.count { it == '/' } <= 2 && !f.name.startsWith("unins", true)) exes.add(rel)
            }
            val sec = (System.currentTimeMillis() - startMs) / 1000
            InstallState.log("ПІДСУМОК: ${files} файлів, ${PathUtil.human(bytes)}, за ${sec / 60} хв ${sec % 60} с")
            if (exes.isNotEmpty()) InstallState.log("Запускні файли: " + exes.sorted().take(6).joinToString(", ") + " — у Winlator обирайте один із них")
            InstallState.log("Папка гри: ${destDir.path}")
        } catch (_: Throwable) { }
        InstallState.update(running = false, phase = "Готово", percent = 100, finished = true)
    }

    private fun installSim(sim: dev.gameinstaller.sim.SimArchive, destDir: File, tmpD: File) {
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libsimcab.so")
        require(bin.exists()) { "У збірці немає libsimcab.so. Зберіть APK через CI." }
        require(!sim.rawMode) { "Цей Smart Install Maker без CAB-контейнера (старий формат) ще не підтримується." }
        InstallState.log("Smart Install Maker: томів ${sim.volumes.size}, ${PathUtil.human(sim.total)}, вміст з ${sim.contentOffset}, файлів у таблиці ${sim.paths.size}")
        dev.gameinstaller.sim.Sim.diag.toString().lines().filter { it.isNotBlank() }.forEach { InstallState.log("[SIM] $it") }
        val map = File(tmpD, "sim_map.txt")
        map.writeText(sim.paths.withIndex().filter { it.value.isNotEmpty() }.joinToString("\n") { "${it.index}\t${it.value}" } + "\n")
        fun cmd(mode: String) = listOf(bin.path, mode, "-O", sim.contentOffset.toString(), "-L", sim.contentLen.toString()) +
            (if (mode == "-x") listOf("-o", destDir.path, "-m", map.path) else emptyList()) +
            listOf("-T", "36") + (if (sim.chunk > 0) listOf("-C", sim.chunk.toString(), "-N", sim.chunks.toString(), "-R", sim.rest.toString()) else emptyList()) + listOf("--") + sim.volumes.map { it.path }
        fun exec(mode: String, onLine: (String) -> Unit): Int {
            val p = ProcessBuilder(cmd(mode)).redirectErrorStream(true).start()
            procs.add(p)
            try { BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).useLines { it.forEach(onLine) } }
            catch (e: java.io.IOException) { if (!cancelled) throw e }
            val c = p.waitFor(); procs.remove(p); return c
        }
        InstallState.update(phase = "Читаю каталог Smart Install Maker…")
        var count = 0; var bytes = 0L
        val sizes = HashMap<String, Long>()
        val tail = ArrayDeque<String>()
        fun keep(l: String) { tail.addLast(l); if (tail.size > 12) tail.removeFirst() }
        val c1 = exec("-l") { l ->
            if (l.startsWith("@@F ")) {
                count++
                val q = l.split(' ', limit = 3)
                val sz = q.getOrNull(1)?.toLongOrNull() ?: 0
                bytes += sz
                q.getOrNull(2)?.let { sizes[it] = sz }
            } else keep(l)
            if (l.startsWith("@@M") || l.startsWith("@@H")) InstallState.log("SIM CAB: ${l.substring(3).trim()}")
        }
        if (cancelled) throw InterruptedException()
        if (c1 != 0 || count == 0) {
            tail.forEach { InstallState.log("[simcab] $it") }
            error("Не вдалося прочитати CAB усередині Smart Install Maker (код $c1, файлів $count). Дивіться журнал.")
        }
        InstallState.log("Файлів у контейнері: $count, ${PathUtil.human(bytes)}")
        require(StatFs((destDir.parentFile ?: destDir).path).availableBytes > bytes) { "Мало місця: потрібно ${PathUtil.human(bytes)}" }
        InstallState.update(phase = "Розпаковую Smart Install Maker…", percent = 0)
        var lastPct = -1
        var errCount = 0
        val c2 = exec("-x") { l ->
            if (l.startsWith("@@S ") && l.length > 4 && l.substring(4).trim() != "0") InstallState.log("Пропущено вже розпакованих файлів: ${l.substring(4).trim()}")
            if (l.startsWith("@@T ")) InstallState.log("SIM: до розпаковки ${l.substring(4)} (байт, файлів)")
            if (l.startsWith("@@P ")) {
                val q = l.split(' ', limit = 4)
                val d = q.getOrNull(1)?.toLongOrNull() ?: 0; val t = q.getOrNull(2)?.toLongOrNull() ?: 1
                val pct = (d * 100 / t.coerceAtLeast(1)).toInt().coerceIn(0, 99)
                if (pct != lastPct) { lastPct = pct; InstallState.update(percent = pct) }
            } else if (l.startsWith("@@E") || l.startsWith("@@D") || l.startsWith("@@L") || l.contains("rror")) {
                if (l.startsWith("@@E")) errCount++
                if (errCount <= 15 || l.startsWith("@@D")) InstallState.log("[simcab] $l")
                keep(l)
            }
        }
        if (cancelled) throw InterruptedException()
        require(c2 == 0) { "Помилка розпаковки Smart Install Maker (код $c2). Дивіться журнал." }
        // порожні папки, які створює інсталятор (без файлів усередині)
        var made = 0
        for (d in sim.dirs) { val f = File(destDir, d); if (!f.exists() && f.canonicalPath.startsWith(destDir.canonicalPath) && f.mkdirs()) made++ }
        if (sim.dirs.isNotEmpty()) InstallState.log("Створено порожніх папок: $made (з ${sim.dirs.size} у таблицях)" + if (made > 0) ": " + sim.dirs.take(8).joinToString() else "")
        // перевірка: кожен іменований файл існує й має розмір із таблиці CAB
        InstallState.update(phase = "Перевіряю файли…")
        var bad = 0; var checked = 0
        for ((name, sz) in sizes) {
            val idx = name.toIntOrNull() ?: continue
            val rel = sim.paths.getOrNull(idx)?.takeIf { it.isNotEmpty() } ?: continue
            checked++
            val f = File(destDir, rel)
            if (!f.isFile || f.length() != sz) { bad++; if (bad <= 10) InstallState.log("ПЕРЕВІРКА: не збігається $rel (очікувано $sz)") }
        }
        InstallState.log("Перевірка розмірів: $checked файлів, розбіжностей $bad")
        require(bad == 0) { "Після розпаковки $bad файлів мають неправильний розмір. Спробуйте встановити ще раз (готові файли будуть пропущені)." }
        if (File(destDir, "_unmapped").isDirectory) InstallState.log("Файли без імені в таблиці лежать у _unmapped")
        File(destDir, "_other").takeIf { it.isDirectory }?.let { InstallState.log("Службові/системні файли інсталятора (не гра): _other") }
    }

    /**
     * @param jobsIn архіви: path відносний до кореня джерела ('/' як роздільник)
     * @param setupRel шлях до exe-інсталятора Inno у джерелі (для файлів контейнера й зовнішніх файлів)
     */
    fun install(jobsIn: List<ArchiveJob>, destDir: File, setupRel: String?, fs: SourceFs) {
        var stage: File? = null
        InstallState.reset()
        startMs = System.currentTimeMillis()
        InstallState.update(running = true, phase = "Підготовка…", percent = 0)
        try {
            destDir.mkdirs()
            require(destDir.isDirectory && destDir.canWrite()) { "Немає доступу на запис у ${destDir.path}" }
            val stageDir = File(destDir.parentFile ?: destDir, ".gameinstaller_stage")
            // Тимчасові файли srep/lzma: у внутрішній пам'яті (швидше, ніж /storage/emulated), якщо там є місце
            val internalFree = try { StatFs(ctx.cacheDir.path).availableBytes } catch (_: Exception) { 0L }
            val tmpD = (if (internalFree > 10L shl 30) File(ctx.cacheDir, "gi_tmp") else File(destDir.parentFile ?: destDir, ".gameinstaller_tmp"))
                .also { it.mkdirs() }
            tmpDir = if (tmpD.isDirectory && tmpD.canWrite()) tmpD else null
            cleanTemp(tmpD)

            /** Повертає справжній файл: з папки як є, з образу копіює в тимчасову папку. */
            fun local(rel: String): File {
                fs.localFile(rel)?.let { return it }
                stage = stageDir
                val out = File(stageDir, rel)
                if (out.exists() && out.length() == fs.size(rel)) return out
                require(StatFs((stageDir.parentFile ?: stageDir).path).availableBytes > fs.size(rel)) {
                    "Мало місця для тимчасового файлу ${PathUtil.human(fs.size(rel))} (${rel})"
                }
                InstallState.update(phase = "Копіюю з образу: ${File(rel).name}")
                InstallState.log("ISO → $rel (${PathUtil.human(fs.size(rel))})")
                val total = fs.size(rel).coerceAtLeast(1)
                var copied = 0L
                fs.copyTo(rel, out, { cancelled }) { n ->
                    copied += n
                    InstallState.update(percent = (copied * 100 / total).toInt().coerceIn(0, 99))
                }
                InstallState.update(percent = 0)
                return out
            }

            // Smart Install Maker (Setup.exe + pack2.pak…): окремий шлях через libsimcab.so
            if (setupRel != null) {
                val sim = dev.gameinstaller.sim.Sim.open(fs, setupRel)
                if (sim != null) {
                    installSim(sim, destDir, tmpD)
                    if (cancelled) throw InterruptedException()
                    finishOk(destDir)
                    return
                }
            }

            // 0) файли самого інсталятора: контейнер Inno і «зовнішні» файли з диска; архіви потім перезапишуть однакові
            if (setupRel != null) {
                try {
                    InstallState.update(phase = "Файли з інсталятора…")
                    val parsed = InnoHeader.load(fs.readHead(setupRel, HEAD_MAX))
                    val setup = InnoFiles.parse(parsed)
                    val innerDir = setupRel.substringBeforeLast('/', "")
                    val base = File(setupRel).nameWithoutExtension
                    val all = setup.appFiles()
                    // Відьмак 3 (GOG): усі мови тексту лежать в інсталяторі; питаємо, яку залишити
                    val w3names = all.mapNotNull { W3.code(it.first) }.distinct().sorted().mapNotNull { W3.names[it] }
                    val w3lang: String? = if (w3names.size > 1)
                        InstallState.awaitChoice(Catalog.Plan(emptyList(), emptyList(), w3names, emptyList())) { cancelled }.iface
                    else null
                    val accept: (String) -> Boolean = { path -> val c = W3.code(path); w3lang == null || c == null || c == "en" || W3.names[c] == w3lang }
                    val items = all.filter { accept(it.first) }
                    if (w3lang != null) InstallState.log("Мова тексту гри: $w3lang (інших мов, окрім запасної англійської, не розпаковуємо)")
                    if (items.isNotEmpty()) {
                        val total = items.map { it.second }.distinctBy { it.slice to it.offset to it.foffset }.sumOf { it.size }.coerceAtLeast(1)
                        require(StatFs(destDir.path).availableBytes > total + total / 50) {
                            "Мало місця: потрібно ${PathUtil.human(total)}, вільно ${PathUtil.human(StatFs(destDir.path).availableBytes)}"
                        }
                        InstallState.log("Файлів у контейнері інсталятора: ${items.size}, ${PathUtil.human(total)}")
                        val doneB = java.util.concurrent.atomic.AtomicLong()
                        var lastPct = -1
                        InstallState.update(phase = "Розпаковую файли інсталятора…")
                        val n = InnoExtractor.extractApp({ name ->
                            fs.find(innerDir, name, false).firstOrNull()?.let { local(if (innerDir.isEmpty()) it else "$innerDir/$it") }
                        }, base, setup, destDir, { }, { cancelled }, accept) { b ->
                            val pct = (doneB.addAndGet(b) * 100 / total).toInt().coerceIn(0, 99)
                            synchronized(doneB) { if (pct != lastPct) { lastPct = pct; InstallState.update(percent = pct) } }
                        }
                        InstallState.log("Файлів із контейнера інсталятора: $n")
                        // порожні папки з розділу [Dirs] (наприклад saves)
                        var madeDirs = 0
                        for (dn in setup.dirs) {
                            val f = File(destDir, dn)
                            if (!f.exists() && f.canonicalPath.startsWith(destDir.canonicalPath) && f.mkdirs()) madeDirs++
                        }
                        if (setup.dirs.isNotEmpty()) InstallState.log("Папки з [Dirs]: ${setup.dirs.size}, створено нових: $madeDirs")
                        if (items.any { it.first.endsWith("rupc.w3speech", ignoreCase = true) }) {
                            File(destDir, "witcher3_voice_ru.txt").writeText(W3.settingsText("russian", "RU"))
                            InstallState.log("Російське озвучення встановлено. Щоб увімкнути: секція [Localization] у user.settings (блок [Localization] у ${File(destDir, "witcher3_voice_ru.txt").path}) або Options → Language")
                        }
                        if (w3lang != null) {
                            File(destDir, "witcher3_language.txt").writeText(W3.settingsText(w3lang))
                            InstallState.log("Мова гри: ${File(destDir, "witcher3_language.txt").path} — вставте ці рядки в user.settings (Documents\\The Witcher 3) або оберіть мову в Options → Language")
                        }
                    }
                    val ext = ExternalCopier.plan(setup)
                    if (ext.isNotEmpty()) {
                        InstallState.update(phase = "Копіюю додаткові файли…")
                        val rootFs = if (innerDir.isEmpty()) fs else SubFs(fs, innerDir)
                        val n = ExternalCopier.copyAll(setup, rootFs, destDir, { InstallState.log("• $it") }, { cancelled })
                        InstallState.log("Додаткових файлів скопійовано: $n")
                    }
                } catch (e: InterruptedException) { throw e
                } catch (e: Exception) {
                    if (jobsIn.isEmpty()) throw e
                    InstallState.log("ПОПЕРЕДЖЕННЯ: файли інсталятора не оброблено: ${e.message}")
                }
            }

            // архіви: потрібні локальні файли (з образів копіюємо в тимчасову папку)
            var jobs = jobsIn.map { ArchiveJob(local(it.path).path, it.password) }
            if (jobs.isEmpty()) {
                finishOk(destDir)
                return
            }

            // пароль не знайдено в командному рядку скрипта: підбираємо серед рядків скрипта на найменшому архіві
            if (jobs.isNotEmpty() && jobs.any { it.password.isEmpty() } && setupRel != null) {
                InstallState.update(phase = "Шукаю пароль архівів…")
                val h = InnoHeader.load(fs.readHead(setupRel, HEAD_MAX))
                val cands = dev.gameinstaller.inno.ScriptScan.scan(h.setupId, h.header).pwCandidates
                val probe = jobs.minByOrNull { File(it.path).length() }!!
                var good: String? = null
                if (run(listOf("v", probe.path)) { } == 0) good = ""
                var tries = 0
                if (good == null) for (c in cands) {
                    if (cancelled) throw InterruptedException()
                    tries++
                    if (run(listOf("v", "-p$c", probe.path)) { } == 0) { good = c; break }
                }
                require(good != null) { "Не вдалося підібрати пароль до ${File(probe.path).name} (перевірено $tries рядків скрипта)." }
                InstallState.log("Пароль архівів підібрано (перевірено рядків: $tries)")
                jobs = jobs.map { ArchiveJob(it.path, if (it.password.isEmpty()) good!! else it.password) }
            }

            // 1) список файлів кожного архіву (розмір і шляхи): за ним визначаємо ігри та мови
            var sizes = LongArray(jobs.size)
            val entries = ArrayList<ArcEntry>()
            for ((i, j) in jobs.withIndex()) {
                if (cancelled) throw InterruptedException()
                InstallState.update(phase = "Читаю список файлів (${i + 1}/${jobs.size})…")
                var total = -1L
                var listed = 0L
                val code = run(listOf("v", "-p${j.password}", j.path), env = mapOf("GI_MACHINE" to "1")) { line ->
                    if (line.startsWith("@@F ")) {
                        val rest = line.removePrefix("@@F ")
                        val sz = rest.substringBefore(' ').toLongOrNull() ?: 0L
                        entries.add(ArcEntry(i, rest.substringAfter(' ').replace('\\', '/'), sz))
                        listed += sz
                    }
                    if (line.startsWith("@@M ")) {
                        val m = line.removePrefix("@@M ").substringBefore("+aes")
                        if (m.isNotEmpty() && !m.startsWith("storing")) InstallState.log("метод ${File(j.path).name}: $m")
                    }
                    summary.find(line)?.let { total = it.groupValues[2].toLong() }
                    if (line.startsWith("ERROR")) InstallState.log(line)
                }
                require(code == 0 && total >= 0) { "Не вдалося прочитати ${File(j.path).name} (код $code). Перевірте файл і пароль." }
                sizes[i] = total
            }

            // вибір гри й мов (лише якщо в архівах є кілька ігор або мов)
            val plan = Catalog.analyze(entries)
            val choice = if (plan.needsChoice) InstallState.awaitChoice(plan) { cancelled } else Catalog.defaultChoice(plan)
            InstallState.update(phase = "Підготовка…")
            val rules = Catalog.rules(plan, choice)
            val selSizes = Catalog.selectedSizes(plan, rules, jobs.size)
            if (plan.games.isNotEmpty()) {
                InstallState.log("Обрано: " + plan.games.filter { it.dir.lowercase() in choice.games }.joinToString { it.title } +
                    "; інтерфейс: ${choice.iface ?: "—"}; озвучення: ${choice.voice ?: "—"}")
            }
            val rulesFile: File? = if (rules.isEmpty) null else File(ctx.cacheDir, "gi_rules.txt").also { it.writeText(rules.text()) }
            // архіви без жодного потрібного файлу пропускаємо
            val active = jobs.indices.filter { plan.games.isEmpty() || selSizes[it] > 0 }
            if (active.size < jobs.size) InstallState.log("Пропущено архівів (немає потрібних файлів): " + jobs.indices.filter { it !in active }.joinToString { File(jobs[it].path).name })
            require(active.isNotEmpty()) { "У вибраному немає файлів для розпаковки" }
            val selTotal = if (plan.games.isEmpty()) sizes.sum() else active.sumOf { selSizes[it] }
            jobs = active.map { jobs[it] }
            sizes = LongArray(active.size) { sizes[active[it]] }
            val grand = sizes.sum()
            val free = StatFs(destDir.path).availableBytes
            require(free > selTotal + (selTotal / 50)) {
                "Мало місця: потрібно ${PathUtil.human(selTotal)}, вільно ${PathUtil.human(free)}"
            }
            InstallState.log("Розпакувати до ${PathUtil.human(selTotal)} (читати з архівів ${PathUtil.human(grand)})")
            // srep через тимчасові файли: потрібне місце ≈ розпакований розмір найбільшого архіву ×1,3
            val tmpNeed = (sizes.maxOrNull() ?: 0L) * 13 / 10
            val intFree = try { StatFs(ctx.cacheDir.path).availableBytes } catch (_: Exception) { 0L }
            val extDir = File(destDir.parentFile ?: destDir, ".gameinstaller_tmp")
            val extFree = try { StatFs((destDir.parentFile ?: destDir).path).availableBytes } catch (_: Exception) { 0L }
            val newTmp = when {
                intFree > tmpNeed -> File(ctx.cacheDir, "gi_tmp")
                extFree > selTotal + tmpNeed -> extDir
                else -> throw IllegalStateException(
                    "Мало місця для тимчасових файлів srep: потрібно ще ≈${PathUtil.human(tmpNeed)} (у пам'яті застосунку вільно ${PathUtil.human(intFree)}, у сховищі після гри ${PathUtil.human((extFree - selTotal).coerceAtLeast(0))})")
            }
            newTmp.mkdirs()
            tmpDir?.takeIf { it != newTmp }?.deleteRecursively()
            tmpDir = newTmp
            InstallState.log("Тимчасові файли: ${newTmp.path} (потрібно ≈${PathUtil.human(tmpNeed)})")
            InstallState.setArchives(jobs.map { File(it.path).name })

            // 2) розпаковка: до WORKERS архівів одночасно, найбільші першими
            val done = java.util.concurrent.atomic.AtomicLong(0)
            val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val order = jobs.indices.sortedByDescending { sizes[it] }
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(WORKERS, jobs.size.coerceAtLeast(1)))
            InstallState.update(phase = "Розпаковую (паралельно: ${minOf(WORKERS, jobs.size)})…")
            val futures = order.map { i ->
                pool.submit {
                    if (cancelled || failure.get() != null) return@submit
                    val j = jobs[i]
                    val name = File(j.path).name
                    InstallState.log("▶ $name")
                    val t0 = System.currentTimeMillis()
                    var last = 0L
                    val tail = java.util.ArrayDeque<String>()
                    val code = run(listOf("x", "-o+", "-p${j.password}", "-w${(tmpDir ?: ctx.cacheDir).path}", "-dp${destDir.path}") +
                        listOfNotNull(rulesFile?.let { "-fl${it.path}" }) + j.path, idleSec = 420) { line ->
                        val pm = written.find(line)
                        if (pm != null) {
                            val w = pm.groupValues[1].toLong().coerceAtMost(sizes[i])
                            val d = done.addAndGet(w - last)
                            last = w
                            val pct = if (grand > 0) (d * 100 / grand).toInt().coerceIn(0, 99) else 0
                            InstallState.setArcPercent(i, if (sizes[i] > 0) (w * 100 / sizes[i]).toInt().coerceIn(0, 99) else 0)
                            InstallState.update(percent = pct)
                        } else {
                            if (line.startsWith("@@CPU ")) InstallState.log("[$name] CPU: ${line.removePrefix("@@CPU ")}% одного ядра")
                            else if (line.startsWith("Unpacking") || line.startsWith("Errorlevel") || line.contains("ERROR", true) || line.contains("abort", true) || line.contains("fdsan", true))
                                InstallState.log("[$name] $line")
                            else if (!line.startsWith("Extracting") && line.isNotBlank() && !line.contains("mb/s")) { tail.addLast(line); if (tail.size > 10) tail.removeFirst() }
                            val m = extracting.find(line)
                            if (m != null) { /* імена файлів не пишемо в журнал: їх тисячі, вони витісняють важливі рядки */ }
                            else if (line.startsWith("ERROR") || line.contains("failed", true)) InstallState.log(line)
                        }
                    }
                    if (!cancelled && code != 0) {
                        tail.forEach { InstallState.log("[$name] $it") }
                        try {
                            InstallState.log("[$name] вільно: пам'ять застосунку ${PathUtil.human(StatFs(ctx.cacheDir.path).availableBytes)}, сховище ${PathUtil.human(StatFs(destDir.path).availableBytes)}")
                        } catch (_: Exception) { }
                        failure.compareAndSet(null, if (code == -2)
                            "Архів $name не відповідає понад 7 хвилин: найімовірніше, метод стиснення не підтримується. Дивіться рядок «метод …» у журналі."
                        else "Помилка розпаковки $name (код $code). Дивіться журнал.")
                        cancel()
                    } else if (!cancelled) { InstallState.setArcPercent(i, 100); InstallState.log("✔ $name: ${(System.currentTimeMillis() - t0) / 1000} с, ${sizes[i] / 1048576 * 1000 / ((System.currentTimeMillis() - t0).coerceAtLeast(1))} МБ/с") }
                }
            }
            futures.forEach { it.get() }
            pool.shutdown()
            failure.get()?.let { throw IllegalStateException(it) }
            if (cancelled) throw InterruptedException()
            InstallState.update(phase = "Складаю файли гри…")
            try { Overlay.merge(destDir) { InstallState.log(it) } } catch (e: Exception) { InstallState.log("ПОПЕРЕДЖЕННЯ: складання накладок: ${e.message}") }
            try {
                Catalog.regText(plan, choice)?.let {
                    File(destDir, "set_language.reg").writeText(it)
                    InstallState.log("Файл мови для Winlator: ${File(destDir, "set_language.reg").path} (імпортуйте через regedit)")
                }
            } catch (e: Exception) { InstallState.log("ПОПЕРЕДЖЕННЯ: set_language.reg: ${e.message}") }
            finishOk(destDir)
        } catch (e: InterruptedException) {
            InstallState.update(running = false, phase = "Скасовано", error = "Скасовано користувачем")
        } catch (e: Throwable) {
            InstallState.log("ПОМИЛКА: ${e.javaClass.simpleName}: ${e.message}")
            InstallState.update(running = false, phase = "Помилка", error = e.message ?: e.toString())
        } finally {
            // недописані файли (.part) після скасування чи збою не повинні лишатися в папці гри
            try { destDir.walkTopDown().maxDepth(12).filter { it.isFile && it.name.endsWith(".part") }.forEach { it.delete() } } catch (_: Throwable) { }
            stage?.deleteRecursively()
            procs.forEach { it.destroyForcibly() }
            cleanTemp(tmpDir)
            tmpDir?.deleteRecursively(); tmpDir = null
        }
    }

    /** Копіює весь вміст образів у одну папку (як на справжньому диску), щоб запустити інсталятор у Winlator. */
    fun extractIsos(isos: List<File>, destDir: File) {
        InstallState.reset()
        InstallState.update(running = true, phase = "Підготовка…", percent = 0)
        try {
            destDir.mkdirs()
            require(destDir.isDirectory && destDir.canWrite()) { "Немає доступу на запис у ${destDir.path}" }
            val set = dev.gameinstaller.iso.IsoSet(isos.map { dev.gameinstaller.iso.IsoImage(it) })
            val all = set.entries.values.toList()
            require(all.isNotEmpty()) { "В образах немає файлів" }
            val total = all.sumOf { it.size }.coerceAtLeast(1)
            require(StatFs(destDir.path).availableBytes > total) { "Мало місця: потрібно ${PathUtil.human(total)}" }
            var copied = 0L
            for (e in all) {
                if (cancelled) throw InterruptedException()
                val out = File(destDir, e.path)
                require(out.canonicalPath.startsWith(destDir.canonicalPath)) { "Небезпечний шлях: ${e.path}" }
                InstallState.update(phase = "Копіюю: ${e.name}")
                InstallState.log(e.path)
                e.image.copyTo(e, out, { cancelled }) { n ->
                    copied += n
                    InstallState.update(percent = (copied * 100 / total).toInt().coerceIn(0, 99))
                }
            }
            InstallState.log("Скопійовано файлів: ${all.size}")
            InstallState.update(running = false, phase = "Готово", percent = 100, finished = true)
        } catch (e: InterruptedException) {
            InstallState.update(running = false, phase = "Скасовано", error = "Скасовано користувачем")
        } catch (e: Exception) {
            InstallState.log("ПОМИЛКА: ${e.message}")
            InstallState.update(running = false, phase = "Помилка", error = e.message ?: e.toString())
        }
    }
}
