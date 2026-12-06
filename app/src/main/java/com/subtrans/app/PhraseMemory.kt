package com.subtrans.app

import android.content.Context
import java.io.File
import kotlin.math.abs

/**
 * ระบบความจำคำแปลถาวรในเครื่อง + ชุดคำศัพท์และประโยคซ้ำบ่อยสำหรับโหมดหนังผู้ใหญ่ (18+)
 * - บันทึกคำแปลที่ AI แปลสำเร็จลงไฟล์แยกตาม (ภาษาต้นทาง, หมวดวิดีโอ) เพื่อเรียกใช้ทันทีใน 0ms รอบถัดไป
 * - รองรับการแก้ไขและปักหมุดคำแปลจากหน้าประวัติคำแปล
 */
object PhraseMemory {

    const val GENRE_ADULT = 6
    private const val MAX_ENTRIES = 3000
    private const val MAX_AUTO_SOURCE_LEN = 90
    private const val MAX_AUTO_THAI_LEN = 140

    private val buckets = HashMap<String, LinkedHashMap<String, String>>()

    private fun bucketKey(lang: String, genre: Int) = "${lang}_g${genre}"

    private fun file(ctx: Context, lang: String, genre: Int) =
        File(ctx.filesDir, "phrase_memory_${bucketKey(lang, genre)}.tsv")

