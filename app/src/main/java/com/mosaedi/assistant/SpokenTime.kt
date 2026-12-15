package com.mosaedi.assistant

import java.util.Calendar
import java.util.TimeZone

/**
 * الوقت والتاريخ من ساعة الجهاز ومنطقته الزمنية لحظة السؤال، بصياغة
 * لهجة بيضاء مفهومة. لا يُسأل الخادم ولا الذكاء الاصطناعي عن الوقت أبدًا:
 * سابقًا كانت صيغ سؤال غير مطابقة حرفيًا تذهب للذكاء الاصطناعي فيختلق
 * وقتًا غلطًا (ظهر في اختبار سها: ١٠:٤٥ صباحًا والجهاز ١:٤٠ ليلًا).
 */
object SpokenTime {

    private val hours = arrayOf(
        "اتناشر", "واحدة", "اتنين", "تلاتة", "أربعة", "خمسة",
        "ستة", "سبعة", "تمانية", "تسعة", "عشرة", "حداشر"
    )
    private val minutesOnes = arrayOf(
        "", "دقيقة", "دقيقتين", "تلات دقايق", "أربع دقايق", "خمس دقايق",
        "ست دقايق", "سبع دقايق", "تمان دقايق", "تسع دقايق", "عشر دقايق",
        "حداشر دقيقة", "اتناشر دقيقة", "تلاتاشر دقيقة", "أربعتاشر دقيقة",
        "خمستاشر دقيقة", "ستاشر دقيقة", "سبعتاشر دقيقة", "تمنتاشر دقيقة", "تسعتاشر دقيقة"
    )
    private val minutesTens = arrayOf("", "", "عشرين دقيقة", "تلاتين دقيقة", "أربعين دقيقة", "خمسين دقيقة")

    private fun minutesWord(n: Int): String = when {
        n <= 0 -> ""
        n < 20 -> minutesOnes[n]
        n % 10 == 0 -> minutesTens[n / 10]
        else -> minutesOnes[n % 10].removeSuffix(" دقيقة").removeSuffix(" دقايق") +
            " و" + minutesTens[n / 10]
    }

    /** فترة اليوم بلهجة بيضاء حسب الساعة المرجعية (0..23). */
    fun periodOf(hour24: Int): String = when (hour24) {
        in 0..3 -> "بالليل"
        in 4..11 -> "الصبح"
        in 12..14 -> "الظهر"
        in 15..17 -> "العصر"
        in 18..20 -> "المغرب"
        else -> "بالليل"
    }

    /**
     * «الساعة واحدة وأربعين دقيقة بالليل» — صياغة مباشرة لا «إلا» المعكوسة
     * التي تربك السامع ومحرك النطق. الدقائق كما هي على الساعة الرقمية.
     */
    fun format(hour24: Int, minute: Int): String {
        val h = ((hour24 % 24) + 24) % 24
        val m = minute.coerceIn(0, 59)
        val hourWord = hours[h % 12]
        val body = when {
            m == 0 -> "الساعة $hourWord بالضبط"
            m == 15 -> "الساعة $hourWord وربع"
            m == 30 -> "الساعة $hourWord ونص"
            m == 45 -> "الساعة $hourWord وخمسة وأربعين دقيقة"
            else -> "الساعة $hourWord و${minutesWord(m)}"
        }
        return "$body ${periodOf(h)}"
    }

    /** الوقت الآن من الجهاز بمنطقته الزمنية الحالية. */
    fun now(timeZone: TimeZone = TimeZone.getDefault(), atMillis: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = atMillis
        return format(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }

    private val days = arrayOf("الأحد", "الاتنين", "التلات", "الأربع", "الخميس", "الجمعة", "السبت")
    private val months = arrayOf(
        "يناير", "فبراير", "مارس", "أبريل", "مايو", "يونيو",
        "يوليو", "أغسطس", "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر"
    )

    fun today(timeZone: TimeZone = TimeZone.getDefault(), atMillis: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = atMillis
        val day = days[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val date = cal.get(Calendar.DAY_OF_MONTH)
        val month = months[cal.get(Calendar.MONTH)]
        val year = cal.get(Calendar.YEAR)
        return "اليوم $day، $date $month $year"
    }
}
