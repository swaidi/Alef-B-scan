package app.screentextcopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File

/**
 * Offline text recognition with Tesseract.
 * The whole screen is read with the fast models (twice: normal and adaptive thresholding,
 * so light text on gradients is found too); the high-accuracy models re-read only what the
 * user taps or selects.
 */
object OcrEngine {
    private const val MIN_CONFIDENCE = 45f
    private const val MIN_CONFIDENCE_RTL = 30f
    private const val FAST_PREFIX = "fast_"

    private var bestApi: TessBaseAPI? = null
    private var bestLanguages: String? = null
    private var fastApi: TessBaseAPI? = null
    private var fastLanguages: String? = null

    private fun dataDir(context: Context) = File(context.filesDir, "tesseract")

    /** One recognized word with its confidence (0–100). */
    private class Scored(val word: Word, val conf: Float, val pass: Int)

    /** Copies the model files from the APK to app storage (once per app version). */
    private fun ensureModels(context: Context) {
        val tessdata = File(dataDir(context), "tessdata")
        tessdata.mkdirs()
        val marker = File(tessdata, ".version")
        val version = BuildConfig.VERSION_CODE.toString()
        if (marker.exists() && marker.readText() == version) return

        val names = context.assets.list("tessdata") ?: emptyArray()
        for (name in names) {
            if (!name.endsWith(".traineddata")) continue
            context.assets.open("tessdata/$name").use { input ->
                File(tessdata, name).outputStream().use { output -> input.copyTo(output) }
            }
        }
        marker.writeText(version)
    }

    private fun open(context: Context, languages: String): TessBaseAPI {
        val tess = TessBaseAPI()
        if (!tess.init(dataDir(context).absolutePath, languages, TessBaseAPI.OEM_LSTM_ONLY)) {
            tess.recycle()
            throw IllegalStateException("Text recognition models could not be loaded ($languages)")
        }
        tess.setVariable("preserve_interword_spaces", "1")
        return tess
    }

    /** High-accuracy engine (tap re-scan and careful re-read). */
    @Synchronized
    private fun best(context: Context): TessBaseAPI {
        val app = context.applicationContext
        ensureModels(app)
        val languages = Prefs.ocrLanguages(app)
        bestApi?.let { if (bestLanguages == languages) return it }
        bestApi?.recycle()
        bestApi = null
        val tess = open(app, languages)
        bestApi = tess
        bestLanguages = languages
        return tess
    }

    /** Fast engine for the whole-screen read; falls back to the high-accuracy one if missing. */
    @Synchronized
    private fun fast(context: Context): TessBaseAPI {
        val app = context.applicationContext
        ensureModels(app)
        val base = Prefs.ocrLanguages(app)
        val parts = base.split('+')
        val tessdata = File(dataDir(app), "tessdata")
        if (parts.any { !File(tessdata, "$FAST_PREFIX$it.traineddata").exists() }) return best(app)
        val languages = parts.joinToString("+") { "$FAST_PREFIX$it" }
        fastApi?.let { if (fastLanguages == languages) return it }
        fastApi?.recycle()
        fastApi = null
        val tess = open(app, languages)
        fastApi = tess
        fastLanguages = languages
        return tess
    }

    /** Stops a running recognition (for example when the capture screen closes). */
    fun stop() {
        try {
            fastApi?.stop()
            bestApi?.stop()
        } catch (_: Exception) {
        }
    }

    /**
     * Finds words in the screenshot with their positions.
     * Areas already covered by directly read text are blanked first, so they are
     * not recognized twice and the engine has less to process.
     */
    fun recognizeWords(context: Context, screenshot: Bitmap, skip: List<RectF>): List<Word> {
        val prepared = screenshot.copy(Bitmap.Config.ARGB_8888, true)
        if (skip.isNotEmpty()) {
            val canvas = Canvas(prepared)
            val paint = Paint().apply { color = Color.WHITE }
            for (r in skip) {
                canvas.drawRect(r.left - 3, r.top - 3, r.right + 3, r.bottom + 3, paint)
            }
        }

        val scored = ArrayList<Scored>()
        val times = LongArray(2)
        synchronized(this) {
            val tess = fast(context)
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            // Pass 1: global threshold (clean text on plain backgrounds).
            // Pass 2: adaptive (Sauvola) threshold, which finds light or thin text on gradients and photos.
            for ((pass, method) in listOf("0", "2").withIndex()) {
                val t0 = SystemClock.elapsedRealtime()
                tess.setVariable("thresholding_method", method)
                tess.setImage(prepared)
                tess.getUTF8Text() // runs recognition
                scored += collect(tess, 1f, 0f, 0f, MIN_CONFIDENCE, MIN_CONFIDENCE_RTL, pass)
                tess.clear()
                times[pass] = SystemClock.elapsedRealtime() - t0
            }
            tess.setVariable("thresholding_method", "0")
        }
        prepared.recycle()
        val merged = mergePasses(scored)
        AppLog.i(
            "image passes: normal ${scored.count { it.pass == 0 }} words in ${times[0]} ms, " +
                "adaptive ${scored.count { it.pass == 1 }} words in ${times[1]} ms, kept ${merged.size} " +
                "(${if (fastApi != null) "fast" else "high-accuracy"} models)"
        )
        return merged
    }

