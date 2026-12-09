package kr.penlens.sync

import android.content.Context
import java.io.IOException
import java.util.UUID

internal object SyncInstallation {
    @Synchronized fun host(context: Context): String {
        val prefs = context.getSharedPreferences("cloud-notebooks-v1", Context.MODE_PRIVATE)
        return prefs.getString("installation", null) ?: UUID.randomUUID().toString().also {
            if (!prefs.edit().putString("installation", it).commit()) throw IOException("동기화 기기 ID를 저장하지 못했어요.")
        }
    }
}
