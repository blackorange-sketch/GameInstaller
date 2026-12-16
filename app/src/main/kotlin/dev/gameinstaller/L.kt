package dev.gameinstaller

import java.util.Locale

/** Мінімальна локалізація: тексти в коді українські; для інших мов (крім uk/ru/be) показуємо англійські за словником. */
object L {
    val en: Boolean = Locale.getDefault().language !in setOf("uk", "ru", "be")

    fun t(ua: String): String = if (en) (EN[ua] ?: ua) else ua

    private val EN = mapOf(
        "Не вдалося визначити шлях" to "Could not resolve the path",
        "Не вдалося визначити шлях до образу. Оберіть файл із пам'яті пристрою (Завантаження, SD)" to "Could not resolve the image path. Pick a file from device storage (Downloads, SD)",
        "Не вдалося визначити шлях до образу. Оберіть файл із пам'яті пристрою" to "Could not resolve the image path. Pick a file from device storage",
        "Спочатку оберіть папку призначення й назву папки (крок 2)" to "Pick the destination folder and a game folder name first (step 2)",
        "Розпаковка ігор із інсталяторів без Winlator" to "Unpack game installers without Winlator",
        "Інсталятор" to "Installer",
        "Звідки: папка, де лежить Setup.exe (або образ ISO). Нічого не змінюється й не записується туди." to "From: the folder with Setup.exe (or an ISO image). Nothing is changed or written there.",
        "Обрати папку інсталятора" to "Choose installer folder",
        "Або: обрати образ(и) ISO (можна кілька дисків)" to "Or: choose ISO image(s) (several discs allowed)",
        "Не обрано" to "Not selected",
        "Куди встановити" to "Install to",
        "Куди: окрема папка для гри. Обирається незалежно від інсталятора й запам'ятовується." to "To: a separate folder for the game. Chosen independently of the installer and remembered.",
        "Обрати папку призначення" to "Choose destination folder",
        "Назва папки гри" to "Game folder name",
        "Ставити прямо в обрану папку (без підпапки) — для патчів і мовних пакетів" to "Install straight into the chosen folder (no subfolder) — for patches and language packs",
        "Розпакувати образи ISO в папку (для запуску в Winlator)" to "Extract ISO images into the folder (to run in Winlator)",
        "Встановлення" to "Installation",
        "Встановити" to "Install",
        "Скасувати" to "Cancel",
        "Журнал" to "Log",
        "Копіювати весь журнал" to "Copy the whole log",
        "Журнал скопійовано" to "Log copied",
        "Мова тексту гри" to "Game text language",
        "Мова інтерфейсу" to "Interface language",
        "Мова озвучення" to "Voice language",
        "Що встановити" to "What to install",
        "Продовжити" to "Continue",
        "Гра" to "Game",
        "Додатково" to "Advanced",
        "Показати журнал" to "Show log",
        "Сховати журнал" to "Hide log",
        "Так" to "Yes",
        "Ні" to "No",
        "Увімкніть «Доступ до всіх файлів» для GameInstaller і поверніться" to "Enable “All files access” for GameInstaller and come back",
        "Знайдено кілька інсталяторів" to "Several installers found",
        "Аналізую…" to "Analyzing…",
        // фази
        "Підготовка…" to "Preparing…",
        "Готово" to "Done",
        "Скасовано" to "Cancelled",
        "Помилка" to "Error",
        "Перевіряю файли…" to "Verifying files…",
        "Складаю файли гри…" to "Assembling game files…",
        "Файли з інсталятора…" to "Installer files…",
        "Читаю каталог Smart Install Maker…" to "Reading the Smart Install Maker catalog…",
        "Розпаковую Smart Install Maker…" to "Extracting Smart Install Maker…",
        "Шукаю пароль архівів…" to "Looking for the archive password…",
    )
}
