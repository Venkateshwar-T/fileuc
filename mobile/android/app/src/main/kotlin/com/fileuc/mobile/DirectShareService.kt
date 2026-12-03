package com.fileuc.mobile

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.fileuc.mobile.security.StoredPc

object DirectShareUpdater {
    const val EXTRA_DIRECT_PC_ID = "com.fileuc.mobile.EXTRA_DIRECT_PC_ID"

    fun refresh(context: Context, pcs: List<StoredPc>) {
        try {
            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
            val category = context.getString(R.string.share_shortcut_category)
            val shortcuts = pcs.take(3).map { pc ->
                val intent = Intent(context, ShareActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    putExtra(EXTRA_DIRECT_PC_ID, pc.pcId)
                }
                ShortcutInfoCompat.Builder(context, "pc_${pc.pcId}")
                    .setShortLabel(pc.pcName.take(18))
                    .setLongLabel("Send to ${pc.pcName}")
                    .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                    .setCategories(setOf(category))
                    .setIntent(intent)
                    .setLongLived(true)
                    .build()
            }
            if (shortcuts.isNotEmpty()) {
                ShortcutManagerCompat.addDynamicShortcuts(context, shortcuts)
            }
        } catch (_: Exception) {
        }
    }
}
