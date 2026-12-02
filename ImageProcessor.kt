import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.util.concurrent.BlockingQueue
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

// Специальный "файл-сигнал", что работа закончена
val STOP_MARK = File("__stop__")

object ImageProcessor {

    // Убираем фон через консольную утилиту rembg (pip install "rembg[cli]")
    fun removeBackground(src: File, cutPng: File) {
        val process = ProcessBuilder("rembg", "i", "-m", "u2net", src.absolutePath, cutPng.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (code != 0) {
            throw RuntimeException("rembg завершился с кодом $code: ${output.takeLast(200)}")
        }
    }

    // Обрезаем по объекту, масштабируем и кладём на белый холст 2000x2000
    fun placeOnCanvas(cutPng: File, dst: File) {
        val cut = ImageIO.read(cutPng) ?: throw RuntimeException("Не удалось прочитать картинку")

        // ищем границы объекта (пиксели, где альфа больше 10)
        var minX = cut.width
        var minY = cut.height
        var maxX = -1
        var maxY = -1
        for (y in 0 until cut.height) {
            for (x in 0 until cut.width) {
                val alpha = cut.getRGB(x, y) ushr 24
                if (alpha > 10) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) throw RuntimeException("Объект не найден")

        val cropped = cut.getSubimage(minX, minY, maxX - minX + 1, maxY - minY + 1)

        val target = (CANVAS_SIZE * OBJECT_RATIO).toInt()
        val scale = target.toDouble() / maxOf(cropped.width, cropped.height)
        val newW = maxOf(1, Math.round(cropped.width * scale).toInt())
        val newH = maxOf(1, Math.round(cropped.height * scale).toInt())

        val canvas = BufferedImage(CANVAS_SIZE, CANVAS_SIZE, BufferedImage.TYPE_INT_RGB)
        val g = canvas.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, CANVAS_SIZE, CANVAS_SIZE)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.drawImage(cropped, (CANVAS_SIZE - newW) / 2, (CANVAS_SIZE - newH) / 2, newW, newH, null)
        g.dispose()

        saveJpeg(canvas, dst)
    }

    private fun saveJpeg(image: BufferedImage, dst: File) {
        dst.parentFile.mkdirs()
        val writer = ImageIO.getImageWritersByFormatName("jpg").next()
        val param = writer.defaultWriteParam
        param.compressionMode = ImageWriteParam.MODE_EXPLICIT
        param.compressionQuality = JPEG_QUALITY
        ImageIO.createImageOutputStream(dst).use { out ->
            writer.output = out
            writer.write(null, IIOImage(image, null, null), param)
        }
        writer.dispose()
    }
}

// Проверяем, что rembg вообще установлен
private fun rembgAvailable(): Boolean {
    return try {
        val p = ProcessBuilder("rembg", "--help").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor()
        true
    } catch (e: IOException) {
        false
    }
}

// Работает в отдельном потоке: берёт скачанные фото из очереди и обрабатывает
fun processWorker(queue: BlockingQueue<File>, outDir: File) {
    outDir.mkdirs()
    var modelFailed = false
    var rembgChecked = false

    while (true) {
        val item = queue.take()
        if (item === STOP_MARK) break
        if (modelFailed) continue

        // проверяем rembg один раз, при первой картинке
        if (!rembgChecked) {
            rembgChecked = true
            if (!rembgAvailable()) {
                Log.error("Ошибка rembg: команда 'rembg' не найдена. Установите: pip install \"rembg[cli]\"")
                modelFailed = true
                continue
            }
        }

        val dst = File(outDir, "${item.nameWithoutExtension}.jpg")
        val cut = File.createTempFile("cut_", ".png")
        try {
            ImageProcessor.removeBackground(item, cut)
            ImageProcessor.placeOnCanvas(cut, dst)
            Log.info("Готово: ${dst.name}")
        } catch (e: Exception) {
            Log.error("Не удалось обработать ${item.name}: ${e.message}")
        } finally {
            cut.delete()
        }
    }
}
