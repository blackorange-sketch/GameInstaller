package dev.gameinstaller

import android.Manifest
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.widget.ImageView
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
    private companion object {
        val C_BG = Color.parseColor("#0F1216")
        val C_CARD = Color.parseColor("#1A1F26")
        val C_STROKE = Color.parseColor("#2A323D")
        val C_ACCENT = Color.parseColor("#F0B429")
        val C_TEXT2 = Color.parseColor("#9AA4B2")
    }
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
    private val badges = HashMap<String, TextView>()
    private lateinit var advBox: LinearLayout
    private lateinit var advToggle: TextView
    private lateinit var logToggle: Button
    private var etaStart = 0L
    private var etaLastPct = 0
    private var needBytes = 0L
    private var needExact = false

    private val prefs by lazy { getSharedPreferences("paths", MODE_PRIVATE) }

    /** Початкова папка вибирача: остання обрана (окремо для інсталятора й для призначення). */
    private fun treeStart(path: String?): Uri? {
        if (path.isNullOrEmpty()) return null
        val m = Regex("""^/storage/(emulated/0|[^/]+)/?(.*)$""").find(path) ?: return null
        val vol = if (m.groupValues[1] == "emulated/0") "primary" else m.groupValues[1]
        return Uri.parse("content://com.android.externalstorage.documents/document/" + Uri.encode("$vol:${m.groupValues[2]}"))
    }

    private val pickSrc = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) PathUtil.treeUriToPath(uri)?.let { prefs.edit().putString("src", it).apply(); analyzeSource(File(it)) } ?: toast(L.t("Не вдалося визначити шлях"))
    }
    private val pickDest = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) PathUtil.treeUriToPath(uri)?.let { destParent = it; prefs.edit().putString("dest", it).apply(); refresh() } ?: toast(L.t("Не вдалося визначити шлях"))
    }
    private val pickIso = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val paths = uris.mapNotNull { PathUtil.docUriToPath(it) }
            if (paths.size != uris.size) toast(L.t("Не вдалося визначити шлях до образу. Оберіть файл із пам'яті пристрою (Завантаження, SD)"))
            else analyzeSource(null, paths.map { File(it) })
        }
    }
    private val pickIsoExtract = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val paths = uris.mapNotNull { PathUtil.docUriToPath(it) }
        val d = currentDest()
        if (paths.size != uris.size) toast(L.t("Не вдалося визначити шлях до образу. Оберіть файл із пам'яті пристрою"))
        else if (d == null) toast(L.t("Спочатку оберіть папку призначення й назву папки (крок 2)"))
        else InstallService.extractIsos(this, paths, d.path)
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val listener: (InstallState.Snapshot) -> Unit = { s ->
        phase.text = L.t(s.phase)
        progress.progress = s.percent
        if (s.running) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val now = System.currentTimeMillis()
        if (!s.running || etaStart == 0L || s.percent < etaLastPct - 10) { etaStart = if (s.running) now else 0L }
        etaLastPct = s.percent
        val eta = if (s.running && s.percent in 2..99 && now - etaStart > 15000)
            " · " + (if (L.en) "≈ " else "≈ ") + fmtEta((now - etaStart) * (100 - s.percent) / s.percent) + (if (L.en) " left" else " залишилось") else ""
        overallText.text = if (s.running || s.finished) (if (L.en) "Overall: " else "Загалом: ") + "${s.percent}%" + eta else ""
        if (arcViews.size != s.archives.size) {
            arcBox.removeAllViews(); arcViews.clear()
            s.archives.forEach { a ->
                val t = TextView(this).apply { textSize = 12f; setTextColor(C_TEXT2) }
                val b = bar()
                arcBox.addView(t, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }); arcBox.addView(b, LinearLayout.LayoutParams(-1, dp(6)))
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
        if (s.finished) phase.text = (if (L.en) "Done! Game files in: " else "Готово! Файли гри в: ") + currentDest()?.path
        if (s.error != null && !s.running) {
            phase.text = "${L.t(s.phase)}: ${s.error}"
            if (logScroll.visibility != View.VISIBLE) { logScroll.visibility = View.VISIBLE; logToggle.text = L.t("Сховати журнал") }
        }
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(24)) }

        // шапка: іконка + назва
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_launcher_foreground)
                background = rounded(Color.parseColor("#161B24"), 16)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0)
                addView(TextView(this@MainActivity).apply { text = "GameInstaller"; textSize = 22f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
                addView(TextView(this@MainActivity).apply { text = L.t("Розпаковка ігор із інсталяторів без Winlator"); textSize = 13f; setTextColor(C_TEXT2) })
            })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })

        destParent = prefs.getString("dest", null)?.takeIf { File(it).isDirectory }

        // 1. джерело
        val c1 = card("1", L.t("Інсталятор"), root)
        c1.addView(hint(L.t("Звідки: папка, де лежить Setup.exe (або образ ISO). Нічого не змінюється й не записується туди.")))
        c1.addView(button(L.t("Обрати папку інсталятора"), true) { ensureAccessThen { pickSrc.launch(treeStart(prefs.getString("src", null))) } })
        c1.addView(button(L.t("Або: обрати образ(и) ISO (можна кілька дисків)")) { ensureAccessThen { pickIso.launch(arrayOf("*/*")) } })
        srcInfo = TextView(this).apply { text = L.t("Не обрано"); textSize = 13f; setTextColor(C_TEXT2); setPadding(0, dp(6), 0, 0) }
        c1.addView(srcInfo)

        // 2. призначення
        val c2 = card("2", L.t("Куди встановити"), root)
        c2.addView(hint(L.t("Куди: окрема папка для гри. Обирається незалежно від інсталятора й запам'ятовується.")))
        c2.addView(button(L.t("Обрати папку призначення"), true) { ensureAccessThen { pickDest.launch(treeStart(prefs.getString("dest", null) ?: prefs.getString("src", null)?.substringBeforeLast("/"))) } })
        destInfo = TextView(this).apply { text = L.t("Не обрано"); textSize = 13f; setTextColor(C_TEXT2); setPadding(0, dp(6), 0, dp(6)) }
        c2.addView(destInfo)
        c2.addView(hint(L.t("Назва папки гри")))
        nameEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setTextColor(Color.WHITE)
            background = rounded(Color.parseColor("#11151B"), 10, C_STROKE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) { refresh() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        c2.addView(nameEdit)
        advToggle = TextView(this).apply {
            text = L.t("Додатково") + " ▸"; textSize = 14f; setTextColor(C_ACCENT); setPadding(0, dp(12), 0, dp(4))
            setOnClickListener { setAdvanced(advBox.visibility != View.VISIBLE) }
        }
        c2.addView(advToggle)
        advBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        directBox = android.widget.CheckBox(this).apply {
            text = L.t("Ставити прямо в обрану папку (без підпапки) — для патчів і мовних пакетів")
            textSize = 13f
            setOnCheckedChangeListener { _, _ -> refresh() }
        }
        advBox.addView(directBox)
        advBox.addView(button(L.t("Розпакувати образи ISO в папку (для запуску в Winlator)")) {
            if (destParent == null || (!directBox.isChecked && nameEdit.text.isBlank())) toast(L.t("Спочатку оберіть папку призначення й назву папки (крок 2)"))
            else ensureAccessThen { pickIsoExtract.launch(arrayOf("*/*")) }
        })
        c2.addView(advBox)

        // 3. встановлення
        val c3 = card("3", L.t("Встановлення"), root)
        installBtn = button(L.t("Встановити"), true) { startInstall() }.apply { isEnabled = false }
        c3.addView(installBtn)
        cancelBtn = button(L.t("Скасувати")) {
            android.app.AlertDialog.Builder(this)
                .setMessage(if (L.en) "Cancel the installation? Finished files are kept and skipped next time." else "Скасувати встановлення? Готові файли залишаться й будуть пропущені наступного разу.")
                .setPositiveButton(L.t("Так")) { _, _ -> InstallService.cancel(this) }
                .setNegativeButton(L.t("Ні"), null).show()
        }.apply { visibility = View.GONE }
        c3.addView(cancelBtn)
        overallText = TextView(this).apply { textSize = 14f; setTextColor(Color.WHITE); setPadding(0, dp(8), 0, dp(4)) }
        c3.addView(overallText)
        progress = bar()
        c3.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
        arcBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(4)) }
        c3.addView(arcBox)
        phase = TextView(this).apply { textSize = 14f; setTextColor(Color.WHITE) }
        c3.addView(phase)

        // журнал
        val c4 = card(null, L.t("Журнал"), root)
        logView = TextView(this).apply { textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#C7D0DC")) }
        logView.setTextIsSelectable(true)
        logScroll = ScrollView(this).apply {
            addView(logView)
            background = rounded(Color.parseColor("#0B0E12"), 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            // журнал лежить у зовнішньому ScrollView: без цього він не прокручується пальцем
            setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
        }
        logScroll.visibility = View.GONE
        logToggle = button(L.t("Показати журнал")) {
            val show = logScroll.visibility != View.VISIBLE
            logScroll.visibility = if (show) View.VISIBLE else View.GONE
            logToggle.text = L.t(if (show) "Сховати журнал" else "Показати журнал")
        }
        c4.addView(logToggle)
        c4.addView(logScroll, LinearLayout.LayoutParams(-1, dp(320)).apply { topMargin = dp(8) })
        c4.addView(button(L.t("Копіювати весь журнал")) {
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("GameInstaller log", logView.text))
            android.widget.Toast.makeText(this, L.t("Журнал скопійовано"), android.widget.Toast.LENGTH_SHORT).show()
        })

        setContentView(ScrollView(this).apply { isFillViewport = true; setBackgroundColor(C_BG); addView(root) })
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

    // ---- оформлення ----
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != null) setStroke(dp(1), stroke)
    }
    private fun hint(t: String) = TextView(this).apply { text = t; textSize = 13f; setTextColor(C_TEXT2); setPadding(0, 0, 0, dp(8)) }

    private fun bar() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = ColorStateList.valueOf(C_ACCENT)
        progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#2A323D"))
    }

    private fun button(t: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 15f; stateListAnimator = null
        minHeight = dp(48); minimumHeight = dp(48)
        val on = if (primary) C_ACCENT else Color.parseColor("#262D38")
        val off = Color.parseColor("#1E242D")
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(off, 12))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(if (primary) Color.parseColor("#D49B1A") else Color.parseColor("#323B49"), 12))
            addState(intArrayOf(), rounded(on, 12))
        }
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(Color.parseColor("#6B7482"), if (primary) Color.parseColor("#1A1405") else Color.WHITE)))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    /** Картка кроку: кружечок із номером і заголовок; повертає контейнер для вмісту. */
    private fun card(step: String?, title: String, parent: LinearLayout): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(C_CARD, 18, C_STROKE)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        c.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            if (step != null) addView(TextView(this@MainActivity).apply {
                text = step; gravity = Gravity.CENTER; textSize = 13f; typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#1A1405")); background = rounded(C_ACCENT, 100)
                badges[step] = this
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(10) })
            addView(TextView(this@MainActivity).apply { text = title; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE) })
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        parent.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        return c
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
            head(L.t("Гра"))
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
        if (plan.ifaceLangs.size > 1) radios(if (plan.games.isEmpty()) L.t("Мова тексту гри") else L.t("Мова інтерфейсу"), plan.ifaceLangs, iface) { iface = it }
        if (plan.voiceLangs.size > 1) radios(L.t("Мова озвучення"), plan.voiceLangs, voice) { voice = it }
        box.addView(info)
        box.addView(TextView(this).apply {
            textSize = 12f; setPadding(0, pad / 2, 0, pad / 2)
            text = if (plan.games.isEmpty()) "Файли інших мов тексту не розпаковуються. Поруч із грою буде створено witcher3_language.txt з рядками для user.settings."
            else "Файли інших мов і невибраної гри не розпаковуються. Поруч із грою буде створено set_language.reg для Winlator."
        })
        dlg = android.app.AlertDialog.Builder(this)
            .setTitle(L.t("Що встановити"))
            .setView(ScrollView(this).apply { addView(box) })
            .setCancelable(false)
            .setPositiveButton(L.t("Продовжити")) { _, _ -> InstallState.submitChoice(Catalog.Choice(sel.toSet(), iface, voice)) }
            .setNegativeButton(L.t("Скасувати")) { _, _ -> InstallService.cancel(this) }
            .show()
        choiceDialog = dlg
        refreshInfo()
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    /** Для прямого доступу до файлів (unarc працює зі шляхами) потрібен «Доступ до всіх файлів». */
    private fun ensureAccessThen(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            toast(L.t("Увімкніть «Доступ до всіх файлів» для GameInstaller і поверніться"))
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } else action()
    }

    private fun currentDest(): File? {
        val p = destParent ?: return null
        if (directBox.isChecked) return File(p.toString())
        val n = PathUtil.sanitizeDirName(nameEdit.text.toString())
        return File(p, n)
    }

    /** Вільне місце на найближчій наявній батьківській теці. */
    private fun freeBytes(d: File?): Long {
        var f = d
        while (f != null && !f.exists()) f = f.parentFile
        return try { if (f == null) -1L else android.os.StatFs(f.path).availableBytes } catch (_: Throwable) { -1L }
    }

    /** Назва папки гри: назва з інсталятора, інакше шлях зі скрипту, інакше ім'я папки з інсталятором (не «setup»). */
    private fun pickName(title: String, defDir: String, src: File?, isos: List<File>): String {
        fun ok(t: String): Boolean {
            val x = t.trim().substringAfterLast('\\').substringAfterLast('/')
            return x.length >= 2 && x.any { it.isLetter() } && x.none { it.isISOControl() || it == '\uFFFD' } &&
                x.lowercase() !in setOf("setup", "install", "installer", "start", "game", "app", "{app}")
        }
        if (ok(title)) return title.trim()
        if (ok(defDir)) return defDir.trim().substringAfterLast('\\').substringAfterLast('/')
        val folder = src?.name?.takeIf { ok(it) && it != "0" && it != "emulated" }
        return folder ?: isos.firstOrNull()?.nameWithoutExtension?.takeIf { ok(it) } ?: "Game"
    }

    private fun setAdvanced(open: Boolean) {
        advBox.visibility = if (open) View.VISIBLE else View.GONE
        advToggle.text = L.t("Додатково") + if (open) " ▾" else " ▸"
    }

    private fun fmtEta(ms: Long): String {
        val m = (ms / 60000).toInt()
        return if (m >= 60) "${m / 60} ${if (L.en) "h" else "год"} ${m % 60} ${if (L.en) "min" else "хв"}" else if (m >= 1) "$m ${if (L.en) "min" else "хв"}" else (if (L.en) "< 1 min" else "< 1 хв")
    }

    private fun setStep(n: String, done: Boolean) {
        val b = badges[n] ?: return
        b.text = if (done) "✓" else n
        b.background = rounded(if (done) Color.parseColor("#3DDC84") else C_ACCENT, 100)
    }

    private fun refresh() {
        val d = currentDest()
        val free = if (destParent != null) freeBytes(d) else -1L
        val short = needBytes > 0 && free >= 0 && needBytes > free
        destInfo.text = if (destParent == null) L.t("Не обрано") else {
            (if (L.en) "Will be installed to: " else "Буде встановлено в: ") + d?.path +
                (if (free >= 0) (if (L.en) "\nFree: " else "\nВільно: ") + PathUtil.human(free) else "") +
                (if (needBytes > 0) (if (L.en) " · needed: " else " · потрібно: ") + (if (needExact) "" else "≥ ") + PathUtil.human(needBytes) else "") +
                (if (short) (if (L.en) "\n⚠ Not enough free space" else "\n⚠ Недостатньо вільного місця") else "")
        }
        destInfo.setTextColor(if (short) Color.parseColor("#FF6B6B") else C_TEXT2)
        val hasSrc = scan != null && (jobsPaths.isNotEmpty() || innoFileCount > 0)
        val hasDst = d != null && (directBox.isChecked || nameEdit.text.isNotBlank())
        setStep("1", hasSrc); setStep("2", hasDst); setStep("3", InstallState.snap.finished)
        val running = InstallState.snap.running
        installBtn.text = L.t("Встановити") + if (hasSrc && needBytes > 0 && !running) " (" + (if (needExact) "" else "≥ ") + PathUtil.human(needBytes) + ")" else ""
        installBtn.isEnabled = scan != null && (jobsPaths.isNotEmpty() || innoFileCount > 0) && d != null && !short &&
            (directBox.isChecked || nameEdit.text.isNotBlank()) && !InstallState.snap.running
    }

    private class Analysis(
        val title: String, val msg: String, val info: ScriptScan.Info, val paths: List<String>,
        val pwds: List<String>, val setupRel: String, val innoCount: Int,
        val isos: List<File> = emptyList(), val inner: String = "", val srcRoot: File? = null, val direct: Boolean = false,
        val need: Long = 0, val needExact: Boolean = false,
    )

    /** null якщо це інсталятор Inno, інакше причина відмови з підказкою про тип інсталятора. */
    private fun innoError(b: ByteArray): String? {
        try { InnoHeader.load(b); return null } catch (e: Throwable) {
            val l = String(b, Charsets.ISO_8859_1)
            if ("Smart Install Maker" in l) return null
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
        dev.gameinstaller.sim.Sim.open(fs, setupRel)?.let { sim ->
            val title = sim.title
            val msg = "Smart Install Maker: ${File(setupRel).name}\nТомів: ${sim.volumes.size} (" + sim.volumes.joinToString { it.name } + "), разом ${PathUtil.human(sim.total)}\nФайлів у таблиці: ${sim.paths.count { it.isNotEmpty() }}"
            return Analysis(title, msg, ScriptScan.Info("", "", "", emptyList(), emptyList(), emptyList(), emptyList()), emptyList(), emptyList(),
                setupRel, sim.paths.size, isoFiles, inner, srcRoot, direct = false, need = sim.contentLen, needExact = false)
        }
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
            setupRel, inno.size + ext.size, isoFiles, inner, srcRoot, direct = setup?.isPack() == true,
            need = inno.sumOf { it.second.size } + info.archives.sumOf { fs.size(it.file) }, needExact = info.archives.isEmpty())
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
        srcInfo.text = L.t("Аналізую…")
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
                    .setTitle(L.t("Знайдено кілька інсталяторів"))
                    .setItems(cands.map { it.label }.toTypedArray()) { _, i -> applyCand(cands[i], dir, isoFiles) }
                    .setOnCancelListener { srcInfo.text = L.t("Не обрано") }
                    .show()
            }
        }
    }

    private fun applyCand(c: Cand, dir: File?, isoFiles: List<File>) {
        srcInfo.text = L.t("Аналізую…")
        thread {
            val r = try { analyzeFs(c.fs, c.rel, isoFiles, c.inner, c.srcRoot).also { Trace.t("ЗАВЕРШЕНО") } } catch (e: Throwable) {
                Trace.t("ЗАВЕРШЕНО (помилка)")
                runOnUiThread { srcInfo.text = "Помилка: ${e.javaClass.simpleName}: ${e.message}"; scan = null; jobsPaths = emptyList(); innoFileCount = 0; refresh() }
                return@thread
            }
            runOnUiThread {
                srcInfo.text = r.msg
                scan = r.info; srcDir = r.srcRoot ?: dir; setupRel = r.setupRel; isoList = r.isos; isoInner = r.inner; jobsPaths = r.paths; jobsPwds = r.pwds; innoFileCount = r.innoCount; needBytes = r.need; needExact = r.needExact
                if (r.direct) { directBox.isChecked = true; setAdvanced(true) }
                if (nameEdit.text.isBlank()) nameEdit.setText(PathUtil.sanitizeDirName(pickName(r.title, r.info.defaultDirName, r.srcRoot ?: dir, r.isos)))
                refresh()
            }
        }
    }

    private fun startInstall() {
        val d = currentDest() ?: return
        val src = srcDir?.canonicalPath
        val dc = try { d.canonicalPath } catch (_: Throwable) { d.path }
        val roots = Regex("""^/storage/(emulated/0|[^/]+)/?$""")
        when {
            roots.matches(dc) -> { toast(if (L.en) "Do not install into the storage root: pick or create a game folder" else "Не встановлюйте в корінь сховища: оберіть або створіть папку гри"); return }
            src != null && (dc == src || src.startsWith("$dc/")) -> {
                toast(if (L.en) "The destination must not be the installer folder or contain it" else "Папка призначення не може бути папкою інсталятора або містити її"); return
            }
            dc.contains("/Android/data") || dc.contains("/Android/obb") -> { toast(if (L.en) "Android/data and Android/obb are not accessible. Choose another folder" else "Android/data й Android/obb недоступні. Оберіть іншу папку"); return }
        }
        fun go() = InstallService.start(this, jobsPaths, jobsPwds, d.path, setupRel, srcDir?.path,
            isoList.map { it.path }.ifEmpty { null }, isoInner)
        if (d.isDirectory && (d.list()?.isNotEmpty() == true)) {
            android.app.AlertDialog.Builder(this)
                .setTitle(if (L.en) "Folder is not empty" else "Папка не порожня")
                .setMessage(if (L.en) "Existing files with the same size are skipped (this also resumes an interrupted install); others are overwritten. Continue?"
                    else "Наявні файли з однаковим розміром пропускаються (так можна продовжити перерване встановлення), решта перезаписується. Продовжити?")
                .setPositiveButton(L.t("Продовжити")) { _, _ -> go() }
                .setNegativeButton(L.t("Скасувати"), null)
                .show()
        } else go()
    }
}
