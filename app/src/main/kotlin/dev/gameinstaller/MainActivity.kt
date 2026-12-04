package dev.gameinstaller

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import dev.gameinstaller.inno.InnoFiles
import dev.gameinstaller.iso.IsoImage
import dev.gameinstaller.iso.IsoSet
import dev.gameinstaller.inno.InnoHeader
import dev.gameinstaller.inno.ScriptScan
import dev.gameinstaller.install.InstallService
import dev.gameinstaller.install.SourceFs
import dev.gameinstaller.install.FolderFs
import dev.gameinstaller.install.IsoFs
import dev.gameinstaller.install.findInstallerExes
import dev.gameinstaller.inno.ExternalCopier
import dev.gameinstaller.install.InstallState
import dev.gameinstaller.install.Catalog
import java.io.File
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private lateinit var srcInfo: TextView
    private lateinit var destInfo: TextView
    private lateinit var nameEdit: EditText
    private lateinit var directBox: android.widget.CheckBox
    private lateinit var installBtn: Button
    private lateinit var cancelBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var phase: TextView
    private lateinit var overallText: TextView
    private lateinit var arcBox: LinearLayout
    private val arcViews = mutableListOf<Pair<TextView, ProgressBar>>()
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private var lastLog: String = ""
    private var choiceDialog: android.app.AlertDialog? = null
    private var shownPlan: Catalog.Plan? = null

    private var scan: ScriptScan.Info? = null
    private var srcDir: File? = null
    private var setupRel: String? = null
    private var innoFileCount = 0
    private var isoList = listOf<File>()
    private var isoInner = ""
    private var jobsPaths = listOf<String>()
    private var jobsPwds = listOf<String>()
    private var destParent: String? = null

    private val pickSrc = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) PathUtil.treeUriToPath(uri)?.let { analyzeSource(File(it)) } ?: toast("Не вдалося визначити шлях")
    }
    private val pickDest = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) PathUtil.treeUriToPath(uri)?.let { destParent = it; refresh() } ?: toast("Не вдалося визначити шлях")
    }
    private val pickIso = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val paths = uris.mapNotNull { PathUtil.docUriToPath(it) }
            if (paths.size != uris.size) toast("Не вдалося визначити шлях до образу. Оберіть файл із пам'яті пристрою (Завантаження, SD)")
            else analyzeSource(null, paths.map { File(it) })
        }
    }
    private val pickIsoExtract = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val paths = uris.mapNotNull { PathUtil.docUriToPath(it) }
        val d = currentDest()
        if (paths.size != uris.size) toast("Не вдалося визначити шлях до образу. Оберіть файл із пам'яті пристрою")
        else if (d == null) toast("Спочатку оберіть папку призначення й назву папки (крок 2)")
        else InstallService.extractIsos(this, paths, d.path)
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val listener: (InstallState.Snapshot) -> Unit = { s ->
        phase.text = s.phase
        progress.progress = s.percent
        overallText.text = if (s.running || s.finished) "Загалом: ${s.percent}%" else ""
        if (arcViews.size != s.archives.size) {
            arcBox.removeAllViews(); arcViews.clear()
            s.archives.forEach { a ->
                val t = TextView(this).apply { textSize = 12f }
                val b = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
                arcBox.addView(t); arcBox.addView(b)
                arcViews.add(t to b)
            }
        }
        s.archives.forEachIndexed { k, a ->
            arcViews[k].first.text = "${a.name}: ${a.percent}%"
            arcViews[k].second.progress = a.percent
        }
        if (s.log != lastLog) {
            lastLog = s.log
            // автопрокрутка вниз лише якщо користувач і так біля кінця (інакше журнал "стрибає" під пальцем)
            val child = logScroll.getChildAt(0)
            val atBottom = child == null || logScroll.scrollY + logScroll.height >= child.height - (48 * resources.displayMetrics.density)
            logView.text = s.log
            if (atBottom) logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
        val pl = s.plan
        if (pl == null) { shownPlan = null; choiceDialog?.dismiss(); choiceDialog = null }
        else if (pl !== shownPlan) { shownPlan = pl; showChoice(pl) }
        cancelBtn.visibility = if (s.running) View.VISIBLE else View.GONE
        if (s.finished) phase.text = "Готово! Файли гри в: ${currentDest()?.path}"
        if (s.error != null && !s.running) phase.text = "${s.phase}: ${s.error}"
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        fun label(t: String) = TextView(this).apply { text = t; textSize = 16f; setPadding(0, pad, 0, pad / 3) }
        fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; setOnClickListener { onClick() } }

        root.addView(TextView(this).apply { text = "GameInstaller"; textSize = 22f })
        root.addView(label("1. Папка з інсталятором (де лежить Setup.exe або start.exe)"))
        root.addView(button("Обрати папку інсталятора") { ensureAccessThen { pickSrc.launch(null) } })
        root.addView(button("Або: обрати образ(и) ISO (можна кілька дисків)") { ensureAccessThen { pickIso.launch(arrayOf("*/*")) } })
        srcInfo = TextView(this).apply { text = "Не обрано" }
        root.addView(srcInfo)

        root.addView(label("2. Куди встановити"))
        root.addView(button("Обрати папку призначення") { ensureAccessThen { pickDest.launch(null) } })
        destInfo = TextView(this).apply { text = "Не обрано" }
        root.addView(destInfo)
        root.addView(label("Назва папки гри"))
        nameEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) { refresh() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        root.addView(nameEdit)
        directBox = android.widget.CheckBox(this).apply {
            text = "Ставити прямо в обрану папку (без підпапки) — для патчів і мовних пакетів"
            setOnCheckedChangeListener { _, _ -> refresh() }
        }
        root.addView(directBox)

        root.addView(button("Розпакувати образи ISO в папку (для запуску в Winlator)") {
            if (destParent == null || (!directBox.isChecked && nameEdit.text.isBlank())) toast("Спочатку оберіть папку призначення й назву папки (крок 2)")
            else ensureAccessThen { pickIsoExtract.launch(arrayOf("*/*")) }
        })
        installBtn = button("Встановити") { startInstall() }.apply { isEnabled = false }
        root.addView(installBtn)
        cancelBtn = button("Скасувати") { InstallService.cancel(this) }.apply { visibility = View.GONE }
        root.addView(cancelBtn)

        overallText = TextView(this).apply { textSize = 14f }
        root.addView(overallText)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(progress)
        arcBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(arcBox)
        phase = TextView(this)
        root.addView(phase)
        logView = TextView(this).apply { textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        logView.setTextIsSelectable(true)
        logScroll = ScrollView(this).apply {
            addView(logView)
            // журнал лежить у зовнішньому ScrollView: без цього він не прокручується пальцем
            setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
        }
        root.addView(logScroll, LinearLayout.LayoutParams(-1, (360 * resources.displayMetrics.density).toInt()))
        root.addView(button("Копіювати весь журнал") {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("GameInstaller log", logView.text))
            android.widget.Toast.makeText(this, "Журнал скопійовано", android.widget.Toast.LENGTH_SHORT).show()
        })

        setContentView(ScrollView(this).apply { addView(root) })
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        val tr = File(filesDir, "trace.txt")
        if (tr.exists() && tr.length() > 0 && !File(filesDir, "crash.txt").exists() && !tr.readText().contains("ЗАВЕРШЕНО")) {
            var info = ""
            if (Build.VERSION.SDK_INT >= 30) try {
                val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                info = am.getHistoricalProcessExitReasons(packageName, 0, 3).joinToString("\n") {
                    "вихід: причина=${it.reason} статус=${it.status} ${it.description ?: ""} (RSS ${it.rss shr 20} МБ)"
                }
            } catch (_: Throwable) { }
            logView.text = "ОСТАННІ КРОКИ АНАЛІЗУ (застосунок закрився без помилки):\n" + tr.readText().takeLast(3000) + "\n" + info
        }
        File(filesDir, "crash.txt").takeIf { it.exists() }?.let { f ->
            logView.text = "КРАХ ПІД ЧАС МИНУЛОГО ЗАПУСКУ:\n" + f.readText().take(6000)
            f.delete()
        }
    }

    override fun onStart() {
        super.onStart(); InstallState.addListener(listener)
        if (!InstallState.snap.running) getSystemService(android.app.NotificationManager::class.java).cancel(InstallService.DONE_ID)
    }
    override fun onStop() {
        super.onStop(); InstallState.removeListener(listener)
        choiceDialog?.dismiss(); choiceDialog = null; shownPlan = null   // якщо вибір ще чекає, діалог покажеться знову в onStart
    }

    /** Вибір гри та мов (інтерфейс, озвучення) за вмістом архівів. */
    private fun showChoice(plan: Catalog.Plan) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0) }
        val def = Catalog.defaultChoice(plan)
        val sel = plan.games.map { it.dir.lowercase() }.toMutableSet()
        var iface = def.iface
        var voice = def.voice
        val arcCount = (plan.entries.maxOfOrNull { it.arc } ?: -1) + 1
        val info = TextView(this).apply { setPadding(0, pad, 0, 0) }
        var dlg: android.app.AlertDialog? = null
        fun refreshInfo() {
            if (plan.games.isEmpty()) { dlg?.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = true; return }
            val r = Catalog.rules(plan, Catalog.Choice(sel.toSet(), iface, voice))
            info.text = "Буде розпаковано: " + PathUtil.human(Catalog.selectedSizes(plan, r, arcCount).sum())
            dlg?.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = sel.isNotEmpty()
        }
        fun head(t: String) = box.addView(TextView(this).apply { text = t; textSize = 16f; setPadding(0, pad / 2, 0, 0) })
        if (plan.games.size > 1) {
            head("Гра")
            plan.games.forEach { g ->
                box.addView(android.widget.CheckBox(this).apply {
                    text = g.title + " (" + PathUtil.human(g.size) + ", папка " + g.dir + ")"
                    isChecked = true
                    setOnCheckedChangeListener { _, on ->
                        if (on) sel.add(g.dir.lowercase()) else sel.remove(g.dir.lowercase())
                        refreshInfo()
                    }
                })
            }
        }
        fun radios(title: String, keys: List<String>, cur: String?, onPick: (String) -> Unit) {
            head(title)
            val grp = android.widget.RadioGroup(this)
            keys.forEach { k ->
                grp.addView(android.widget.RadioButton(this).apply {
                    id = View.generateViewId()
                    text = Catalog.langTitle(k)
                    isChecked = k == cur
                    setOnClickListener { onPick(k); refreshInfo() }
                })
            }
            box.addView(grp)
        }
        if (plan.ifaceLangs.size > 1) radios(if (plan.games.isEmpty()) "Мова тексту гри" else "Мова інтерфейсу", plan.ifaceLangs, iface) { iface = it }
        if (plan.voiceLangs.size > 1) radios("Мова озвучення", plan.voiceLangs, voice) { voice = it }
        box.addView(info)
        box.addView(TextView(this).apply {
            textSize = 12f; setPadding(0, pad / 2, 0, pad / 2)
            text = if (plan.games.isEmpty()) "Файли інших мов тексту не розпаковуються. Поруч із грою буде створено witcher3_language.txt з рядками для user.settings."
            else "Файли інших мов і невибраної гри не розпаковуються. Поруч із грою буде створено set_language.reg для Winlator."
        })
        dlg = android.app.AlertDialog.Builder(this)
            .setTitle("Що встановити")
            .setView(ScrollView(this).apply { addView(box) })
            .setCancelable(false)
            .setPositiveButton("Продовжити") { _, _ -> InstallState.submitChoice(Catalog.Choice(sel.toSet(), iface, voice)) }
            .setNegativeButton("Скасувати") { _, _ -> InstallService.cancel(this) }
            .show()
        choiceDialog = dlg
        refreshInfo()
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    /** Для прямого доступу до файлів (unarc працює зі шляхами) потрібен «Доступ до всіх файлів». */
    private fun ensureAccessThen(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            toast("Увімкніть «Доступ до всіх файлів» для GameInstaller і поверніться")
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } else action()
    }

    private fun currentDest(): File? {
        val p = destParent ?: return null
        if (directBox.isChecked) return File(p.toString())
        val n = PathUtil.sanitizeDirName(nameEdit.text.toString())
        return File(p, n)
    }

    private fun refresh() {
        val d = currentDest()
        destInfo.text = if (destParent == null) "Не обрано" else "Буде встановлено в: ${d?.path}"
        installBtn.isEnabled = scan != null && (jobsPaths.isNotEmpty() || innoFileCount > 0) && d != null &&
            (directBox.isChecked || nameEdit.text.isNotBlank()) && !InstallState.snap.running
    }

    private class Analysis(
        val title: String, val msg: String, val info: ScriptScan.Info, val paths: List<String>,
        val pwds: List<String>, val setupRel: String, val innoCount: Int,
        val isos: List<File> = emptyList(), val inner: String = "", val srcRoot: File? = null, val direct: Boolean = false,
    )

    /** null якщо це інсталятор Inno, інакше причина відмови з підказкою про тип інсталятора. */
    private fun innoError(b: ByteArray): String? {
        try { InnoHeader.load(b); return null } catch (e: Throwable) {
            val l = String(b, Charsets.ISO_8859_1)
            val kind = when {
                "Nullsoft" in l -> "схоже на NSIS"
                "Inno Setup" in l -> "є напис Inno Setup, але розбір не вдався"
                "InstallShield" in l -> "схоже на InstallShield"
                "WiX" in l || "Windows Installer" in l -> "схоже на MSI/WiX"
                "7-Zip" in l || "7zS" in l -> "схоже на 7-Zip SFX"
                else -> "невідомий тип"
            }
            return "${e.javaClass.simpleName}: ${e.message} ($kind)"
        }
    }

    /** Аналіз одного інсталятора [setupRel] у fs (fs вказує на папку, де він лежить). */
    private fun analyzeFs(fs: SourceFs, setupRel: String, isoFiles: List<File>, inner: String, srcRoot: File?): Analysis {
        Trace.t("analyzeFs $setupRel")
        val h = InnoHeader.load(fs.readHead(setupRel, dev.gameinstaller.install.HEAD_MAX))
        Trace.t("заголовок Inno прочитано: ${h.header.size} байт")
        // повний розбір скрипту потрібен лише інсталяторам із FreeArc (ISArcExtract/ISDone/unarc); GOG та подібні його не мають
        fun has(w: String) = String(h.header, Charsets.ISO_8859_1).contains(w)
        val needScan = listOf("ISArc", "ISDone", "unarc", "SrepInit", "PrecompInit").any { has(it) }
        Trace.t("скрипт: розбір FreeArc ${if (needScan) "потрібен" else "пропущено"}")
        val info = if (needScan) ScriptScan.scan(h.setupId, h.header)
            else ScriptScan.Info(h.setupId, "", "", emptyList(), emptyList(), emptyList(), emptyList())
        Trace.t("scan: архівів ${info.archives.size}")
        val setup = runCatching { InnoFiles.parse(h) }.getOrNull()
        Trace.t("parse: ${setup != null}")
        val inno = setup?.appFiles().orEmpty()
        val ext = setup?.let { ExternalCopier.plan(it) }.orEmpty()
        require(info.archives.isNotEmpty() || inno.isNotEmpty() || ext.isNotEmpty()) {
            "У цьому інсталяторі ($setupRel) немає ні архівів FreeArc, ні файлів, які можна розпаковати."
        }
        val missing = info.archives.filter { !fs.exists(it.file) }
        require(missing.isEmpty()) { "Бракує файлів: " + missing.joinToString { it.file } + if (isoFiles.isNotEmpty()) ". Додайте інший образ?" else "" }
        Trace.t("перевірки пройдено")
        val msg = buildString {
            appendLine(setup?.title?.takeIf { it.isNotBlank() } ?: info.title)
            appendLine("Інсталятор: ${if (inner.isEmpty()) "" else "$inner/"}$setupRel")
            if (isoFiles.isNotEmpty()) appendLine("Образів: ${isoFiles.size} (" + isoFiles.joinToString { it.name } + "); архіви тимчасово копіюються на пристрій")
            if (info.archives.isNotEmpty()) {
                appendLine("Архівів: ${info.archives.size}, разом ${PathUtil.human(info.archives.sumOf { fs.size(it.file) })}")
                info.archives.forEach { appendLine("  ${it.file}  ${PathUtil.human(fs.size(it.file))}") }
            }
            if (inno.isNotEmpty()) appendLine("Файлів у контейнері інсталятора: ${inno.size}")
            if (ext.isNotEmpty()) appendLine("Додаткових файлів з диска: ${ext.size} записів")
            if (info.tools.any { it == "srep" || it == "precomp" })
                append("Примітка: скрипт згадує srep/precomp; дрібні додаткові архіви з ними пропускаються.")
        }
        return Analysis(setup?.title.orEmpty(), msg, info, info.archives.map { it.file }, info.archives.map { it.password },
            setupRel, inno.size + ext.size, isoFiles, inner, srcRoot, direct = setup?.isPack() == true)
    }

    /** Кандидат: де лежить інсталятор. [fs] кореня + шлях усередині. */
    private class Cand(val fs: SourceFs, val rel: String, val inner: String, val srcRoot: File?) {
        val label get() = (if (inner.isEmpty()) "" else "$inner/") + rel
    }

    /** Шукає інсталятори Inno в корені й підпапках першого рівня (там, де вони лежать, наприклад data\cnc3ke.exe). */
    private fun candidates(dirs: List<String>, fsFor: (String) -> SourceFs, rootFile: File?): Pair<List<Cand>, String> {
        val out = ArrayList<Cand>()
        val rep = StringBuilder()
        for (d in dirs) {
            val fs = fsFor(d)
            val r = findInstallerExes(fs, ::innoError)
            r.found.forEach { out.add(Cand(fs, it, d, rootFile?.let { f -> if (d.isEmpty()) f else File(f, d) })) }
            if (r.report.isNotEmpty()) rep.append(if (d.isEmpty()) "корінь: " else "$d: ").append(r.report)
        }
        return out to rep.toString()
    }

    private fun analyze(dir: File): List<Cand> {
        val subs = ArrayList<String>()
        fun walk(d: File, rel: String, depth: Int) {
            if (depth > 4) return
            for (f in d.listFiles().orEmpty().sortedBy { it.name }) {
                if (f.isDirectory) { val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"; subs.add(r); walk(f, r, depth + 1) }
            }
        }
        walk(dir, "", 0)
        val (c, rep) = candidates(listOf("") + subs, { d -> FolderFs(if (d.isEmpty()) dir else File(dir, d)) }, dir)
        if (c.isEmpty()) throw IllegalStateException("У папці інсталятор Inno Setup не знайдено. $rep")
        return c
    }

    private fun analyzeIso(isoFiles: List<File>): List<Cand> {
        val set = IsoSet(isoFiles.map { IsoImage(it) })
        // усі папки, де лежать .exe (інсталятор може бути глибоко, наприклад data/Docs/cnc3ke.exe)
        val subs = set.entries.values.filter { it.name.endsWith(".exe", true) }.map { it.dir }.filter { it.isNotEmpty() }.distinct().sorted()
        val (c, rep) = candidates(listOf("") + subs, { d -> IsoFs(set, d) }, null)
        val udf = set.images.mapNotNull { it.udfNote }.firstOrNull()?.let { ". UDF: $it" } ?: ""
        if (c.isEmpty()) throw IllegalStateException("В образах інсталятор Inno Setup не знайдено. $rep. Усього файлів в образах: ${set.entries.size}; exe: " +
            set.entries.values.filter { it.name.endsWith(".exe", true) }.take(10).joinToString { it.path + " " + (it.size shr 10) + "КБ" } + udf)
        return c
    }

    private fun analyzeSource(dir: File?, isoFiles: List<File> = emptyList()) {
        srcInfo.text = "Аналізую…"
        Trace.reset(); Trace.t("початок аналізу ${dir?.path ?: isoFiles.joinToString { it.name }}")
        thread {
            val cands = try {
                if (isoFiles.isNotEmpty()) analyzeIso(isoFiles) else analyze(dir!!)
            } catch (e: Throwable) {
                Trace.t("ЗАВЕРШЕНО (помилка)")
                runOnUiThread { srcInfo.text = "Помилка: ${e.javaClass.simpleName}: ${e.message}"; scan = null; jobsPaths = emptyList(); innoFileCount = 0; refresh() }
                return@thread
            }
            runOnUiThread {
                if (cands.size == 1) applyCand(cands[0], dir, isoFiles)
                else android.app.AlertDialog.Builder(this)
                    .setTitle("Знайдено кілька інсталяторів")
                    .setItems(cands.map { it.label }.toTypedArray()) { _, i -> applyCand(cands[i], dir, isoFiles) }
                    .setOnCancelListener { srcInfo.text = "Не обрано" }
                    .show()
            }
        }
    }

    private fun applyCand(c: Cand, dir: File?, isoFiles: List<File>) {
        srcInfo.text = "Аналізую…"
        thread {
            val r = try { analyzeFs(c.fs, c.rel, isoFiles, c.inner, c.srcRoot).also { Trace.t("ЗАВЕРШЕНО") } } catch (e: Throwable) {
                Trace.t("ЗАВЕРШЕНО (помилка)")
                runOnUiThread { srcInfo.text = "Помилка: ${e.javaClass.simpleName}: ${e.message}"; scan = null; jobsPaths = emptyList(); innoFileCount = 0; refresh() }
                return@thread
            }
            runOnUiThread {
                srcInfo.text = r.msg
                scan = r.info; srcDir = r.srcRoot ?: dir; setupRel = r.setupRel; isoList = r.isos; isoInner = r.inner; jobsPaths = r.paths; jobsPwds = r.pwds; innoFileCount = r.innoCount
                if (r.direct) directBox.isChecked = true
                if (nameEdit.text.isBlank()) nameEdit.setText(PathUtil.sanitizeDirName(r.title.ifBlank { r.info.defaultDirName }))
                refresh()
            }
        }
    }

    private fun startInstall() {
        val d = currentDest() ?: return
        InstallService.start(this, jobsPaths, jobsPwds, d.path, setupRel, srcDir?.path,
            isoList.map { it.path }.ifEmpty { null }, isoInner)
    }
}
