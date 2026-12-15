package com.mosaedi.assistant

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * بلاطة إعدادات سريعة «مساعدي: استمع» — طريقة مناداة واضحة من أي تطبيق:
 * اسحب ستارة الإعدادات السريعة واضغط البلاطة فيفتح المساعد ويستمع.
 *
 * كلمة التنبيه «مساعدي» تعمل في الخلفية ببصمة صوتية محلية (انظر
 * WakeWord وBackgroundAssistant). هذه البلاطة بديل مناداة واضح، مثل
 * زري الصوت معًا وإشعار الخدمة «استمع الآن». كلها تبدأ جلسة أمر
 * صوتية في الخلفية دون فتح واجهة التطبيق.
 */
class ListenTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val start = Runnable {
            ScreenOnService.ensureRunning(this)
            ScreenOnService.trigger(this, force = true, source = "tile")
        }
        if (isLocked) {
            // افتح القفل أولًا ثم استمع؛ لا استماع من خلف قفل الشاشة
            unlockAndRun(start)
        } else {
            start.run()
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.label = "${Prefs(this).assistantName}: استمع"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_mic)
        tile.state = if (ScreenOnService.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (ScreenOnService.running) "اضغط للاستماع" else "الخدمة متوقفة"
        }
        tile.contentDescription = "${Prefs(this).assistantName}، اضغط ليستمع إليك"
        tile.updateTile()
    }
}
