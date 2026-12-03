package com.fileuc.mobile.security

import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

data class StoredPc(
    val pcId: String,
    val pcName: String,
    val endpoint: String,
    val certFp: String,
    val deviceToken: String,
    val pairedAtUnix: Long
)

data class PendingUnpair(
    val pcId: String,
    val endpoint: String,
    val certFp: String,
    val deviceToken: String
)

data class TransferHistoryItem(
    val id: String,
    val title: String,
    val detail: String,
    val timestampMs: Long,
    val isOutgoing: Boolean,
    val fileNames: List<String> = emptyList(),
    val actionType: String = "",
    val actionTarget: String = "",
    val mimeType: String = ""
)

class DeviceStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences get() = getSharedPrefs(appContext)

    private fun callProvider(method: String, extras: Bundle? = null): Bundle? {
        repeat(2) { attempt ->
            val res = runCatching {
                appContext.contentResolver.call(
                    DeviceStoreProvider.authorityUri(appContext),
                    method,
                    null,
                    extras
                )
            }.getOrNull()
            if (res != null) return res
            if (attempt == 0) runCatching { Thread.sleep(25L) }
        }
        return null
    }

    fun getOrCreateMobileId(): String {
        if (!DeviceStoreProvider.isHostProcess) {
            return callProvider(DeviceStoreProvider.METHOD_GET_MOBILE_ID)
                ?.getString(DeviceStoreProvider.KEY_STR)
                ?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString()
        }
        return synchronized(LOCK) {
            val existing = prefs.getString(KEY_MOBILE_ID, null)
            if (!existing.isNullOrBlank()) return@synchronized existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_MOBILE_ID, created).apply()
            created
        }
    }

    fun getDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return if (model.startsWith(manufacturer, ignoreCase = true) || manufacturer.isEmpty()) {
            model.ifEmpty { "Android Phone" }
        } else {
            "$manufacturer $model"
        }
    }

    fun getPairedPcs(): List<StoredPc> {
        if (!DeviceStoreProvider.isHostProcess) {
            val json = callProvider(DeviceStoreProvider.METHOD_GET_PCS)
                ?.getString(DeviceStoreProvider.KEY_JSON)
            if (json != null) {
                return decodePcs(json).also { uiCachedPcs = it }
            }
            return uiCachedPcs.orEmpty()
        }
        cachedPcs?.let { return it }
        return synchronized(LOCK) {
            cachedPcs?.let { return it }
            val parsed = decodePcs(prefs.getString(KEY_PAIRED_PCS, null))
            cachedPcs = parsed
            parsed
        }
    }

    fun savePairedPc(pc: StoredPc) {
        if (!DeviceStoreProvider.isHostProcess) {
            if (callProvider(
                    DeviceStoreProvider.METHOD_SAVE_PC,
                    Bundle().apply { putString(DeviceStoreProvider.KEY_JSON, encodePcs(listOf(pc))) }
                ) != null
            ) {
                uiCachedPcs = null
            }
            return
        }
        synchronized(LOCK) {
            val list = getPairedPcs().filterNot { it.pcId == pc.pcId }.toMutableList()
            list.add(0, pc)
            persistPcs(list)
            removePendingUnpair(pc.pcId)
        }
    }

    fun renamePairedPc(pcId: String, newName: String) {
        if (!DeviceStoreProvider.isHostProcess) {
            if (callProvider(
                    DeviceStoreProvider.METHOD_RENAME_PC,
                    Bundle().apply {
                        putString(DeviceStoreProvider.KEY_ID, pcId)
                        putString(DeviceStoreProvider.KEY_STR, newName)
                    }
                ) != null
            ) {
                uiCachedPcs = null
            }
            return
        }
        synchronized(LOCK) {
            val trimmed = newName.trim()
            if (trimmed.isEmpty()) return
            val list = getPairedPcs().map { pc ->
                if (pc.pcId == pcId) pc.copy(pcName = trimmed) else pc
            }
            persistPcs(list)
        }
    }

    fun updatePcEndpoint(pcId: String, newEndpoint: String) {
        if (newEndpoint.isBlank()) return
        if (!DeviceStoreProvider.isHostProcess) {
            val cached = uiCachedPcs
            if (cached != null && cached.none { it.pcId == pcId }) return
            if (cached != null && cached.any { it.pcId == pcId && it.endpoint == newEndpoint }) return
            callProvider(
                DeviceStoreProvider.METHOD_UPDATE_ENDPOINT,
                Bundle().apply {
                    putString(DeviceStoreProvider.KEY_ID, pcId)
                    putString(DeviceStoreProvider.KEY_STR, newEndpoint)
                }
            )
            return
        }
        synchronized(LOCK) {
            val current = getPairedPcs()
            val existing = current.firstOrNull { it.pcId == pcId } ?: return
            if (existing.endpoint == newEndpoint) return
            val list = current.map { pc ->
                if (pc.pcId == pcId) pc.copy(endpoint = newEndpoint) else pc
            }
            persistPcs(list)
        }
    }

    fun removePairedPc(pcId: String) {
        if (!DeviceStoreProvider.isHostProcess) {
            if (callProvider(
                    DeviceStoreProvider.METHOD_REMOVE_PC,
                    Bundle().apply { putString(DeviceStoreProvider.KEY_ID, pcId) }
                ) != null
            ) {
                uiCachedPcs = null
            }
            return
        }
        synchronized(LOCK) {
            persistPcs(getPairedPcs().filterNot { it.pcId == pcId })
            val currentSelected = getSelectedPcIds()
            if (currentSelected.contains(pcId)) {
                setSelectedPcIds(currentSelected - pcId)
            }
        }
    }

    fun getSelectedPcIds(): Set<String> {
        if (!DeviceStoreProvider.isHostProcess) {
            return callProvider(DeviceStoreProvider.METHOD_GET_SELECTED_PCS)
                ?.getStringArrayList(DeviceStoreProvider.KEY_NAMES)
                ?.toSet()
                ?: emptySet()
        }
        cachedSelectedPcIds?.let { return it }
        return synchronized(LOCK) {
            cachedSelectedPcIds?.let { return it }
            val parsed = decodeStringSet(prefs.getString(KEY_SELECTED_PC_IDS, null))
            cachedSelectedPcIds = parsed
            parsed
        }
    }

    fun setSelectedPcIds(ids: Set<String>) {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(
                DeviceStoreProvider.METHOD_SET_SELECTED_PCS,
                Bundle().apply { putStringArrayList(DeviceStoreProvider.KEY_NAMES, ArrayList(ids)) }
            )
            return
        }
        synchronized(LOCK) {
            val cleaned = ids.filter { it.isNotBlank() }.toSet()
            cachedSelectedPcIds = cleaned
            prefs.edit().putString(KEY_SELECTED_PC_IDS, JSONArray(cleaned.toList()).toString()).apply()
        }
    }

    fun isBackgroundSyncEnabled(): Boolean {
        if (!DeviceStoreProvider.isHostProcess) {
            return callProvider(DeviceStoreProvider.METHOD_IS_BG_SYNC)
                ?.getBoolean(DeviceStoreProvider.KEY_BOOL, true)
                ?: true
        }
        cachedBgSync?.let { return it }
        return synchronized(LOCK) {
            cachedBgSync?.let { return it }
            val enabled = prefs.getBoolean(KEY_BG_SYNC_ENABLED, true)
            cachedBgSync = enabled
            enabled
        }
    }

    fun setBackgroundSyncEnabled(enabled: Boolean) {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(
                DeviceStoreProvider.METHOD_SET_BG_SYNC,
                Bundle().apply { putBoolean(DeviceStoreProvider.KEY_BOOL, enabled) }
            )
            return
        }
        synchronized(LOCK) {
            cachedBgSync = enabled
            prefs.edit().putBoolean(KEY_BG_SYNC_ENABLED, enabled).apply()
        }
    }

    fun getPendingUnpairs(): List<PendingUnpair> {
        if (!DeviceStoreProvider.isHostProcess) {
            return callProvider(DeviceStoreProvider.METHOD_GET_PENDING_UNPAIRS)
                ?.getString(DeviceStoreProvider.KEY_JSON)
                ?.let { decodePendingUnpairs(it) }
                ?: emptyList()
        }
        return synchronized(LOCK) {
            decodePendingUnpairs(prefs.getString(KEY_PENDING_UNPAIRS, null))
        }
    }

    fun enqueuePendingUnpair(pc: StoredPc) {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(
                DeviceStoreProvider.METHOD_ENQUEUE_PENDING_UNPAIR,
                Bundle().apply { putString(DeviceStoreProvider.KEY_JSON, encodePcs(listOf(pc))) }
            )
            return
        }
        synchronized(LOCK) {
            val list = getPendingUnpairs().filterNot { it.pcId == pc.pcId }.toMutableList()
            list.add(PendingUnpair(pc.pcId, pc.endpoint, pc.certFp, pc.deviceToken))
            persistPendingUnpairs(list)
        }
    }

    fun removePendingUnpair(pcId: String) {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(
                DeviceStoreProvider.METHOD_REMOVE_PENDING_UNPAIR,
                Bundle().apply { putString(DeviceStoreProvider.KEY_ID, pcId) }
            )
            return
        }
        synchronized(LOCK) {
            val current = getPendingUnpairs()
            if (current.any { it.pcId == pcId }) {
                persistPendingUnpairs(current.filterNot { it.pcId == pcId })
            }
        }
    }

    private fun persistPendingUnpairs(list: List<PendingUnpair>) {
        prefs.edit().putString(KEY_PENDING_UNPAIRS, encodePendingUnpairs(list)).apply()
    }

    private fun persistPcs(list: List<StoredPc>) {
        cachedPcs = list
        prefs.edit().putString(KEY_PAIRED_PCS, encodePcs(list)).apply()
        runCatching {
            appContext.contentResolver.notifyChange(DeviceStoreProvider.pcsUri(appContext), null)
        }
        mainHandler.post {
            pcsListeners.forEach { it() }
        }
    }

    fun getHistory(): List<TransferHistoryItem> {
        if (!DeviceStoreProvider.isHostProcess) {
            return callProvider(DeviceStoreProvider.METHOD_GET_HISTORY)
                ?.getString(DeviceStoreProvider.KEY_JSON)
                ?.let { decodeHistory(it) }
                ?: emptyList()
        }
        cachedHistory?.let { return it }
        return synchronized(LOCK) {
            cachedHistory?.let { return it }
            val parsed = decodeHistory(prefs.getString(KEY_HISTORY, null))
            cachedHistory = parsed
            parsed
        }
    }

    fun addHistory(
        title: String,
        detail: String,
        isOutgoing: Boolean,
        fileNames: List<String> = emptyList(),
        actionType: String = "",
        actionTarget: String = "",
        mimeType: String = ""
    ) {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(
                DeviceStoreProvider.METHOD_ADD_HISTORY,
                Bundle().apply {
                    putString(DeviceStoreProvider.KEY_TITLE, title)
                    putString(DeviceStoreProvider.KEY_DETAIL, detail)
                    putBoolean(DeviceStoreProvider.KEY_BOOL, isOutgoing)
                    putStringArrayList(DeviceStoreProvider.KEY_NAMES, ArrayList(fileNames))
                    putString(DeviceStoreProvider.KEY_ACTION_TYPE, actionType)
                    putString(DeviceStoreProvider.KEY_ACTION_TARGET, actionTarget)
                    putString(DeviceStoreProvider.KEY_MIME_TYPE, mimeType)
                }
            )
            return
        }
        synchronized(LOCK) {
            val list = getHistory().toMutableList()
            list.add(
                0,
                TransferHistoryItem(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    detail = detail,
                    timestampMs = System.currentTimeMillis(),
                    isOutgoing = isOutgoing,
                    fileNames = fileNames,
                    actionType = actionType,
                    actionTarget = actionTarget,
                    mimeType = mimeType
                )
            )
            persistHistory(list.take(100))
        }
    }

    fun removeHistoryItem(id: String) {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(
                DeviceStoreProvider.METHOD_REMOVE_HISTORY,
                Bundle().apply { putString(DeviceStoreProvider.KEY_ID, id) }
            )
            return
        }
        synchronized(LOCK) {
            persistHistory(getHistory().filterNot { it.id == id })
        }
    }

    fun clearHistory() {
        if (!DeviceStoreProvider.isHostProcess) {
            callProvider(DeviceStoreProvider.METHOD_CLEAR_HISTORY)
            return
        }
        synchronized(LOCK) {
            persistHistory(emptyList())
        }
    }

    private fun persistHistory(list: List<TransferHistoryItem>) {
        cachedHistory = list
        prefs.edit().putString(KEY_HISTORY, encodeHistory(list)).apply()
        runCatching {
            appContext.contentResolver.notifyChange(DeviceStoreProvider.historyUri(appContext), null)
        }
        mainHandler.post {
            historyListeners.forEach { it() }
        }
    }

    companion object {
        private val LOCK = Any()
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
        private val historyListeners = CopyOnWriteArraySet<() -> Unit>()
        private val pcsListeners = CopyOnWriteArraySet<() -> Unit>()
        private val historyObservers = ConcurrentHashMap<() -> Unit, ContentObserver>()
        private val pcsObservers = ConcurrentHashMap<() -> Unit, ContentObserver>()

        fun addHistoryListener(context: Context, listener: () -> Unit) {
            if (DeviceStoreProvider.isHostProcess) {
                historyListeners.add(listener)
                return
            }
            val appCtx = context.applicationContext
            historyObservers.remove(listener)?.let { old ->
                runCatching { appCtx.contentResolver.unregisterContentObserver(old) }
            }
            val observer = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) {
                    listener()
                }
            }
            historyObservers[listener] = observer
            appCtx.contentResolver.registerContentObserver(
                DeviceStoreProvider.historyUri(appCtx),
                false,
                observer
            )
        }

        fun removeHistoryListener(context: Context, listener: () -> Unit) {
            historyListeners.remove(listener)
            historyObservers.remove(listener)?.let { observer ->
                runCatching { context.applicationContext.contentResolver.unregisterContentObserver(observer) }
            }
        }

        fun addPcsListener(context: Context, listener: () -> Unit) {
            if (DeviceStoreProvider.isHostProcess) {
                pcsListeners.add(listener)
                return
            }
            val appCtx = context.applicationContext
            pcsObservers.remove(listener)?.let { old ->
                runCatching { appCtx.contentResolver.unregisterContentObserver(old) }
            }
            val observer = object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) {
                    uiCachedPcs = null
                    listener()
                }
            }
            pcsObservers[listener] = observer
            appCtx.contentResolver.registerContentObserver(
                DeviceStoreProvider.pcsUri(appCtx),
                false,
                observer
            )
        }

        fun removePcsListener(context: Context, listener: () -> Unit) {
            pcsListeners.remove(listener)
            pcsObservers.remove(listener)?.let { observer ->
                runCatching { context.applicationContext.contentResolver.unregisterContentObserver(observer) }
            }
        }

        @Volatile
        private var cachedPrefs: SharedPreferences? = null

        @Volatile
        private var cachedPcs: List<StoredPc>? = null

        @Volatile
        private var uiCachedPcs: List<StoredPc>? = null

        @Volatile
        private var cachedHistory: List<TransferHistoryItem>? = null

        @Volatile
        private var cachedBgSync: Boolean? = null

        @Volatile
        private var cachedSelectedPcIds: Set<String>? = null

        private const val KEY_MOBILE_ID = "mobile_device_id"
        private const val KEY_PAIRED_PCS = "paired_pcs_json"
        private const val KEY_HISTORY = "transfer_history_json"
        private const val KEY_PENDING_UNPAIRS = "pending_unpairs_json"
        private const val KEY_BG_SYNC_ENABLED = "bg_sync_enabled"
        private const val KEY_SELECTED_PC_IDS = "selected_pc_ids_json"

        const val ACTION_OPEN_FILE = "open_file"
        const val ACTION_OPEN_FILES = "open_files"
        const val ACTION_COPY_TEXT = "copy_text"
        const val ACTION_OPEN_URL = "open_url"
        const val ACTION_OPEN_DOWNLOADS = "open_downloads"

        fun getCachedPcsOrNull(): List<StoredPc>? =
            if (DeviceStoreProvider.isHostProcess) cachedPcs else uiCachedPcs

        fun warmAsync(context: Context) {
            val appCtx = context.applicationContext
            Thread({
                runCatching {
                    val store = DeviceStore(appCtx)
                    store.getPairedPcs()
                    store.getHistory()
                    store.isBackgroundSyncEnabled()
                    store.getSelectedPcIds()
                }
            }, "fileuc-store-warmup").start()
        }

        private fun decodeStringSet(raw: String?): Set<String> {
            if (raw.isNullOrBlank()) return emptySet()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optString(idx)?.takeIf { it.isNotBlank() }
                }.toSet()
            } catch (_: Exception) {
                emptySet()
            }
        }

        fun decodePcs(raw: String?): List<StoredPc> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val id = o.optString("pcId")
                    val token = o.optString("deviceToken")
                    val fp = o.optString("certFp")
                    val endpoint = o.optString("endpoint")
                    if (id.isBlank() || token.isBlank() || fp.isBlank() || endpoint.isBlank()) {
                        null
                    } else {
                        StoredPc(
                            pcId = id,
                            pcName = o.optString("pcName", "FileUC PC"),
                            endpoint = endpoint,
                            certFp = fp,
                            deviceToken = token,
                            pairedAtUnix = o.optLong("pairedAtUnix", 0L)
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun encodePcs(list: List<StoredPc>): String {
            val arr = JSONArray()
            for (pc in list) {
                arr.put(
                    JSONObject().apply {
                        put("pcId", pc.pcId)
                        put("pcName", pc.pcName)
                        put("endpoint", pc.endpoint)
                        put("certFp", pc.certFp)
                        put("deviceToken", pc.deviceToken)
                        put("pairedAtUnix", pc.pairedAtUnix)
                    }
                )
            }
            return arr.toString()
        }

        fun decodeHistory(raw: String?): List<TransferHistoryItem> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val ts = o.optLong("timestampMs")
                    val id = o.optString("id").ifBlank { "${ts}_$idx" }
                    val namesArr = o.optJSONArray("fileNames")
                    val fileNames = if (namesArr != null) {
                        (0 until namesArr.length()).mapNotNull { i ->
                            namesArr.optString(i).takeIf { it.isNotBlank() }
                        }
                    } else {
                        emptyList()
                    }
                    TransferHistoryItem(
                        id = id,
                        title = o.optString("title"),
                        detail = o.optString("detail"),
                        timestampMs = ts,
                        isOutgoing = o.optBoolean("isOutgoing", true),
                        fileNames = fileNames,
                        actionType = o.optString("actionType", ""),
                        actionTarget = o.optString("actionTarget", ""),
                        mimeType = o.optString("mimeType", "")
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun encodeHistory(list: List<TransferHistoryItem>): String {
            val arr = JSONArray()
            for (item in list) {
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("title", item.title)
                        put("detail", item.detail)
                        put("timestampMs", item.timestampMs)
                        put("isOutgoing", item.isOutgoing)
                        if (item.fileNames.isNotEmpty()) {
                            put("fileNames", JSONArray(item.fileNames))
                        }
                        if (item.actionType.isNotEmpty()) put("actionType", item.actionType)
                        if (item.actionTarget.isNotEmpty()) put("actionTarget", item.actionTarget)
                        if (item.mimeType.isNotEmpty()) put("mimeType", item.mimeType)
                    }
                )
            }
            return arr.toString()
        }

        fun decodePendingUnpairs(raw: String?): List<PendingUnpair> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val pcId = o.optString("pcId")
                    val endpoint = o.optString("endpoint")
                    val certFp = o.optString("certFp")
                    val token = o.optString("deviceToken")
                    if (pcId.isBlank() || token.isBlank() || certFp.isBlank() || endpoint.isBlank()) {
                        null
                    } else {
                        PendingUnpair(pcId, endpoint, certFp, token)
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun encodePendingUnpairs(list: List<PendingUnpair>): String {
            val arr = JSONArray()
            for (item in list) {
                arr.put(
                    JSONObject().apply {
                        put("pcId", item.pcId)
                        put("endpoint", item.endpoint)
                        put("certFp", item.certFp)
                        put("deviceToken", item.deviceToken)
                    }
                )
            }
            return arr.toString()
        }

        private fun getSharedPrefs(context: Context): SharedPreferences {
            check(DeviceStoreProvider.isHostProcess) {
                "EncryptedSharedPreferences must only be opened inside :sync host process"
            }
            cachedPrefs?.let { return it }
            return synchronized(LOCK) {
                cachedPrefs?.let { return it }
                val created = runCatching {
                    val masterKey = MasterKey.Builder(context)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                    EncryptedSharedPreferences.create(
                        context,
                        "fileuc_secure_store",
                        masterKey,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                    )
                }.getOrElse { err ->
                    throw IllegalStateException("Encrypted credential store initialization failed", err)
                }
                cachedPrefs = created
                created
            }
        }
    }
}