    /**
     * Focused second look at one strip of the screen (used when a tap finds no word).
     * The strip is enlarged and scanned for scattered words with the high-accuracy models.
     */
    fun recognizeRegion(context: Context, screenshot: Bitmap, region: Rect): List<Word> {
        val r = Rect(region)
        if (!r.intersect(0, 0, screenshot.width, screenshot.height) || r.width() < 4 || r.height() < 4) {
            return emptyList()
        }
        val scale = if (r.height() < 120) 3f else 2f
        val crop = Bitmap.createBitmap(screenshot, r.left, r.top, r.width(), r.height())
        val big = Bitmap.createScaledBitmap(crop, (r.width() * scale).toInt(), (r.height() * scale).toInt(), true)
        if (crop !== screenshot && crop !== big) crop.recycle()

        val scored = ArrayList<Scored>()
        synchronized(this) {
            val tess = best(context)
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
            for ((pass, method) in listOf("0", "2").withIndex()) {
                tess.setVariable("thresholding_method", method)
                tess.setImage(big)
                tess.getUTF8Text()
                scored += collect(tess, scale, r.left.toFloat(), r.top.toFloat(), 30f, 20f, pass)
                tess.clear()
            }
            tess.setVariable("thresholding_method", "0")
        }
        big.recycle()
        return mergePasses(scored)
    }

