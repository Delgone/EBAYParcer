import org.openqa.selenium.PageLoadStrategy
import org.openqa.selenium.chrome.ChromeDriver
import org.openqa.selenium.chrome.ChromeOptions
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.io.File
import java.time.Duration
import java.util.Properties
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.*
import kotlin.concurrent.thread

// ───────────────────────── Сохранение настроек ─────────────────────────
fun settingsFile(): File {
    val base = System.getenv("APPDATA") ?: System.getProperty("user.home")
    return File(base, "$APP_NAME/settings.properties")
}

fun loadSettings(): Properties {
    val props = Properties()
    try {
        val f = settingsFile()
        if (f.exists()) f.reader(Charsets.UTF_8).use { props.load(it) }
    } catch (e: Exception) {
        // не получилось - работаем с настройками по умолчанию
    }
    return props
}

fun saveSettings(props: Properties) {
    try {
        val f = settingsFile()
        f.parentFile.mkdirs()
        f.writer(Charsets.UTF_8).use { props.store(it, null) }
    } catch (e: Exception) {
        // настройки не критичны, игнорируем
    }
}

// ───────────────────────────── Оркестратор ─────────────────────────────
fun runPipeline(
    urlsFile: File, saveDir: File, maxPages: Int,
    showBrowser: Boolean, locPref: String?, stop: AtomicBoolean
) {
    val rawDir = File(saveDir, "raw")
    val outDir = File(saveDir, "processed")

    val entries = readUrls(urlsFile)
    if (entries.isEmpty()) {
        Log.error("В файле нет ссылок")
        return
    }
    Log.info("Прочитано ссылок: ${entries.size}")

    val itemUrls = LinkedHashSet<String>() // сохраняет порядок и убирает дубли
    val queue = LinkedBlockingQueue<File>()
    val worker = thread { processWorker(queue, outDir) }

    val options = ChromeOptions()
    if (!showBrowser) options.addArguments("--headless=new")
    options.addArguments("--log-level=3", "--disable-blink-features=AutomationControlled")
    options.setPageLoadStrategy(PageLoadStrategy.EAGER)

    var driver: ChromeDriver? = null
    try {
        val d = ChromeDriver(options)
        driver = d
        d.manage().timeouts().pageLoadTimeout(Duration.ofSeconds(45))
        val parser = EbayParser(d, stop)

        for (rawEntry in entries) {
            if (stop.get()) break
            var entry = rawEntry
            when (classifyUrl(entry)) {
                "search" -> {
                    entry = applyLocation(entry, locPref)
                    Log.info("Выдача: $entry")
                    itemUrls.addAll(parser.collectListingLinks(entry, maxPages))
                }
                "item" -> itemUrls.add(normalizeItemUrl(entry) ?: entry)
                else -> itemUrls.add(entry)
            }
        }

        Log.info("Итого товаров к загрузке: ${itemUrls.size}")
        parser.downloadMainImages(itemUrls.toList(), rawDir, outDir, queue)
    } finally {
        driver?.quit()
        if (queue.size > 0) Log.info("Дообрабатываю фото: ${queue.size}")
        queue.put(STOP_MARK)
        worker.join()
        Log.info("Завершено. Результаты: $outDir")
    }
}

// ───────────────────────────── GUI ─────────────────────────────
class MainWindow : JFrame("eBay Image Pipeline") {

    private var urlsFile: File? = null
    private var saveDir: File? = null
    private val stopFlag = AtomicBoolean(false)
    private var worker: Thread? = null

    private val lblFile = JLabel("не выбран")
    private val lblDir = JLabel("не выбрана")
    private val spinPages = JSpinner(SpinnerNumberModel(DEFAULT_MAX_PAGES, 1, 500, 1))
    private val chkBrowser = JCheckBox("Показывать окно браузера (для капчи)", true)
    private val comboLoc = JComboBox(LOCATION_MODES.keys.toTypedArray())
    private val btnStart = JButton("СТАРТ")
    private val btnStop = JButton("СТОП")
    private val logBox = JTextArea()