    private fun newMap() = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_ENTRIES
    }

    private fun ensure(ctx: Context, lang: String, genre: Int): LinkedHashMap<String, String> {
        val bk = bucketKey(lang, genre)
        buckets[bk]?.let { return it }
        val map = newMap()
        runCatching {
            val f = file(ctx, lang, genre)
            if (f.exists()) {
                f.forEachLine(Charsets.UTF_8) { line ->
                    val tab = line.indexOf('\t')
                    if (tab > 0 && tab < line.length - 1) {
                        val k = line.substring(0, tab)
                        val v = line.substring(tab + 1).replace("\\n", "\n")
                        if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
                    }
                }
            }
        }
        buckets[bk] = map
        return map
    }

    private fun save(ctx: Context, lang: String, genre: Int, map: Map<String, String>) {
        runCatching {
            val sb = StringBuilder(map.size * 32)
            for ((k, v) in map) {
                sb.append(k).append('\t').append(v.replace('\n', ' ').replace('\t', ' ')).append('\n')
            }
            val target = file(ctx, lang, genre)
            val tmp = File(ctx.filesDir, "${target.name}.tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            tmp.renameTo(target)
        }
    }

    /**
     * ค้นหาคำแปลในความจำถาวร (และชุดประโยคสำเร็จรูปในตัวสำหรับโหมด 18+)
     * ลำดับความสำคัญ: ความจำที่ผู้ใช้แก้/AI จำไว้ → ชุดประโยคสำเร็จรูปในตัว
     */
    @Synchronized
    fun lookup(ctx: Context, lang: String, genre: Int, source: String): String? {
        val nk = Lang.normalizeKey(source)
        if (nk.isEmpty()) return null

        val map = ensure(ctx, lang, genre)
        map[nk]?.let { return it }

        // เทียบแบบใกล้เคียงสำหรับประโยคยาว (กัน OCR เพี้ยน 1-2 ตัว)
        if (nk.length >= 10) {
            for ((ek, ev) in map) {
                if (abs(ek.length - nk.length) <= 3 && Lang.similarity(ek, nk) >= 0.90) {
                    return ev
                }
            }
        }

        if (genre == GENRE_ADULT) {
            lookupBuiltInAdult(nk, lang)?.let { return it }
        }
        return null
    }

    /** บันทึกคำแปลลงความจำถาวร (force = true ใช้เมื่อผู้ใช้แก้ไขเองจากหน้าประวัติ) */
    @Synchronized
    fun learn(ctx: Context, lang: String, genre: Int, source: String, thai: String, force: Boolean = false) {
        val cleanThai = thai.trim()
        if (cleanThai.isEmpty()) return
        if (!force) {
            if (source.length > MAX_AUTO_SOURCE_LEN || cleanThai.length > MAX_AUTO_THAI_LEN) return
            if (Lang.isGibberish(source, lang)) return
        }
        val nk = Lang.normalizeKey(source)
        if (nk.length < 2) return

        val map = ensure(ctx, lang, genre)
        if (!force && map[nk] == cleanThai) return
        map[nk] = cleanThai
        save(ctx, lang, genre, map)
    }

    /** จำนวนประโยคที่จำไว้ในหมวดและภาษาปัจจุบัน */
    @Synchronized
    fun count(ctx: Context, lang: String, genre: Int): Int = ensure(ctx, lang, genre).size

    /** ล้างความจำถาวรทั้งหมดทุกภาษา/ทุกหมวด */
    @Synchronized
    fun clearAll(ctx: Context) {
        buckets.clear()
        runCatching {
            ctx.filesDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("phrase_memory_")) f.delete()
            }
        }
    }

    private fun lookupBuiltInAdult(nk: String, lang: String): String? = when (lang) {
        "en" -> ADULT_PHRASES_EN[nk]
        "zh" -> ADULT_PHRASES_ZH[nk] ?: ADULT_PHRASES_EN[nk]
        "ja" -> ADULT_PHRASES_JA[nk] ?: ADULT_PHRASES_EN[nk]
        else -> ADULT_PHRASES_EN[nk]
    }

    /** พจนานุกรมคำศัพท์เฉพาะ 18+ ส่งแนบให้ AI อัตโนมัติตามภาษาต้นทาง */
    fun builtInAdultGlossary(sourceLang: String): String = when (sourceLang) {
        "zh" -> """
            套=ถุงยาง
            套子=ถุงยาง
            无套=ไม่ใส่ถุง/สด
            不带套=ไม่ใส่ถุง/สด
            中出=แตกใน
            内射=แตกใน
            外射=แตกนอก
            射=เสร็จ/แตก
            要射了=จะแตกแล้ว
            高潮=ถึงจุดสุดยอด/เสร็จ
            好硬=แข็งมาก
            好湿=แฉะมาก
            好紧=แน่นมาก
            敏感=เสียวไว/ไวต่อสัมผัส
            润滑油=เจลหล่อลื่น
            后入=ท่าข้างหลัง
            骑乘=ท่าขึ้นคร่อม
            龟头=ส่วนหัว
            口交=ใช้ปาก/อม
            舔=เลีย
            吸=ดูด
            揉=นวดคลึง
            蹭=ถูไถ
            姿势=ท่าทาง/ท่า
            老公=สามี/ที่รัก
            老婆=ภรรยา/ที่รัก
        """.trimIndent()

        "ja" -> """
            硬い=แข็ง
            先っぽ=ส่วนปลาย/ส่วนหัว
            イク=จะเสร็จแล้ว/จะแตกแล้ว
            イッた=เสร็จแล้ว
            中出し=แตกใน
            外出し=แตกนอก
            生=สด/ไม่ใส่ถุง
            生で=แบบสดๆ/ไม่ใส่ถุง
            ゴム=ถุงยาง
            気持ちいい=รู้สึกดีจัง/เสียวจัง
            ヤバい=ไม่ไหวแล้ว/เสียวจะแย่/แย่แล้ว
            濡れてる=แฉะแล้ว
            きつい=แน่นจัง
            奥=ลึกข้างใน
            バック=ท่าข้างหลัง
            騎乗位=ท่าขึ้นคร่อม
            正常位=ท่าปกติ
            フェラ=ใช้ปาก/อม
            手コキ=ใช้มือชัก
            舐める=เลีย
            乳首=หัวนม
            パンツ=กางเกงใน
            ローション=เจลหล่อลื่น
            人妻=ภรรยา/แม่บ้าน
            奥さん=คุณนาย/คุณผู้หญิง
            不倫=นอกใจ/มีชู้
        """.trimIndent()

        else -> """
            hard=แข็ง
            so hard=แข็งมาก
            tip=ส่วนปลาย/ส่วนหัว
            cum=เสร็จ/แตก
            come=เสร็จ/แตก
            coming=จะเสร็จแล้ว/จะแตกแล้ว
            inside=ข้างใน
            cum inside=แตกใน
            creampie=แตกใน
            raw=สด/ไม่ใส่ถุง
            condom=ถุงยาง
            wet=แฉะ/เปียกชุ่ม
            tight=แน่น/ตอดแน่น
            sensitive=ไวต่อสัมผัส/เสียวไว
            position=ท่า
            angle=มุม
            on top=อยู่ข้างบน/ขึ้นคร่อม
            from behind=ท่าข้างหลัง
            rub=ถู/ถูไถ
            rubbing=ถูไถ/เสียดสี
            lick=เลีย
            suck=อม/ดูด
            blowjob=ใช้ปาก/อม
            handjob=ใช้มือชัก
            nipple=หัวนม
            panties=กางเกงใน
            underwear=กางเกงใน/ชุดชั้นใน
            pants=กางเกง/กางเกงใน
            lube=เจลหล่อลื่น
            get dirty=เลอะ/เปื้อน
            sticky=เหนอะหนะ
            cheating=นอกใจ
            I'm in trouble=ไม่ไหวแล้ว/เสียวจะแย่ (from Japanese ヤバい)
            this is bad=แย่แล้ว/ไม่ไหวแล้ว (from Japanese ヤバい)
            I'm in a good mood=รู้สึกดีจัง/เสียวจัง (from Japanese 気持ちいい)
            ma'am=คุณผู้หญิง/คุณนาย
            housewife=แม่บ้าน
        """.trimIndent()
    }

    // ==================== ชุดประโยคซ้ำบ่อย (แปลทันที 0ms ไม่เสียโควตา AI) ====================

    private val ADULT_PHRASES_EN = mapOf(
        // จังหวะและคำสั่ง
        "faster" to "เร็วอีก",
        "gofaster" to "เร็วขึ้นอีก",
        "alittlefaster" to "เร็วขึ้นอีกนิด",
        "slower" to "ช้าๆ หน่อย",
        "slowdown" to "ช้าลงหน่อย",
        "alittleslower" to "ช้าลงอีกนิด",
        "harder" to "แรงๆ เลย",
        "doitharder" to "ทำแรงๆ หน่อย",
        "alittleharder" to "แรงขึ้นอีกนิด",
        "deeper" to "ลึกอีก",
        "godeeper" to "เข้ามาลึกๆ อีก",
        "gently" to "เบาๆ หน่อย",
        "begentle" to "เบาๆ นะ",
        "dontstop" to "อย่าหยุดนะ",
        "keepgoing" to "ทำต่อเลย",
        "alittlemore" to "อีกนิดนะ",
        "dontmove" to "อย่าขยับนะ",
        "staystill" to "อยู่นิ่งๆ นะ",
        "liedown" to "นอนลงสิ",
        "takeitoff" to "ถอดออกสิ",
        "takethemoff" to "ถอดออกให้หมดสิ",
        "putitin" to "ใส่เข้ามาสิ",
        "pullitout" to "เอาออกก่อน",
        "shiftover" to "ขยับไปหน่อย",
        "closeyoureyes" to "หลับตาก่อนนะ",
        "lookatme" to "มองมาที่ฉันสิ",
        // ความรู้สึกและคำอุทาน
        "feelssogood" to "รู้สึกดีจังเลย",
        "itfeelssogood" to "รู้สึกดีจังเลย",
        "itfeelsreallygood" to "รู้สึกดีมากเลย",
        "thathurts" to "เจ็บจัง",
        "ithurtsalittle" to "เจ็บนิดหน่อยนะ",
        "doesithurt" to "เจ็บไหม?",
        "doesitfeelgood" to "รู้สึกดีไหม?",
        "icanttakeit" to "ฉันไม่ไหวแล้ว",
        "icanttakeitanymore" to "ไม่ไหวแล้ว",
        "nogood" to "ไม่ไหวแล้ว",
        "itsnogood" to "ไม่ไหวหรอก",
        "imgonnacum" to "จะเสร็จแล้ว",
        "imgoingtocum" to "จะเสร็จแล้ว",
        "imcoming" to "จะเสร็จแล้ว",
        "imcummin" to "จะเสร็จแล้ว",
        "imabouttocum" to "ใกล้เสร็จแล้ว",
        "itssobig" to "ใหญ่จังเลย",
        "itstoobig" to "ใหญ่เกินไปแล้ว",
        "itsbig" to "ใหญ่จัง",
        "itshard" to "แข็งจัง",
        "itssohard" to "แข็งมากเลย",
        "itssowet" to "แฉะไปหมดแล้ว",
        "itssotight" to "แน่นจังเลย",
        "itshot" to "ร้อนจัง",
        "itssowarm" to "อุ่นจังเลย",
        "itsembarrassing" to "น่าอายจังเลย",
        "itsabitembarrassing" to "น่าอายนิดหน่อยนะ",
        "rightthere" to "ตรงนั้นแหละ",
        "thatspot" to "ตรงจุดนั้นแหละ",
        "waitasecond" to "เดี๋ยวก่อนนะ",
        "holdon" to "เดี๋ยวก่อน",
        "noyoucant" to "ไม่นะ ไม่ได้หรอก",
        "stop" to "หยุดนะ",
        "stopit" to "พอแล้ว อย่าเพิ่ง",
        "itsinside" to "เข้าไปข้างในแล้ว",
        "itwentin" to "เข้าไปแล้ว",
        "isitinside" to "เข้าไปแล้วเหรอ?",
        "isitin" to "เข้าหรือยัง?",
        "itcameout" to "ออกมาแล้ว",
        "itsstillcomingout" to "ยังไหลออกมาอยู่เลย",
        "whatshouldido" to "ทำยังไงดีเนี่ย",
        "whatdoido" to "ฉันควรทำยังไงดีเนี่ย",
        "howisit" to "เป็นยังไงบ้าง?",
        "notreally" to "ไม่ค่อยนะ",
        "thatsall" to "แค่นั้นแหละ",
        "thatsright" to "ใช่เลย",
        "ohno" to "แย่แล้ว",
        "areyouready" to "พร้อมรึยัง?",
        "whatswrong" to "เป็นอะไรเหรอ?",
        "areyoualright" to "เป็นอะไรไหม?",
        "didithurt" to "เจ็บไหม?",
        "noitsnot" to "เปล่าสักหน่อย",
        "imembarrassed" to "ฉันเขินจัง",
        "itstoohard" to "มันแข็งเกินไปแล้ว",
        "isittoohard" to "มันแข็งเกินไปเหรอ?",
        "itstoohot" to "ร้อนชะมัด",
        "itsamazing" to "สุดยอดเลย",
        "whatdoyouthink" to "คิดว่าไงล่ะ",
        "youdontmind" to "ไม่รังเกียจใช่ไหม?",
        "imintrouble" to "ไม่ไหวแล้ว เสียวจะแย่",
        "thisisbad" to "แย่แล้ว ไม่ไหวแล้ว",
        "iminagoodmood" to "รู้สึกดีจังเลย",
        "letmetouchyou" to "ขอจับหน่อยนะ",
        "dontgetdirty" to "อย่าให้เลอะนะ",
        "justalittlebit" to "แค่นิดเดียวเอง",
        "justalittle" to "นิดเดียวเอง",
        "doyouloveme" to "รักฉันไหม?",
        "idoloveyou" to "ฉันรักเธอสิ",
        "icantdoitanymore" to "ฉันไม่ไหวแล้ว",
        "icant" to "ไม่ไหวแล้ว",
        "noicant" to "ไม่ได้หรอก",
        "waitaminute" to "เดี๋ยวก่อนสิ",
        "whatswrongwithyou" to "เป็นอะไรเนี่ย?",
        "thisisreallybad" to "แย่แล้ว ไม่ไหวแล้ว",
        "icantwait" to "ไม่ไหวแล้ว เดี๋ยวก่อน",
        "imabouttofaint" to "ฉันเหมือนจะเป็นลมเลย...",
        "helpme" to "ช่วยฉันด้วย...",
        "imbeggingyou" to "ฉันขอร้องล่ะ",
        "imsorrytobotheryou" to "ขอรบกวนหน่อยนะ",
        "ithinkimfine" to "ฉันว่าฉันไหวอยู่",
        "imnotthatbig" to "ไม่ได้ใหญ่อะไรขนาดนั้นหรอก",
        "idontknow" to "ไม่รู้สิ",
        "thatssad" to "น่าเศร้าจังเลยนะ",
        "itsawaste" to "เสียดายแย่เลย",
        "imusingit" to "กำลังใช้อยู่",
        "idonthateit" to "ฉันก็ไม่ได้เกลียดหรอกนะ",
        "icantseeit" to "มองไม่เห็นเลย",
        "noihavent" to "เปล่า ยังเลย",
        "doyouwanttohaveanaffair" to "อยากมีชู้ไหมล่ะ?",
        "idontwanttohaveanaffair" to "ฉันไม่อยากมีชู้หรอกนะ",
        "itsverypainful" to "เจ็บจังเลย",
        "myunderwearisalittledirty" to "กางเกงในฉันเปื้อนหน่อยน่ะ",
        "doesithurtwhenigoinside" to "เจ็บไหมตอนที่ฉันใส่เข้าไปข้างใน",
        "mm" to "อืม..."
    )

    private val ADULT_PHRASES_ZH = mapOf(
        // จังหวะและคำสั่ง
        "快点" to "เร็วอีก",
        "快一点" to "เร็วขึ้นอีกหน่อย",
        "慢一点" to "ช้าลงอีกหน่อย",
        "用力" to "แรงๆ เลย",
        "用力操" to "กระแทกแรงๆ เลย",
        "深一点" to "ลึกอีกหน่อย",
        "再深点" to "ลึกเข้าไปอีก",
        "轻一点" to "เบาๆ หน่อย",
        "轻点" to "เบาๆ หน่อย",
        "别停" to "อย่าหยุดนะ",
        "不要停" to "อย่าหยุดนะ",
        "再来" to "เอาอีก",
        "再来一次" to "อีกรอบนะ",
        "再一点" to "อีกนิดนะ",
        "别动" to "อย่าขยับนะ",
        "躺下" to "นอนลงสิ",
        "脱掉" to "ถอดออกสิ",
        "脱了" to "ถอดออกเลย",
        "插进来" to "เสียบเข้ามาสิ",
        "放进去" to "ใส่เข้าไปเลย",
        "拔出来" to "ดึงออกก่อน",
        "冲刺一下" to "เร่งจังหวะอีกนิดสิ",
        // ความรู้สึกและคำอุทาน
        "爽" to "เสียวจัง",
        "好爽" to "เสียวจังเลย",
        "太爽了" to "เสียวสุดๆ ไปเลย",
        "爽吗" to "เสียวไหม?",
        "疼吗" to "เจ็บไหม?",
        "好大" to "ใหญ่จังเลย",
        "太大了" to "ใหญ่เกินไปแล้ว",
        "好硬" to "แข็งจังเลย",
        "好湿" to "แฉะไปหมดแล้ว",
        "好紧" to "แน่นจังเลย",
        "好热" to "ร้อนจังเลย",
        "好烫" to "ร้อนจังเลย",
        "好害羞" to "น่าอายจังเลย",
        "我要射了" to "ฉันจะแตกแล้ว",
        "要射了" to "จะแตกแล้ว",
        "要去了" to "จะเสร็จแล้ว",
        "射了" to "แตกแล้ว",
        "射里面" to "แตกข้างในเลย",
        "别射里面" to "อย่าแตกข้างในนะ",
        "等一下" to "เดี๋ยวก่อน",
        "等等" to "เดี๋ยวก่อนนะ",
        "就是那里" to "ตรงนั้นแหละ",
        "那里" to "ตรงนั้น",
        "别这样" to "อย่าทำแบบนี้สิ",
        "进去了" to "เข้าไปแล้ว",
        "出来了" to "ออกมาแล้ว",
        "舔我" to "เลียให้ฉันหน่อย",
        "亲我" to "จูบฉันสิ",
        "抱紧我" to "กอดฉันแน่นๆ",
        "换个姿势" to "เปลี่ยนท่ากันเถอะ",
        "不带套" to "ไม่ใส่ถุงนะ",
        "带套" to "ใส่ถุงยางด้วย",
        "不要拍" to "อย่าถ่ายนะ"
    )

    private val ADULT_PHRASES_JA = mapOf(
        // จังหวะและคำสั่ง
        "もっと" to "เอาอีก",
        "もっと早く" to "เร็วขึ้นอีก",
        "早く" to "เร็วอีก",
        "ゆっくり" to "ช้าๆ หน่อย",
        "激しく" to "แรงๆ เลย",
        "もっと激しく" to "แรงขึ้นอีก",
        "もっと強く" to "แรงๆ อีก",
        "もっと奥" to "ลึกอีก",
        "奥まで" to "เข้ามาลึกๆ เลย",
        "優しく" to "เบาๆ หน่อยนะ",
        "止めないで" to "อย่าหยุดนะ",
        "動かないで" to "อย่าขยับนะ",
        "脱いで" to "ถอดออกสิ",
        "入れて" to "ใส่เข้ามาสิ",
        "抜いて" to "เอาออกก่อน",
        "抱いて" to "กอดฉันที",
        // ความรู้สึกและคำอุทาน
        "気持ちいい" to "รู้สึกดีจัง",
        "気持ちよすぎる" to "รู้สึกดีสุดๆ ไปเลย",
        "すごい" to "สุดยอดเลย",
        "痛い" to "เจ็บจัง",
        "いたい" to "เจ็บจัง",
        "痛くない" to "ไม่เจ็บใช่ไหม?",
        "ダメ" to "ไม่ได้นะ",
        "だめ" to "ไม่ได้นะ",
        "もうダメ" to "ไม่ไหวแล้ว",
        "やめて" to "หยุดนะ",
        "ちょっと待って" to "เดี๋ยวก่อนนะ",
        "待って" to "เดี๋ยวก่อน",
        "イク" to "จะเสร็จแล้ว",
        "いく" to "จะเสร็จแล้ว",
        "イキそう" to "ใกล้เสร็จแล้ว",
        "イッた" to "เสร็จแล้ว",
        "大きい" to "ใหญ่จัง",
        "でかい" to "ใหญ่มาก",
        "硬い" to "แข็งจัง",
        "熱い" to "ร้อนจัง",
        "恥ずかしい" to "น่าอายจังเลย",
        "そこ" to "ตรงนั้นแหละ",
        "そこいい" to "ตรงนั้นดีจัง",
        "いいよ" to "ได้เลย",
        "好き" to "ชอบจัง",
        "大好き" to "ชอบมากเลย",
        "入って" to "เข้าไปแล้ว",
        "出た" to "ออกมาแล้ว",
        "ヤバい" to "ไม่ไหวแล้ว เสียวจะแย่",
        "やばい" to "ไม่ไหวแล้ว เสียวจะแย่",
        "舐めて" to "เลียให้หน่อยสิ",
        "キスして" to "จูบฉันสิ",
        "濡れてる" to "แฉะไปหมดแล้ว",
        "きつい" to "แน่นจังเลย",
        "中に出して" to "แตกข้างในเลย",
        "中に出さないで" to "อย่าแตกข้างในนะ",
        "生でいいよ" to "ไม่ต้องใส่ถุงก็ได้"
    )
}