    /**
     * Careful re-read of one selected line before it is copied.
     * The crop is enlarged so letters are about 64 px tall, given a white margin, and read
     * as is and with light/dark inverted; the more confident reading wins.
     * Returns the text and its confidence (0–100), or null if nothing was read.
     */
    fun rereadLine(context: Context, screenshot: Bitmap, region: Rect): Pair<String, Int>? {
        val r = Rect(region)
        if (!r.intersect(0, 0, screenshot.width, screenshot.height) || r.width() < 4 || r.height() < 4) {
            return null
        }
        val crop = Bitmap.createBitmap(screenshot, r.left, r.top, r.width(), r.height())
        val scale = (64f / r.height()).coerceIn(1f, 4f)
        val variants = listOf(prepareLine(crop, scale, invert = false), prepareLine(crop, scale, invert = true))
        if (crop !== screenshot) crop.recycle()

        var winner: Pair<String, Int>? = null
        synchronized(this) {
            val tess = best(context)
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_LINE)
            for (v in variants) {
                tess.setImage(v)
                val text = cleanLineText(tess.getUTF8Text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty())
                val conf = tess.meanConfidence()
                tess.clear()
                if (text.isNotEmpty() && (winner == null || conf > winner!!.second)) winner = text to conf
            }
        }
        variants.forEach { it.recycle() }
        return winner
    }

    // ---------- Script clean-up ----------

    private fun isArabicChar(ch: Char): Boolean = Character.UnicodeBlock.of(ch).let {
        it == Character.UnicodeBlock.ARABIC || it == Character.UnicodeBlock.ARABIC_SUPPLEMENT ||
            it == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A ||
            it == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B
    }

    private fun isLatinChar(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z' ||
        (ch.isLetter() && Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.LATIN_1_SUPPLEMENT)

    /** Counts of (Arabic, Latin) characters in [s]. */
    private fun scripts(s: String): Pair<Int, Int> {
        var ar = 0
        var la = 0
        for (ch in s) {
            if (isArabicChar(ch)) ar++ else if (isLatinChar(ch)) la++
        }
        return ar to la
    }

    /**
     * Removes stray characters of the other script from a re-read line that is clearly
     * English (or clearly Arabic), such as "١" or "ظ" inside an English title.
     */
    private fun cleanLineText(text: String): String {
        val (ar, la) = scripts(text)
        val total = ar + la
        if (total < 4) return text
        val out = when {
            la >= total * 0.85f -> text.filterNot { isArabicChar(it) }
            ar >= total * 0.85f -> text.filterNot { isLatinChar(it) }
            else -> return text
        }
        return out.replace(Regex("\\s+"), " ").trim()
    }

    // ---------- Merging ----------

    private fun overlapOfSmaller(a: RectF, b: RectF): Float {
        val i = RectF()
        if (!i.setIntersect(a, b)) return 0f
        val small = minOf(a.width() * a.height(), b.width() * b.height())
        return if (small <= 0f) 1f else i.width() * i.height() / small
    }

    private fun sameRow(a: RectF, b: RectF): Boolean {
        val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        return overlap > 0.5f * minOf(a.height(), b.height())
    }

    /**
     * Combines the words of both passes: where two words cover the same spot, the more
     * confident one wins. Rows built from both passes get one line id and are put in
     * reading order; stray symbols and other-script fragments are dropped.
     */
    private fun mergePasses(all: List<Scored>): List<Word> {
        val kept = ArrayList<Scored>()
        for (s in all.sortedByDescending { it.conf }) {
            if (kept.none { overlapOfSmaller(it.word.box, s.word.box) > 0.4f }) kept.add(s)
        }

        // Group kept words into visual rows.
        val rows = ArrayList<MutableList<Scored>>()
        for (s in kept.sortedBy { it.word.box.top }) {
            val row = rows.firstOrNull { r ->
                r.any { o ->
                    sameRow(o.word.box, s.word.box) &&
                        maxOf(o.word.box.left, s.word.box.left) - minOf(o.word.box.right, s.word.box.right) <
                        3f * maxOf(o.word.box.height(), s.word.box.height())
                }
            }
            if (row != null) row.add(s) else rows.add(arrayListOf(s))
        }

        val out = ArrayList<Word>()
        for (row in rows) {
            val clean = cleanRow(row)
            if (clean.isEmpty()) continue
            val lineIds = clean.map { it.word.line }.distinct()
            if (lineIds.size == 1) {
                // One pass, one line: keep the engine's own (logical) order.
                clean.sortedBy { all.indexOf(it) }.forEach { out.add(it.word) }
            } else {
                val (ar, la) = scripts(clean.joinToString("") { it.word.text })
                val rtl = ar > la
                val line = LineIds.newId()
                val para = clean.maxByOrNull { it.conf }!!.word.para
                val ordered = if (rtl) clean.sortedByDescending { it.word.box.left } else clean.sortedBy { it.word.box.left }
                ordered.forEach { s ->
                    val w = s.word
                    out.add(Word(w.text, w.box, line, para, fromImage = true))
                }
            }
        }
        return out
    }

    /** Drops lone low-confidence symbols, and short or doubtful words in the minority script of the row. */
    private fun cleanRow(row: List<Scored>): List<Scored> {
        val (ar, la) = scripts(row.joinToString("") { it.word.text })
        val total = ar + la
        val dominant = when {
            total >= 4 && la >= total * 0.7f -> 'L'
            total >= 4 && ar >= total * 0.7f -> 'A'
            else -> ' '
        }
        return row.filter { s ->
            val t = s.word.text
            val (wa, wl) = scripts(t)
            val letters = t.count { it.isLetterOrDigit() }
            when {
                letters == 0 -> s.conf >= 75f
                dominant == 'L' && wa > 0 && wl == 0 -> letters > 2 && s.conf >= 60f
                dominant == 'A' && wl > 0 && wa == 0 -> letters > 2 && s.conf >= 60f
                else -> true
            }
        }
    }

    /** Grayscale, contrast-stretched (optionally inverted) and enlarged copy with a white margin. */
    private fun prepareLine(src: Bitmap, scale: Float, invert: Boolean): Bitmap {
        // Darkest and lightest brightness in the crop, for stretching the contrast.
        val px = IntArray(src.width * src.height)
        src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        var lo = 255f
        var hi = 0f
        val step = maxOf(1, px.size / 4000)
        var i = 0
        while (i < px.size) {
            val c = px[i]
            val l = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
            if (l < lo) lo = l
            if (l > hi) hi = l
            i += step
        }
        val k = if (hi - lo > 8f) 255f / (hi - lo) else 1f
        val a = if (invert) -k else k
        val b = if (invert) 255f + lo * k else -lo * k
        val matrix = ColorMatrix(
            floatArrayOf(
                a * 0.299f, a * 0.587f, a * 0.114f, 0f, b,
                a * 0.299f, a * 0.587f, a * 0.114f, 0f, b,
                a * 0.299f, a * 0.587f, a * 0.114f, 0f, b,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val margin = 24
        val w = (src.width * scale).toInt() + 2 * margin
        val h = (src.height * scale).toInt() + 2 * margin
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(matrix) }
        canvas.save()
        canvas.translate(margin.toFloat(), margin.toFloat())
        canvas.scale(scale, scale)
        canvas.drawBitmap(src, 0f, 0f, paint)
        canvas.restore()
        return out
    }

    /** Reads word boxes from the last recognition, mapping them back to screenshot pixels. */
    private fun collect(
        tess: TessBaseAPI, scale: Float, offsetX: Float, offsetY: Float, minLatin: Float, minRtl: Float, pass: Int
    ): List<Scored> {
        val words = ArrayList<Scored>()
        val it = tess.resultIterator ?: return words
        try {
            it.begin()
            var para = LineIds.newId()
            var line = LineIds.newId()
            var first = true
            do {
                if (!first && it.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_PARA)) {
                    para = LineIds.newId()
                    line = LineIds.newId()
                } else if (!first && it.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)) {
                    line = LineIds.newId()
                }
                first = false
                val text = it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.trim()
                val conf = it.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                val rect = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                // Arabic words get lower confidence scores even when correct, so they use a lower bar.
                val minConf = if (text != null && Word.isRtl(text)) minRtl else minLatin
                if (!text.isNullOrEmpty() && conf >= minConf && rect != null && !rect.isEmpty) {
                    val box = RectF(
                        rect.left / scale + offsetX, rect.top / scale + offsetY,
                        rect.right / scale + offsetX, rect.bottom / scale + offsetY
                    )
                    words.add(Scored(Word(text, box, line, para, fromImage = true), conf, pass))
                }
            } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
        } finally {
            it.delete()
        }
        return words
    }
}
