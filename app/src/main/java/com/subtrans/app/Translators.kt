package com.subtrans.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/** เครื่องมือช่วยเรื่องภาษา / OCR / เปรียบเทียบข้อความ */
object Lang {

    fun isCjk(lang: String) = lang == "ja" || lang == "zh" || lang == "ko"

    fun mlkitCode(lang: String): String = when (lang) {
        "ja" -> TranslateLanguage.JAPANESE
        "zh" -> TranslateLanguage.CHINESE
        "ko" -> TranslateLanguage.KOREAN
        else -> TranslateLanguage.ENGLISH
    }

    fun recognizer(lang: String): TextRecognizer = when (lang) {
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun mlkitTranslator(lang: String): Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(mlkitCode(lang))
            .setTargetLanguage(TranslateLanguage.THAI)
            .build()
    )

    /**
     * ปรับภาพก่อนส่งเข้า ML Kit OCR:
     * - ขยายภาพซับขนาดเล็กขึ้น (สูงสุด 2x และกว้างไม่เกิน 1440px) เพื่อลดอาการตัวอักษรติดกัน/เว้นวรรคหาย
     * - แปลงขาวดำและเพิ่ม Contrast อย่างพอเหมาะ (1.28x) เพื่อไม่ให้ขอบตัวอักษรบางๆ แตกเพี้ยน
     */
    fun enhanceForOcr(src: Bitmap): Bitmap {
        val scale = if (src.height < 140) {
            min(1.8f, 1080f / max(src.width, 1))
        } else {
            1.0f
        }
        val tw = (src.width * scale).toInt().coerceAtLeast(16)
        val th = (src.height * scale).toInt().coerceAtLeast(16)
        val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val gray = ColorMatrix().apply { setSaturation(0f) }
        val contrast = 1.28f
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val cm = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        gray.postConcat(cm)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(gray)
        }
        val dst = android.graphics.Rect(0, 0, tw, th)
        canvas.drawBitmap(src, null, dst, paint)
        return out
    }

    private val DASH = Regex("^[-–—]\\s*")
    private val MUSIC = Regex("[♪♫♬#]+")
    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val LONE_L = Regex("(?<=^|\\s)l(?=\\s|$|')")
    private val OCR_I_PREFIX = Regex(
        "(?<=^|\\s)[ODU0l](?=(?:think|don't|dont|donft|donit|can't|cant|canft|won't|wont|wonft|" +
            "wasn't|wasnt|guess|tried|need|see|mean|want|know|have|feel|just|really|still|might|even|should)\\b)",
        RegexOption.IGNORE_CASE
    )
    private val OCR_L_BEFORE_VERB = Regex(
        "(?<=^|\\s)l(?=(?:do|did|am|was|will|would|could|should|have|had|can|see|know|think|want|feel|mean|move|cum)\\b)"
    )
    private val OCR_IT_MERGED = Regex(
        "(?<=^|\\s)(?:It|lt)(?=(?:hurts|went|feels|doesn't|doesnt|won't|wont|looks|seems|is|was|came)\\b)"
    )
    private val OCR_T_HURTS = Regex("(?<=^|\\s)(?:t|I|l)hurts\\b", RegexOption.IGNORE_CASE)
    private val OCR_CONTRACTIONS = listOf(
        Regex("\\b(?:donft|donit|doniG|dontt)\\b", RegexOption.IGNORE_CASE) to "don't",
        Regex("\\bcanft\\b", RegexOption.IGNORE_CASE) to "can't",
        Regex("\\bwonft\\b", RegexOption.IGNORE_CASE) to "won't",
        Regex("\\bdoesnft\\b", RegexOption.IGNORE_CASE) to "doesn't",
        Regex("\\bisnit\\b", RegexOption.IGNORE_CASE) to "isn't",
        Regex("\\bhavenit\\b", RegexOption.IGNORE_CASE) to "haven't",
        Regex("\\b(?:1'm|l'm|U'm|O'm|Itm|Tm)\\b") to "I'm",
        Regex("(?:^|(?<=\\s))(?:Pm|Fm|Hm|m)\\s+(?:sorry|sorty|sorny|sory)\\b", RegexOption.IGNORE_CASE) to "I'm sorry",
        Regex("(?:^|(?<=\\s))Fm\\s+(?=a\\b|so\\b|really\\b|not\\b|fine\\b|okay\\b)") to "I'm ",
        Regex("(?:^|(?<=\\s))m\\s+(?=embarrassed\\b|okay\\b|fine\\b|tired\\b|in\\s+trouble\\b)", RegexOption.IGNORE_CASE) to "I'm ",
        Regex("\\b(?:Dts|Dt's|IEs)\\b") to "It's",
        Regex("\\b(?:1'll|l'll|U'll)\\b") to "I'll",
        Regex("\\b(?:1'd|l'd)\\b") to "I'd",
        Regex("\\b(?:1've|l've)\\b") to "I've",
        Regex("\\bWhatshould\\b") to "What should",
        Regex("\\bwhatshould\\b") to "what should",
        Regex("\\b(?:Ifyou|fyou)\\b") to "If you",
        Regex("\\bifyou\\b") to "if you",
        Regex("\\bAreyou\\b") to "Are you",
        Regex("\\bareyou\\b") to "are you",
        Regex("\\bThankyou\\b") to "Thank you",
        Regex("\\bthankyou\\b") to "thank you",
        Regex("\\bletme\\b", RegexOption.IGNORE_CASE) to "let me",
        Regex("\\bkindof\\b", RegexOption.IGNORE_CASE) to "kind of",
        Regex("\\balot\\b", RegexOption.IGNORE_CASE) to "a lot",
        Regex("\\brightaway\\b", RegexOption.IGNORE_CASE) to "right away"
    )
    private val CONSONANT_RUN = Regex("[bcdfghjklmnpqrstvwxz]{6,}", RegexOption.IGNORE_CASE)
    private val VOWEL = Regex("[aeiouy]", RegexOption.IGNORE_CASE)
    private val INTERNAL_CAPS = Regex("[a-z][A-Z]")
    private val CJK_CHAR = Regex("[\\u4E00-\\u9FFF\\u3400-\\u4DBF\\u3040-\\u309F\\u30A0-\\u30FF\\uAC00-\\uD7AF]")
    private val EMBEDDED_DOMAIN = Regex(
        "(?:https?://)?(?:www\\.)?[a-z0-9]{2,16}\\s*[.,]?\\s*(?:com|co|cn|cc|tv|net|org|cbm|cor|cm)\\b",
        RegexOption.IGNORE_CASE
    )
    private val CJK_DURATION_BADGE = Regex("[」\\]J]?小?时\\s*\\d+\\s*分钟[A-Za-z0-9\\]\\s]*")
    private val CJK_AD_BANNER = Regex("(?:观看完整[视視]?[频頻舞]?|看搜|TG搜\\s*[:：]?\\s*[@®e]?[A-Za-z0-9_\\-\\]]*|黄果短剧|果短剧)", RegexOption.IGNORE_CASE)
    private val LEADING_CJK_JUNK = Regex("^(?:[A-Za-z0-9_./\\-]{2,12}\\s*)+(?=[\\u4E00-\\u9FFF\\u3400-\\u4DBF\\u3040-\\u309F\\u30A0-\\u30FF\\uAC00-\\uD7AF])")
    private val HTML_TAG = Regex("</?[a-zA-Z][^>]*>")

    /** แก้คำที่ OCR อ่านพลาดบ่อย และทำให้ซับตัวพิมพ์ใหญ่ทั้งบรรทัดแปลได้ดีขึ้น */
    fun fixLine(raw: String, lang: String): String {
        var s = MUSIC.replace(raw, " ").replace(Regex("\\s+"), " ").trim()
        if (lang != "en") {
            // ตัดลายน้ำเว็บ ป้ายเวลาคลิป โฆษณา TG และอักษรอังกฤษขยะที่ติดหัวซับจีน/ญี่ปุ่น/เกาหลี
            s = EMBEDDED_DOMAIN.replace(s, " ")
            s = CJK_DURATION_BADGE.replace(s, " ")
            s = CJK_AD_BANNER.replace(s, " ")
            s = LEADING_CJK_JUNK.replace(s, "")
            return s.replace(Regex("\\s+"), " ")
                .trimStart('|', '｜', '「', '『', '(', '（', '”', '“', '•', '·', '-', ',', '、')
                .trimEnd('|', '｜', '」', '』', '、')
                .trim()
        }
        // ลบเครื่องหมายบนตัวอักษรละตินที่ OCR มักเติมพลาด (เช่น yoúr → your, în → in, Amazıng → Amazing)
        s = Normalizer.normalize(s, Normalizer.Form.NFD)
            .let { COMBINING_MARKS.replace(it, "") }
            .replace('ı', 'i')
            .replace('|', 'I')
        for ((rx, rep) in OCR_CONTRACTIONS) {
            s = rx.replace(s, rep)
        }
        s = OCR_I_PREFIX.replace(s, "I ")
        s = OCR_L_BEFORE_VERB.replace(s, "I ")
        s = OCR_IT_MERGED.replace(s, "It ")
        s = OCR_T_HURTS.replace(s, "It hurts")
        s = LONE_L.replace(s, "I")
        s = s.replace(Regex("\\s+"), " ").trim()
        // ซับ "ALL CAPS" ตัวแปลมักเข้าใจผิดว่าเป็นคำย่อ → แปลงเป็นตัวพิมพ์ปกติ
        val letters = s.count { it.isLetter() }
        if (letters >= 4 && s.none { it.isLowerCase() }) {
            s = s.lowercase()
                .replace(Regex("(?<=^|[.!?]\\s|[-–—]\\s?)([a-z])")) { it.value.uppercase() }
                .replace(Regex("\\bi\\b"), "I")
                .replace(Regex("\\bi'"), "I'")
        }
        return s
    }

    /**
     * ตรวจว่าข้อความที่ OCR อ่านได้เป็นขยะ/อักษรพังตอนเปลี่ยนเฟรมหรือไม่
     * ถ้าเป็นขยะจะข้ามเฟรมนั้น ไม่ส่งแปลและไม่ทับคำแปลเดิมบนจอ
     */
    fun isGibberish(text: String, lang: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true

        val lower = trimmed.lowercase()
        // ตัดป้ายเว็บ/ปุ่ม Player/โฆษณา ทุกภาษา
        if (lower.contains("mirror 1") || lower.contains("mirror 2") ||
            (lower.contains("mirror") && lower.contains("download")) ||
            lower.contains("remote desktop") || lower.contains("ai 153") ||
            lower.contains("laulanon") || lower.contains("lauleon") ||
            lower.contains("powere") || lower == "power" ||
            lower.contains("motorexpo") || lower.contains("bilibili") ||
            lower.contains("hgdhy") || lower.contains("hddj") || lower.contains("huangguo") ||
            lower.contains("mxvip") || lower.contains("tg搜") ||
            (trimmed.startsWith(">") && trimmed.length <= 16) ||
            Regex("^\\d{3,4}p$", RegexOption.IGNORE_CASE).matches(trimmed)
        ) return true

        if (lang != "en") {
            // โหมดจีน/ญี่ปุ่น/เกาหลี: ถ้าไม่มีตัวอักษร CJK เลย (เช่น t 76, ip5, hg, UOCOm) ให้ข้ามทันที
            if (isCjk(lang) && !CJK_CHAR.containsMatchIn(trimmed)) {
                return INSTANT_EN[normalizeKey(trimmed)] == null
            }
            return false
        }

        val nonSpace = trimmed.filter { !it.isWhitespace() }
        if (nonSpace.isEmpty()) return true

        // อักษรแปลกนอกชุด ASCII ปกติ (เช่น Ə, ħ, đ, ð ที่โผล่ตอนภาพเบลอ)
        val weirdChars = nonSpace.count { ch ->
            ch.code > 127 && ch !in "—–…“”‘’•·"
        }
        if (weirdChars >= 3 || weirdChars.toDouble() / nonSpace.length > 0.20) return true

        // ข้อความสั้นที่มีตัวเลขปนเป็นส่วนใหญ่ (เช่น "Le 669", "tl 669", "il 828")
        val letters = nonSpace.count { it.isLetter() }
        val digits = nonSpace.count { it.isDigit() }
        if (nonSpace.length <= 8 && digits >= 2 && letters <= 3) return true

        val words = trimmed.split(Regex("\\s+"))
            .map { it.trim { c -> !c.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return true

        var badWords = 0
        for (w in words) {
            val alpha = w.filter { it.isLetter() }
            val hasMixedDigit = alpha.isNotEmpty() && w.any { it.isDigit() } && w.length >= 4 &&
                !w.endsWith("st") && !w.endsWith("nd") && !w.endsWith("rd") && !w.endsWith("th") &&
                !w.endsWith("k", ignoreCase = true) && !w.endsWith("m", ignoreCase = true)
            val tooLongNoSpace = alpha.length >= 16
            val strangeCase = INTERNAL_CAPS.findAll(w).count() >= 2 && w.length >= 7
            val noVowel = alpha.length >= 6 && !VOWEL.containsMatchIn(alpha)
            val consonantBlob = CONSONANT_RUN.containsMatchIn(alpha)
            if (hasMixedDigit || tooLongNoSpace || strangeCase || noVowel || consonantBlob) {
                badWords++
            }
        }
        if (words.size == 1 && badWords == 1 && words[0].length >= 8) return true
        if (words.size >= 2 && badWords.toDouble() / words.size >= 0.65) return true
        return false
    }

    /** ตัดคำลายน้ำที่ระบุหรือที่ระบบตรวจจับได้ออกจากบรรทัด */
    fun stripWatermarkTokens(line: String, tokens: Collection<String>): String {
        if (tokens.isEmpty() || line.isBlank()) return line
        var s = line
        for (tok in tokens) {
            val t = tok.trim()
            if (t.isEmpty()) continue
            val rx = Regex("(?:^|(?<=[\\s.,!?]))" + Regex.escape(t) + "(?=$|[\\s.,!?])", RegexOption.IGNORE_CASE)
            s = rx.replace(s, " ")
        }
        return s.replace(Regex("\\s+"), " ").trim().trimEnd('.', ',', ';', ':').let { cleaned ->
            // คงจุดท้ายประโยคไว้ถ้าประโยคเดิมมีและไม่ได้จบด้วยลายน้ำเปล่าๆ
            if (cleaned.isEmpty()) "" else cleaned
        }
    }

    /**
     * รวมบรรทัดที่ OCR อ่านได้เป็นประโยค
     * ถ้าเป็นบทสนทนา 2 คน (ขึ้นต้นด้วย "-") จะแยกเป็นบรรทัดละคน คั่นด้วย \n
     */
    fun joinLines(lines: List<String>, lang: String): String {
        val sep = if (lang == "ja" || lang == "zh") "" else " "
        val dialogue = lines.count { DASH.containsMatchIn(it) } >= 1 && lines.size >= 2
        if (!dialogue) return lines.joinToString(sep).trim()
        val segs = mutableListOf<String>()
        for (l in lines) {
            if (DASH.containsMatchIn(l) || segs.isEmpty()) segs.add(DASH.replace(l, ""))
            else segs[segs.size - 1] = segs.last() + sep + l
        }
        return segs.filter { it.isNotBlank() }.joinToString("\n") { "- $it" }
    }

    private val REPEAT_CHAR = Regex("(.)\\1{2,}")
    private val NON_KEY_CHAR = Regex("[\\s.,!?;:'\"“”‘’()\\[\\]{}\\-–—…|｜「」『』。，！？、]+")

    /** สร้างคีย์มาตรฐานสำหรับแคช (ไม่สนจุด/ช่องว่าง/ตัวซ้ำยาวๆ เช่น 啊啊啊啊 → 啊啊) */
    fun normalizeKey(text: String): String {
        val collapsed = REPEAT_CHAR.replace(text.lowercase(), "$1$1")
        return NON_KEY_CHAR.replace(collapsed, "")
    }

    private val INSTANT_EN = mapOf(
        "yes" to "ใช่",
        "yeah" to "อือ",
        "no" to "ไม่",
        "nonono" to "ไม่ๆๆ",
        "okay" to "โอเค",
        "ok" to "โอเค",
        "wait" to "เดี๋ยวก่อน",
        "waitamoment" to "รอแป๊บนะ",
        "pleasewait" to "รอแป๊บนะ",
        "pleasewaitamoment" to "รอแป๊บเดียวนะ",
        "sorry" to "ขอโทษนะ",
        "imsorry" to "ขอโทษนะ",
        "thankyou" to "ขอบคุณนะ",
        "thanks" to "ขอบคุณนะ",
        "thankyousomuch" to "ขอบคุณมากนะ",
        "really" to "จริงเหรอ",
        "noway" to "บ้าน่า",
        "isee" to "เข้าใจแล้วล่ะ",
        "understood" to "เข้าใจแล้ว",
        "itsokay" to "ไม่เป็นไร",
        "itsfine" to "ไม่เป็นไรหรอก",
        "imokay" to "ฉันโอเค",
        "areyouokay" to "ไหวไหม",
        "isitokay" to "แบบนี้โอเคไหม",
        "ithurts" to "เจ็บจัง",
        "hurts" to "เจ็บ",
        "feelsgood" to "รู้สึกดีจัง",
        "itfeelsgood" to "รู้สึกดีจัง",
        "amazing" to "สุดยอดเลย",
        "embarrassing" to "น่าอายจัง",
        "huh" to "หืม?",
        "hm" to "หืม?",
        "hmm" to "อืม...",
        "ah" to "อ๊ะ",
        "ahh" to "อ๊า...",
        "oh" to "อ๊ะ",
        "ohh" to "อ๊า...",
        "ohoh" to "อ๊า... อ๊า...",
        "uhuh" to "อื้อ อื้อ",
        "ohmygod" to "โอ้โห",
        "me" to "ฉันเหรอ?",
        "here" to "ตรงนี้เหรอ?",
        "where" to "ตรงไหน?",
        "more" to "อีกเหรอ?",
        "onemoretime" to "อีกรอบนะ"
    )

    private val INSTANT_ZH = mapOf(
        "啊" to "อ๊า",
        "啊啊" to "อ๊าา...",
        "嗯" to "อื้ม",
        "嗯嗯" to "อื้มๆ",
        "不要" to "ไม่เอา",
        "不行" to "ไม่ไหว",
        "不行了" to "ไม่ไหวแล้ว",
        "我不行" to "ฉันไม่ไหวแล้ว",
        "我不行了" to "ฉันไม่ไหวแล้ว",
        "受不了" to "ไม่ไหวแล้ว",
        "我受不了" to "ฉันไม่ไหวแล้ว",
        "啊受不了了" to "อ๊า ไม่ไหวแล้ว",
        "疼" to "เจ็บ",
        "好疼" to "เจ็บจัง",
        "太疼了" to "เจ็บเกินไปแล้ว",
        "好痛" to "เจ็บจัง",
        "疼不疼" to "เจ็บไหม",
        "舒服吗" to "เสียวไหม",
        "好舒服" to "เสียวจังเลย",
        "好舒服呀" to "เสียวจังเลย",
        "慢点" to "ช้าๆ หน่อย",
        "慢点慢点" to "ช้าๆ หน่อย",
        "好了" to "เสร็จแล้ว",
        "好吧" to "ก็ได้",
        "是吗" to "เหรอ",
        "真的吗" to "จริงๆ เหรอ",
        "对啊" to "ใช่เลย",
        "没有" to "ไม่มี",
        "有没有" to "มีไหม",
        "趴下" to "คว่ำลงไป",
        "不动" to "อย่าขยับนะ",
        "老公" to "สามีจ๋า"
    )

    /**
     * แปลคำสั้น/เสียงอุทานที่พบบ่อยทันทีใน 0ms โดยไม่ต้องเรียก API
     * ช่วยให้ซับขึ้นทันทีและประหยัดโควตา AI (ลดการติด 429)
     */
    fun instantTranslate(text: String, lang: String): String? {
        val key = normalizeKey(text)
        if (key.isEmpty()) return null
        return when (lang) {
            "en" -> INSTANT_EN[key]
            "zh" -> INSTANT_ZH[key] ?: INSTANT_EN[key]
            else -> INSTANT_EN[key]
        }
    }

    /** ล้างแท็ก HTML แปลกปลอม (เช่น </div>) ที่ AI อาจเผลอพ่นติดมา */
    fun cleanAiOutput(raw: String): String =
        HTML_TAG.replace(raw, "").replace(Regex("\\s+"), " ").trim()

    /** ความคล้ายของข้อความ 0..1 (1 = เหมือนกัน) ใช้กันอ่านซับเดิมซ้ำเพราะ OCR พลาดทีละตัว */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val x = a.lowercase()
        val y = b.lowercase()
        var prev = IntArray(y.length + 1) { it }
        var cur = IntArray(y.length + 1)
        for (i in 1..x.length) {
            cur[0] = i
            for (j in 1..y.length) {
                val cost = if (x[i - 1] == y[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val t = prev
            prev = cur
            cur = t
        }
        return 1.0 - prev[y.length].toDouble() / max(x.length, y.length)
    }
}

/** แคชคำแปลล่าสุดแบบยืดหยุ่น (ไม่สนจุด/ช่องว่าง และรองรับความคล้าย >= 0.90) */
class TranslationCache(private val maxSize: Int = 400) {
    private val map = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > maxSize
    }

    @Synchronized
    fun get(k: String): String? {
        val nk = Lang.normalizeKey(k)
        if (nk.isEmpty()) return null
        map[nk]?.let { return it }
        // เทียบแบบใกล้เคียงสำหรับประโยคยาว (กัน OCR เพี้ยน 1-2 ตัวแล้วเสียโควตาแปลใหม่)
        if (nk.length >= 10) {
            for ((ek, ev) in map) {
                if (kotlin.math.abs(ek.length - nk.length) <= 3 && Lang.similarity(ek, nk) >= 0.90) {
                    return ev
                }
            }
        }
        return null
    }

    @Synchronized
    fun put(k: String, v: String) {
        val nk = Lang.normalizeKey(k)
        if (nk.isNotEmpty()) map[nk] = v
    }

    @Synchronized
    fun clear() = map.clear()
}


/**
 * แปลด้วย Gemini API (ต้องมี API key และอินเทอร์เน็ต)
 * รองรับทั้งแปลจากข้อความ OCR และอ่านแปลจากภาพโดยตรง (Multimodal Vision)
 */
class GeminiTranslator(private val apiKey: String, private val model: String) {

    /** สไตล์การแปลที่ผู้ใช้ตั้ง */
    data class Style(val genre: Int, val tone: Int, val topic: String, val glossary: String)

    class ApiException(val code: Int, msg: String) : Exception(msg)

    private val executor = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)

    /** ยกเลิกผลลัพธ์ของคำขอที่กำลังค้างอยู่ (ไม่ให้ทับซับใหม่) */
    fun cancelPending() {
        generation.incrementAndGet()
    }

    fun testConnection(callback: (Result<String>) -> Unit) {
        executor.execute {
            val r = runCatching {
                val body = JSONObject()
                    .put(
                        "contents", JSONArray().put(
                            JSONObject().put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
                        )
                    )
                    .put("generationConfig", JSONObject().put("maxOutputTokens", 16))
                callApi(body, connectTimeout = 6000, readTimeout = 10000)
            }
            main.post { callback(r) }
        }
    }

    fun translate(
        text: String,
        sourceLang: String,
        history: List<Pair<String, String>>,
        style: Style,
        callback: (Result<String>) -> Unit
    ) {
        val gen = generation.incrementAndGet()
        executor.execute {
            val r = runCatching { requestText(text, sourceLang, history, style) }
            main.post {
                if (gen == generation.get()) callback(r)
            }
        }
    }

    /**
     * โหมด Multimodal: ส่งภาพซับ (JPEG) ให้ Gemini อ่านและแปลในขั้นตอนเดียว
     * คืนค่า Pair(ต้นฉบับ, คำแปลไทย) หรือ Pair("", "") ถ้าไม่มีซับในภาพ
     */
    fun translateImage(
        jpegBytes: ByteArray,
        sourceLang: String,
        history: List<Pair<String, String>>,
        style: Style,
        callback: (Result<Pair<String, String>>) -> Unit
    ) {
        val gen = generation.incrementAndGet()
        executor.execute {
            val r = runCatching { requestImage(jpegBytes, sourceLang, history, style) }
            main.post {
                if (gen == generation.get()) callback(r)
            }
        }
    }

    private fun langName(sourceLang: String) = when (sourceLang) {
        "ja" -> "Japanese"
        "zh" -> "Chinese"
        "ko" -> "Korean"
        else -> "English"
    }

    private fun genreGuide(genre: Int): String = when (genre) {
        1 -> "This is anime/animation. Keep the energy and emotion of the characters; use expressive spoken Thai " +
            "the way Thai anime subtitles do. Keep Japanese honorific nuance naturally (e.g. senpai → รุ่นพี่) " +
            "and transliterate character names into Thai script."
        2 -> "This is a drama/movie. Use natural spoken Thai dialogue like professional Thai subtitles; " +
            "pick pronouns (ผม/ฉัน/เรา/แก/นาย/เธอ) and end particles that fit the relationship between speakers."
        3 -> "This is a documentary/news. Use clear, neutral, accurate Thai; translate technical terms correctly " +
            "and keep numbers, names and units exact."
        4 -> "This is a game/live stream. Use casual, lively Thai like Thai gamers and streamers; " +
            "keep common gaming terms in their usual Thai or English form (e.g. boss, level, skill)."
        5 -> "This is a children's cartoon or language-learning video. Use simple, short, easy Thai words."
        6 -> "This is an adult film (18+) for mature audiences. Translate accurately, faithfully, and naturally " +
            "into colloquial spoken Thai matching the intimacy, tone, and emotion of the scene without censoring " +
            "or softening explicit terms. Interpret context-dependent words accurately for adult dialogue " +
            "(e.g. 'hard' → แข็ง, 'come/cum' → เสร็จ/แตก, 'feels good' → รู้สึกดีจัง/เสียวจัง, 'inside' → ข้างใน/เข้าไปแล้ว, " +
            "'cock' → ควย/อันนั้น/ของนาย matching the speaker's register). Keep pronouns and politeness natural to the relationship."
        else -> "Use natural spoken Thai like professional Thai subtitles."
    }

    private fun toneGuide(tone: Int): String = if (tone == 1)
        "Register: polite. Use polite Thai and add ครับ/ค่ะ where a polite speaker would."
    else
        "Register: casual and natural. Do not add ครับ/ค่ะ unless the speaker is clearly being polite or formal."

    private fun appendContext(
        sb: StringBuilder,
        sourceLang: String,
        history: List<Pair<String, String>>,
        style: Style
    ) {
        if (style.topic.isNotBlank()) sb.append("What is being watched: ").append(style.topic).append("\n\n")
        val builtIn = if (style.genre == PhraseMemory.GENRE_ADULT) {
            PhraseMemory.builtInAdultGlossary(sourceLang).lines().map { it.trim() }.filter { it.contains('=') }
        } else {
            emptyList()
        }
        val userTerms = style.glossary.lines().map { it.trim() }.filter { it.contains('=') }
        val allTerms = builtIn + userTerms
        if (allTerms.isNotEmpty()) {
            sb.append("Glossary (always use these Thai renderings; later entries override earlier ones):\n")
            allTerms.forEach { sb.append("- ").append(it).append('\n') }
            sb.append('\n')
        }
        if (history.isNotEmpty()) {
            sb.append("Previous subtitles and their Thai translations (context only):\n")
            history.forEach { (src, th) ->
                sb.append(src.replace('\n', ' ')).append(" → ").append(th.replace('\n', ' ')).append('\n')
            }
            sb.append('\n')
        }
    }

    private fun fastGenerationConfig(
        temperature: Double,
        maxOutputTokens: Int,
        jsonMode: Boolean = false
    ): JSONObject {
        val cfg = JSONObject()
            .put("temperature", temperature)
            .put("maxOutputTokens", maxOutputTokens)
        if (jsonMode) cfg.put("responseMimeType", "application/json")
        val thinkingLevel = when {
            model.startsWith("gemini-3.5") || model.startsWith("gemini-3.6") || model.startsWith("gemini-3-flash") -> "MINIMAL"
            model.startsWith("gemini-3.8") || model.startsWith("gemini-4") -> "LOW"
            else -> null
        }
        if (thinkingLevel != null) {
            cfg.put("thinkingConfig", JSONObject().put("thinkingLevel", thinkingLevel))
        }
        return cfg
    }

    private fun safetySettings(): JSONArray = JSONArray().apply {
        val cats = listOf(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT",
            "HARM_CATEGORY_CIVIC_INTEGRITY"
        )
        for (c in cats) {
            put(JSONObject().put("category", c).put("threshold", "BLOCK_NONE"))
        }
    }

    private fun requestText(
        text: String,
        sourceLang: String,
        history: List<Pair<String, String>>,
        style: Style
    ): String {
        val system = buildString {
            append("You are a professional subtitle translator from ${langName(sourceLang)} into Thai.\n")
            append(genreGuide(style.genre)).append('\n')
            append(toneGuide(style.tone)).append('\n')
            append("The text was read from the screen by OCR and may contain recognition errors " +
                "(wrong letters like O/D/U/l for I, missing spaces, stray symbols). Infer the intended words from context and translate the meaning.\n")
            append("Ignore any stray video watermarks, channel logos, corner numbers, or UI labels that may appear in the OCR text (e.g. 'SUP', '669', website names).\n")
            append("If the input is purely unintelligible OCR noise, a watermark, or UI text with no subtitle dialogue, output exactly: SKIP\n")
            append("Subtitles are often split mid-sentence. If the current line is an unfinished sentence " +
                "or continues the previous line, translate it as a natural Thai fragment that flows from the previous translation.\n")
            append("Keep names, pronouns and terms consistent with the previous translations and the glossary.\n")
            append("Translate meaning and intent, not word for word; idioms, exclamations, and slang become natural spoken Thai (e.g. 'I see' → 'อย่างนี้นี่เอง'/'เข้าใจแล้ว', not 'ฉันเห็น').\n")
            append("If the input has several lines starting with \"- \" (different speakers), output the same number of lines, each starting with \"- \".\n")
            append("ALWAYS translate into Thai script. NEVER output English sentences or merely fix English OCR typos.\n")
            append("Output ONLY ONE best Thai subtitle translation (or SKIP). Never offer multiple alternatives separated by \"/\", never mix stray English letters or digits inside Thai words, and include no quotes, notes or explanations.")
        }
        val prompt = buildString {
            appendContext(this, sourceLang, history, style)
            append("Translate the CURRENT subtitle:\n").append(text)
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put(
                "contents", JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                )
            )
            .put("safetySettings", safetySettings())
            .put("generationConfig", fastGenerationConfig(0.15, 180))

        val out = Lang.cleanAiOutput(callApi(body))
        if (out.equals("SKIP", ignoreCase = true) || out.isEmpty()) return ""
        // กัน AI ตอบกลับเป็นภาษาอังกฤษล้วนโดยไม่แปลเป็นไทย (เช่น "I'm sorry,")
        if (!out.any { it in '\u0E00'..'\u0E7F' }) {
            throw ApiException(0, "non-thai output")
        }
        return out
    }

    private fun requestImage(
        jpegBytes: ByteArray,
        sourceLang: String,
        history: List<Pair<String, String>>,
        style: Style
    ): Pair<String, String> {
        val system = buildString {
            append("You are a professional subtitle reader and translator from ${langName(sourceLang)} into Thai.\n")
            append(genreGuide(style.genre)).append('\n')
            append(toneGuide(style.tone)).append('\n')
            append("Read ONLY the main subtitle text visible in the image (ignore logos, watermarks like 'SUP', UI buttons or tiny background text).\n")
            append("If there is NO subtitle visible in the image, output: {\"src\":\"\",\"th\":\"\"}\n")
            append("Otherwise, output ONLY a JSON object with keys \"src\" (the original ${langName(sourceLang)} subtitle text) and \"th\" (the natural Thai subtitle translation in Thai script).\n")
            append("Keep names, pronouns and terms consistent with the previous translations and the glossary.")
        }
        val prompt = buildString {
            appendContext(this, sourceLang, history, style)
            append("Read the subtitle from this cropped video frame and translate it into Thai.")
        }
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().put("mimeType", "image/jpeg").put("data", b64)
                )
            )
            .put(JSONObject().put("text", prompt))

        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("safetySettings", safetySettings())
            .put("generationConfig", fastGenerationConfig(0.15, 220, jsonMode = true))

        val raw = callApi(body)
        if (raw.equals("NONE", ignoreCase = true)) return "" to ""
        return runCatching {
            val obj = JSONObject(raw)
            val src = obj.optString("src", "").trim()
            val th = obj.optString("th", "").trim()
            if (src.isEmpty() || th.isEmpty() ||
                src.equals("NONE", ignoreCase = true) ||
                th.equals("NONE", ignoreCase = true)
            ) "" to "" else src to th
        }.getOrElse {
            // กรณีโมเดลไม่ได้ตอบเป็น JSON ตรงๆ
            if (raw.contains("NONE", ignoreCase = true) && raw.length < 24) "" to ""
            else "" to raw
        }
    }

    private fun callApi(
        body: JSONObject,
        connectTimeout: Int = 10000,
        readTimeout: Int = 20000
    ): String {
        var lastError: Exception? = null
        for (attempt in 0..1) {
            try {
                return callApiOnce(body, connectTimeout, readTimeout)
            } catch (e: ApiException) {
                // ไม่ลองซ้ำถ้าเป็นคีย์ผิด (400/403) หรือเกินโควตา (429)
                if (e.code == 400 || e.code == 403 || e.code == 429 || attempt == 1) throw e
                lastError = e
            } catch (e: Exception) {
                if (attempt == 1) throw e
                lastError = e
            }
            runCatching { Thread.sleep(400) }
        }
        throw lastError ?: ApiException(0, "network error")
    }

    private fun callApiOnce(
        body: JSONObject,
        connectTimeout: Int,
        readTimeout: Int
    ): String {
        val url = URL(
            "https://generativelanguage.googleapis.com/v1beta/models/" +
                URLEncoder.encode(model, "UTF-8") + ":generateContent"
        )
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(resp).getJSONObject("error").getString("message") }
                    .getOrDefault("HTTP $code")
                throw ApiException(code, msg)
            }
            val root = JSONObject(resp)
            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                val block = root.optJSONObject("promptFeedback")?.optString("blockReason", "") ?: ""
                throw ApiException(0, if (block.isNotEmpty()) "blocked: $block" else "no candidates")
            }
            val first = candidates.getJSONObject(0)
            val parts = first.optJSONObject("content")?.optJSONArray("parts")
            if (parts == null || parts.length() == 0) {
                val reason = first.optString("finishReason", "empty")
                throw ApiException(0, "empty response ($reason)")
            }
            val out = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (!p.optBoolean("thought", false)) out.append(p.optString("text"))
            }
            val result = out.toString().trim().trim('"', '“', '”')
            if (result.isEmpty()) throw ApiException(0, "empty response")
            return result
        } finally {
            conn.disconnect()
        }
    }

    fun close() {
        generation.incrementAndGet()
        executor.shutdownNow()
    }
}
