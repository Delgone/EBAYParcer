import org.openqa.selenium.By
import org.openqa.selenium.JavascriptExecutor
import org.openqa.selenium.WebDriver
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.BlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

class EbayParser(private val driver: WebDriver, private val stop: AtomicBoolean) {

    private val client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    // Если eBay показал капчу - ждём, пока пользователь её решит
    private fun waitIfCaptcha(seconds: Int) {
        if (!driver.title.contains("Pardon Our Interruption")) return
        Log.warning("eBay просит пройти капчу! Ждем $seconds секунд. Решите её в окне браузера...")
        for (i in 0 until seconds) {
            if (!driver.title.contains("Pardon Our Interruption")) break
            Thread.sleep(1000)
        }
    }

    private fun scrollDown(pixels: Int) {
        (driver as JavascriptExecutor).executeScript("window.scrollBy(0, $pixels)")
    }

    // Добавляет ссылку в список, если её там ещё нет. Возвращает true, если добавили
    private fun addLink(href: String?, collected: MutableList<String>, seen: MutableSet<String>): Boolean {
        if (href.isNullOrEmpty()) return false
        val norm = normalizeItemUrl(href) ?: return false
        if (seen.contains(norm)) return false
        seen.add(norm)
        collected.add(norm)
        return true
    }

    // ───────────────────── Сбор ссылок на товары из выдачи ─────────────────────
    fun collectListingLinks(startUrl: String, maxPages: Int): List<String> {
        val collected = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var url: String? = startUrl

        for (pageNo in 1..maxPages) {
            if (stop.get()) break
            val currentUrl = url ?: break
            Log.info("Выдача, страница $pageNo: $currentUrl")

            try {
                driver.get(currentUrl)
                waitIfCaptcha(25)
                Log.info("Заголовок страницы: ${driver.title}")

                // прокручиваем, чтобы подгрузились все товары
                for (i in 0 until 3) {
                    scrollDown(Random.nextInt(600, 1000))
                    sleepRandom(0.4, 0.9)
                }

                var newCount = 0
                val container = driver.findElements(By.cssSelector("ul.srp-results, .str-grid")).firstOrNull()

                if (container != null) {
                    // Идём строго по порядку элементов в сетке
                    for (item in container.findElements(By.xpath("./*"))) {
                        val itemClass = (item.getAttribute("class") ?: "").lowercase()
                        val itemText = item.text.lowercase()

                        // Дошли до блока "результаты по меньшему количеству слов" - дальше не берём
                        if (itemClass.contains("rewrite_start") || itemText.contains("fewer words") ||
                            itemText.contains("меньшему количеству")
                        ) {
                            Log.info("Дошли до блока 'меньше слов / рекомендации'. Пропускаем остаток страницы.")
                            break
                        }

                        // Ищем ссылку (старый дизайн s-item и новый s-card)
                        val linkEl = item.findElements(
                            By.cssSelector("a.s-item__link, a.s-card__link, a[href*='/itm/']")
                        ).firstOrNull()
                        if (linkEl != null && addLink(linkEl.getAttribute("href"), collected, seen)) {
                            newCount++
                        }
                    }
                } else {
                    // Запасной вариант, если контейнер не нашли
                    for (el in driver.findElements(By.cssSelector("a.s-item__link, a.s-card__link"))) {
                        if (addLink(el.getAttribute("href"), collected, seen)) newCount++
                    }
                }

                Log.info("Найдено новых товаров: $newCount (всего ${collected.size})")
                if (newCount == 0) break

                // Ищем кнопку "следующая страница"
                var hasNext = false
                for (sel in NEXT_PAGE_SELECTORS) {
                    val nextBtn = driver.findElements(By.cssSelector(sel)).firstOrNull() ?: continue
                    if (nextBtn.getAttribute("aria-disabled") == "true") {
                        hasNext = true
                        url = null // последняя страница
                        break
                    }
                    val href = nextBtn.getAttribute("href")
                    if (!href.isNullOrEmpty() && !href.startsWith("#")) {
                        url = URI(driver.currentUrl).resolve(href).toString()
                        hasNext = true
                        break
                    }
                }
                if (!hasNext) {
                    url = withPageNumber(startUrl, pageNo + 1)
                }
                sleepRandom(MIN_DELAY, MAX_DELAY)

            } catch (e: Exception) {
                Log.error("Ошибка при обходе выдачи: ${e.message}")
                break
            }
        }
        return collected
    }

    // ───────────────────── Скачивание главных фото ─────────────────────
    fun downloadMainImages(urls: List<String>, rawDir: File, outDir: File, queue: BlockingQueue<File>) {
        rawDir.mkdirs()
        val userAgent = (driver as JavascriptExecutor).executeScript("return navigator.userAgent") as String

        for ((index, url) in urls.withIndex()) {
            if (stop.get()) break
            val itemId = extractId(url)

            // уже обработан - пропускаем
            if (File(outDir, "$itemId.jpg").exists()) continue

            // уже скачан, но не обработан - отправляем на обработку
            val existing = rawDir.listFiles()?.firstOrNull { it.nameWithoutExtension == itemId }
            if (existing != null) {
                queue.put(existing)
                continue
            }

            Log.info("[${index + 1}/${urls.size}] $url (id=$itemId)")

            for (attempt in 1..3) {
                try {
                    driver.get(url)
                    Thread.sleep(Random.nextLong(1000, 2500))
                    waitIfCaptcha(25)
                    scrollDown(Random.nextInt(200, 500))

                    val src = findImageSrc()
                    if (src == null) {
                        Log.warning("Изображение не найдено: $url")
                        break
                    }

                    val hires = upscaleUrl(src)
                    val lastPart = hires.substringBefore("?").substringBefore("#").substringAfterLast("/")
                    val ext = if (lastPart.contains(".")) "." + lastPart.substringAfterLast(".") else ".jpg"
                    val dest = File(rawDir, "$itemId$ext")

                    val request = HttpRequest.newBuilder(URI(hires))
                        .header("User-Agent", userAgent)
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build()
                    val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())

                    if (response.statusCode() == 200) {
                        dest.writeBytes(response.body())
                        Log.info("Сохранено: ${dest.name}")
                        queue.put(dest)
                        break
                    } else {
                        Log.warning("HTTP ${response.statusCode()} для $hires")
                        Thread.sleep(2000)
                    }
                } catch (e: Exception) {
                    Log.warning("Ошибка (попытка $attempt): ${e.message}")
                    Thread.sleep(2000)
                }
            }

            sleepRandom(MIN_DELAY, MAX_DELAY)
        }
    }

    // Ищем адрес главной картинки на странице товара
    private fun findImageSrc(): String? {
        for (sel in IMG_SELECTORS) {
            val img = driver.findElements(By.cssSelector(sel)).firstOrNull() ?: continue
            for (attr in listOf("src", "data-src", "data-zoom-src")) {
                val value = img.getAttribute(attr)
                if (value != null && value.startsWith("http")) return value
            }
        }
        // если не нашли - берём og:image
        val og = driver.findElements(By.cssSelector("meta[property='og:image']")).firstOrNull()
        return og?.getAttribute("content")
    }
}
