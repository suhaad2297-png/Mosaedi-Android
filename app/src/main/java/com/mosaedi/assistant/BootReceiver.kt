package com.mosaedi.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * يعيد ضمان خدمة الفتح التلقائي بعد إقلاع الهاتف وتحديث التطبيق، ويعالج
 * USER_PRESENT إن وصّله الجهاز لمستقبل المانيفست (احتياط إن كانت الخدمة ميتة).
 *
 * ملاحظات Android:
 * - بدء FGS من BOOT_COMPLETED مسموح، لكن بنوع specialUse فقط هنا؛ نوع
 *   microphone ممنوع من الإقلاع على Android 15 ولا نطلبه أبدًا من هنا.
 * - إن كان التطبيق في حالة «إيقاف قسري» أو لم يُفتح قط بعد التثبيت فلن يصل
 *   البث أصلًا؛ الحل فتح التطبيق مرة واحدة (يشرحه معالج الإعداد).
 * - كل الأفعال هنا بثوث محمية من النظام، ومع ذلك قائمة بيضاء صريحة.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                DebugLog.add(context, "boot", intent.action ?: "?")
                if (Prefs(context).autoStart) {
                    val ok = ScreenOnService.start(context)
                    DebugLog.add(context, "boot", "بدء الخدمة بعد الإقلاع/التحديث: $ok")
                }
            }
            Intent.ACTION_USER_PRESENT -> {
                // احتياط: إن كانت الخدمة حية فمستقبلها الديناميكي يعالج الحدث
                // ومنع التكرار في trigger يمنع الازدواج؛ إن كانت ميتة نعيدها ونفتح.
                if (!Prefs(context).autoStart) return
                if (!ScreenOnService.running) {
                    DebugLog.add(context, "boot", "USER_PRESENT والخدمة ميتة: إعادة بدء")
                    ScreenOnService.start(context)
                }
                ScreenOnService.handleScreenEvent(context, intent.action)
            }
            else -> Unit // فعل غير متوقع: تجاهل
        }
    }
}
