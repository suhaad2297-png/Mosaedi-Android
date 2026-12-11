package com.mosaedi.assistant

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

object Net {
    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * هل توجد مكالمة جارية (هاتفية أو عبر تطبيق مراسلة)؟ عندها لا نبدأ ترحيبًا
     * ولا استماعًا ولا نطقًا فوق المكالمة. لا يحتاج إذن READ_PHONE_STATE:
     * وضع الصوت يكفي كمؤشر عملي على كل الأجهزة.
     */
    fun isInCall(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
    }
}