    init {
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        setSize(820, 640)
        minimumSize = Dimension(640, 460)
        setLocationRelativeTo(null)

        buildUi()
        restoreSettings()

        // выводим логи в окно (из любого потока)
        Log.listener = { line ->
            SwingUtilities.invokeLater {
                logBox.append(line + "\n")
                logBox.caretPosition = logBox.document.length
            }
        }

        addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosing(e: java.awt.event.WindowEvent?) {
                onClose()
            }
        })
    }

    private fun buildUi() {
        comboLoc.selectedIndex = 1 // по умолчанию "Весь мир"

        val btnFile = JButton("Выбрать файл со ссылками")
        btnFile.addActionListener { chooseFile() }
        val btnDir = JButton("Выбрать папку для сохранения")
        btnDir.addActionListener { chooseDir() }
        btnStart.addActionListener { start() }
        btnStop.addActionListener { stop() }
        btnStop.isEnabled = false

        val rowFile = JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(btnFile); add(lblFile) }
        val rowDir = JPanel(FlowLayout(FlowLayout.LEFT)).apply { add(btnDir); add(lblDir) }
        val rowOpts = JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(JLabel("Макс. страниц выдачи:")); add(spinPages); add(chkBrowser)
        }
        val rowLoc = JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(JLabel("Расположение в выдаче:")); add(comboLoc)
        }
        val rowBtns = JPanel(java.awt.GridLayout(1, 2, 10, 0)).apply { add(btnStart); add(btnStop) }

        val top = JPanel()
        top.layout = BoxLayout(top, BoxLayout.Y_AXIS)
        top.add(rowFile)
        top.add(rowDir)
        top.add(rowOpts)
        top.add(rowLoc)
        top.add(rowBtns)

        logBox.isEditable = false
        logBox.lineWrap = true
        logBox.font = Font("Consolas", Font.PLAIN, 12)

        layout = BorderLayout(10, 10)
        add(top, BorderLayout.NORTH)
        add(JScrollPane(logBox), BorderLayout.CENTER)
    }

    private fun restoreSettings() {
        val s = loadSettings()
        val f = s.getProperty("urls_file", "")
        val d = s.getProperty("save_dir", "")
        if (f.isNotEmpty() && File(f).isFile) setFile(File(f))
        if (d.isNotEmpty() && File(d).isDirectory) setDir(File(d))
        spinPages.value = s.getProperty("max_pages", "$DEFAULT_MAX_PAGES").toIntOrNull() ?: DEFAULT_MAX_PAGES
        chkBrowser.isSelected = s.getProperty("show_browser", "true").toBoolean()
        val mode = s.getProperty("loc_mode")
        if (mode != null && LOCATION_MODES.containsKey(mode)) comboLoc.selectedItem = mode
    }

    private fun saveCurrentSettings() {
        val s = Properties()
        s.setProperty("urls_file", urlsFile?.absolutePath ?: "")
        s.setProperty("save_dir", saveDir?.absolutePath ?: "")
        s.setProperty("max_pages", (spinPages.value as Int).toString())
        s.setProperty("show_browser", chkBrowser.isSelected.toString())
        s.setProperty("loc_mode", comboLoc.selectedItem as String)
        saveSettings(s)
    }

    private fun setFile(f: File) {
        urlsFile = f
        lblFile.text = f.absolutePath
    }

    private fun setDir(d: File) {
        saveDir = d
        lblDir.text = d.absolutePath
    }

    private fun chooseFile() {
        val chooser = JFileChooser(urlsFile?.parentFile)
        chooser.dialogTitle = "Файл со ссылками"
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            setFile(chooser.selectedFile)
            saveCurrentSettings()
        }
    }

    private fun chooseDir() {
        val chooser = JFileChooser(saveDir)
        chooser.dialogTitle = "Папка для сохранения"
        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            setDir(chooser.selectedFile)
            saveCurrentSettings()
        }
    }

    private fun start() {
        val file = urlsFile
        val dir = saveDir
        if (file == null || dir == null) {
            JOptionPane.showMessageDialog(this, "Выберите файл и папку.", "Внимание", JOptionPane.WARNING_MESSAGE)
            return
        }
        saveCurrentSettings()
        stopFlag.set(false)
        btnStart.isEnabled = false
        btnStop.isEnabled = true

        val maxPages = spinPages.value as Int
        val showBrowser = chkBrowser.isSelected
        val locPref = LOCATION_MODES[comboLoc.selectedItem as String]

        worker = thread {
            try {
                runPipeline(file, dir, maxPages, showBrowser, locPref, stopFlag)
            } catch (e: Exception) {
                Log.error("Критическая ошибка: ${e.message}")
            } finally {
                SwingUtilities.invokeLater {
                    btnStart.isEnabled = true
                    btnStop.isEnabled = false
                }
            }
        }
    }

    private fun stop() {
        stopFlag.set(true)
        Log.warning("Остановка...")
        btnStop.isEnabled = false
    }

    private fun onClose() {
        if (worker?.isAlive == true) {
            val answer = JOptionPane.showConfirmDialog(this, "Прервать работу?", "Выход", JOptionPane.YES_NO_OPTION)
            if (answer != JOptionPane.YES_OPTION) return
            stopFlag.set(true)
        }
        saveCurrentSettings()
        dispose() // поток worker не daemon, поэтому он спокойно закроет браузер и завершится
    }
}

fun main() {
    SwingUtilities.invokeLater {
        MainWindow().isVisible = true
    }
}
