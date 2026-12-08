package com.mosaedi.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** بعد إعادة تشغيل الهاتف: أعد تشغيل خدمة الفتح التلقائي إن كان المستخدم قد فعّلها. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs(context).autoStart) {
            try { ScreenOnService.start(context) } catch (e: Exception) { /* قد يمنعه النظام */ }
        }
    }
}
