package com.fileuc.mobile.security

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * Internal-only ContentProvider pinned to the `:sync` process so all encrypted store
 * reads/writes serialize through a single process without SharedPreferences corruption.
 */
class DeviceStoreProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        isHostProcess = true
        context?.let { DeviceStore.warmAsync(it) }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle()
        val store = DeviceStore(ctx)
        val result = Bundle()
        when (method) {
            METHOD_GET_MOBILE_ID -> result.putString(KEY_STR, store.getOrCreateMobileId())
            METHOD_GET_PCS -> result.putString(KEY_JSON, DeviceStore.encodePcs(store.getPairedPcs()))
            METHOD_SAVE_PC -> {
                val pc = extras?.getString(KEY_JSON)?.let { DeviceStore.decodePcs(it).firstOrNull() }
                if (pc != null) store.savePairedPc(pc)
            }
            METHOD_RENAME_PC -> {
                val id = extras?.getString(KEY_ID).orEmpty()
                val name = extras?.getString(KEY_STR).orEmpty()
                if (id.isNotBlank()) store.renamePairedPc(id, name)
            }
            METHOD_UPDATE_ENDPOINT -> {
                val id = extras?.getString(KEY_ID).orEmpty()
                val ep = extras?.getString(KEY_STR).orEmpty()
                if (id.isNotBlank()) store.updatePcEndpoint(id, ep)
            }
            METHOD_REMOVE_PC -> {
                val id = extras?.getString(KEY_ID).orEmpty()
                if (id.isNotBlank()) store.removePairedPc(id)
            }
            METHOD_IS_BG_SYNC -> result.putBoolean(KEY_BOOL, store.isBackgroundSyncEnabled())
            METHOD_SET_BG_SYNC -> {
                store.setBackgroundSyncEnabled(extras?.getBoolean(KEY_BOOL, true) ?: true)
            }
            METHOD_GET_PENDING_UNPAIRS -> {
                result.putString(KEY_JSON, DeviceStore.encodePendingUnpairs(store.getPendingUnpairs()))
            }
            METHOD_ENQUEUE_PENDING_UNPAIR -> {
                val pc = extras?.getString(KEY_JSON)?.let { DeviceStore.decodePcs(it).firstOrNull() }
                if (pc != null) store.enqueuePendingUnpair(pc)
            }
            METHOD_REMOVE_PENDING_UNPAIR -> {
                val id = extras?.getString(KEY_ID).orEmpty()
                if (id.isNotBlank()) store.removePendingUnpair(id)
            }
            METHOD_GET_HISTORY -> result.putString(KEY_JSON, DeviceStore.encodeHistory(store.getHistory()))
            METHOD_GET_SELECTED_PCS -> {
                result.putStringArrayList(KEY_NAMES, ArrayList(store.getSelectedPcIds()))
            }
            METHOD_SET_SELECTED_PCS -> {
                val ids = extras?.getStringArrayList(KEY_NAMES).orEmpty().toSet()
                store.setSelectedPcIds(ids)
            }
            METHOD_ADD_HISTORY -> {
                val title = extras?.getString(KEY_TITLE).orEmpty()
                val detail = extras?.getString(KEY_DETAIL).orEmpty()
                val outgoing = extras?.getBoolean(KEY_BOOL, true) ?: true
                val names = extras?.getStringArrayList(KEY_NAMES).orEmpty()
                val actionType = extras?.getString(KEY_ACTION_TYPE).orEmpty()
                val actionTarget = extras?.getString(KEY_ACTION_TARGET).orEmpty()
                val mimeType = extras?.getString(KEY_MIME_TYPE).orEmpty()
                store.addHistory(title, detail, outgoing, names, actionType, actionTarget, mimeType)
            }
            METHOD_REMOVE_HISTORY -> {
                val id = extras?.getString(KEY_ID).orEmpty()
                if (id.isNotBlank()) store.removeHistoryItem(id)
            }
            METHOD_CLEAR_HISTORY -> store.clearHistory()
        }
        return result
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        @Volatile
        var isHostProcess: Boolean = false
            private set

        fun authorityUri(context: Context): Uri =
            Uri.parse("content://${context.applicationContext.packageName}.store")

        fun pcsUri(context: Context): Uri =
            Uri.parse("content://${context.applicationContext.packageName}.store/pcs")

        fun historyUri(context: Context): Uri =
            Uri.parse("content://${context.applicationContext.packageName}.store/history")

        const val KEY_STR = "s"
        const val KEY_JSON = "j"
        const val KEY_ID = "id"
        const val KEY_BOOL = "b"
        const val KEY_TITLE = "t"
        const val KEY_DETAIL = "d"
        const val KEY_NAMES = "n"
        const val KEY_ACTION_TYPE = "at"
        const val KEY_ACTION_TARGET = "au"
        const val KEY_MIME_TYPE = "mt"

        const val METHOD_GET_MOBILE_ID = "getMobileId"
        const val METHOD_GET_PCS = "getPcs"
        const val METHOD_SAVE_PC = "savePc"
        const val METHOD_RENAME_PC = "renamePc"
        const val METHOD_UPDATE_ENDPOINT = "updateEp"
        const val METHOD_REMOVE_PC = "removePc"
        const val METHOD_IS_BG_SYNC = "isBgSync"
        const val METHOD_SET_BG_SYNC = "setBgSync"
        const val METHOD_GET_PENDING_UNPAIRS = "getPendingUnpairs"
        const val METHOD_ENQUEUE_PENDING_UNPAIR = "enqueuePendingUnpair"
        const val METHOD_REMOVE_PENDING_UNPAIR = "removePendingUnpair"
        const val METHOD_GET_HISTORY = "getHistory"
        const val METHOD_ADD_HISTORY = "addHistory"
        const val METHOD_REMOVE_HISTORY = "removeHistory"
        const val METHOD_CLEAR_HISTORY = "clearHistory"
        const val METHOD_GET_SELECTED_PCS = "getSelectedPcs"
        const val METHOD_SET_SELECTED_PCS = "setSelectedPcs"
    }
}
