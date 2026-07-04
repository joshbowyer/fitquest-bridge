package com.fitquest.bridge

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Persistent settings + token storage for FitQuestBridge.
 *
 * Storage model on rooted devices: the app uses `su` to read GB's
 * app-private external files dir directly at
 *   /sdcard/Android/data/nodown.gadgetbridge/files/{mac}/{TYPE}/{YEAR}/{file}.fit
 * because Android 11+ scoped storage blocks the unprivileged
 * process even with MANAGE_EXTERNAL_STORAGE granted. On non-
 * rooted devices the su paths are no-ops; users can reconfigure
 * GB's AutoExport FIT to write to a public dir if they want the
 * bridge to work without root.
 *
 * The encrypted prefs hold the bearer token; the rest of the
 * settings (package name, last upload, last error) are
 * non-sensitive and live in plain SharedPreferences so a
 * keystore change between installs doesn't lock us out.
 */
class Settings private constructor(private val prefs: SharedPreferences) {

    val serverUrl: String?
        get() = prefs.getString(KEY_SERVER_URL, null)

    /**
     * Gadgetbridge's application id. Defaults to the F-Droid /
     * Play Store release; forks may use a different id. The
     * watch path is derived from this — the bridge reads from
     * `/sdcard/Android/data/{gbPackageName}/files/...`.
     */
    val gbPackageName: String
        get() = prefs.getString(KEY_GB_PACKAGE, DEFAULT_GB_PACKAGE) ?: DEFAULT_GB_PACKAGE

    val bearerToken: String?
        get() = prefs.getString(KEY_BEARER, null)

    val username: String?
        get() = prefs.getString(KEY_USERNAME, null)

    val lastUploadAt: Long
        get() = prefs.getLong(KEY_LAST_UPLOAD, 0L)

    val lastErrorMessage: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)

    /**
     * Persistent set of file paths we've already uploaded. Loaded
     * by [FitFileObserver] on startup so the next walk's diff is
     * correct without re-uploading history. Updated after each
     * batch of new uploads. Periodically pruned to remove paths
     * that no longer exist on disk (handled by the observer).
     */
    fun getKnownFilePaths(): Set<String> =
        prefs.getStringSet(KEY_KNOWN_FILE_PATHS, emptySet())?.toSet() ?: emptySet()

    fun setKnownFilePaths(paths: Set<String>) {
        // SharedPreferences.getStringSet returns a mutable view of
        // the same instance; copy defensively so callers can
        // keep mutating their set without surprising us.
        prefs.edit().putStringSet(KEY_KNOWN_FILE_PATHS, HashSet(paths)).apply()
    }

    fun addKnownFilePaths(paths: Set<String>) {
        if (paths.isEmpty()) return
        val merged = getKnownFilePaths().toMutableSet().apply { addAll(paths) }
        prefs.edit().putStringSet(KEY_KNOWN_FILE_PATHS, merged).apply()
    }

    /**
     * Prune persisted paths that are NOT in [stillPresent]. Used
     * by the observer to keep the persisted set bounded as files
     * come and go from the watch dir.
     */
    fun pruneKnownFilePaths(stillPresent: Set<String>) {
        val current = getKnownFilePaths()
        val pruned = current intersect stillPresent
        if (pruned.size != current.size) {
            prefs.edit().putStringSet(KEY_KNOWN_FILE_PATHS, pruned).apply()
        }
    }

    fun setServer(url: String) = prefs.edit().putString(KEY_SERVER_URL, url).apply()
    fun setGbPackageName(name: String) = prefs.edit().putString(KEY_GB_PACKAGE, name).apply()

    /**
     * True iff the user has the "All files access" toggle
     * (MANAGE_EXTERNAL_STORAGE) on. Pre-R is always true (legacy
     * storage is automatic). On R+ this is what the OS-level
     * permission check uses to gate file access; the bridge also
     * uses `su` to read GB's app-private dir on rooted devices,
     * which doesn't depend on this flag.
     */
    fun hasStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        return try {
            android.os.Environment.isExternalStorageManager()
        } catch (e: Exception) {
            false
        }
    }
    fun setCredentials(username: String, token: String) = prefs.edit()
        .putString(KEY_USERNAME, username)
        .putString(KEY_BEARER, token)
        .apply()
    fun recordUpload(at: Long) = prefs.edit().putLong(KEY_LAST_UPLOAD, at).apply()
    fun recordError(message: String?) = prefs.edit().putString(KEY_LAST_ERROR, message).apply()

    /**
     * Whether the initial post-install scan has completed.
     * False on a fresh install -- the bridge uses this to skip
     * the freshness window on its first poll so historical
     * accumulated files (modified days/weeks ago, never within
     * the last 60 min) get uploaded on day-one instead of being
     * silently skipped as "too old." After the first successful
     * walk the flag flips to true and the freshness window
     * applies normally.
     */
    val firstScanComplete: Boolean
        get() = prefs.getBoolean(KEY_FIRST_SCAN_COMPLETE, false)
    fun setFirstScanComplete(value: Boolean) =
        prefs.edit().putBoolean(KEY_FIRST_SCAN_COMPLETE, value).apply()
    fun clear() = prefs.edit().clear().apply()

    /**
     * Probe: best-effort diagnostic for the in-app status block.
     * Returns whether the unprivileged process can list the GB
     * files dir. On rooted devices with su, this returns false
     * even though the bridge works fine via su — that's expected
     * and we explain in the status text.
     */
    fun probeGbFilesDir(): GbDirProbe {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return GbDirProbe(true, 0, 0, 0, "(pre-R, no scoping)")
        }
        val pkg = gbPackageName
        val sdcard = Environment.getExternalStorageDirectory()?.absolutePath
            ?: return GbDirProbe(false, 0, 0, 0, "(no external storage)")
        val root = java.io.File("$sdcard/Android/data/$pkg/files")
        Log.i("FitQuestBridge", "probe: package=$pkg sdcard=$sdcard root=$root")
        if (!root.isDirectory) {
            return GbDirProbe(false, 0, 0, 0, root.absolutePath)
        }
        // (1) Probe at the root with `listFiles()`. Strictest call —
        // returns null on SecurityException. `walkTopDown` would
        // silently skip past this and return 0, which is the case
        // we need to distinguish from "dir is empty."
        val rootList = try {
            root.listFiles()
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            null
        }
        val rootListable = rootList != null
        val subdirCount = rootList?.count { it.isDirectory } ?: 0
        // (2) Recursive walk for .fit count + total file count.
        val fitFiles = try {
            root.walkTopDown()
                .maxDepth(5)
                .count { it.isFile && it.name.endsWith(".fit", ignoreCase = true) }
        } catch (e: Exception) {
            -1
        }.coerceAtLeast(0)
        val totalFiles = try {
            root.walkTopDown().maxDepth(5).count { it.isFile }
        } catch (e: Exception) {
            -1
        }.coerceAtLeast(0)
        return GbDirProbe(
            rootListable = rootListable,
            subdirCount = subdirCount,
            totalFiles = totalFiles,
            fitFiles = fitFiles,
            resolvedPath = root.absolutePath,
        )
    }

    data class GbDirProbe(
        val rootListable: Boolean,
        val subdirCount: Int,
        val totalFiles: Int,
        val fitFiles: Int,
        val resolvedPath: String = "",
    ) {
        /**
         * One-line human summary. Distinguishes "OS is blocking
         * us" from "dir is just empty" so the status text can
         * tell the user the right thing.
         */
        fun describe(): String = buildString {
            if (!rootListable) {
                append("scoped (OS blocks unprivileged list; bridge uses su instead)")
            } else if (subdirCount == 0) {
                append("root OK, no subdirs (Gadgetbridge hasn't synced yet)")
            } else if (totalFiles == 0) {
                append("root OK, $subdirCount subdirs, but walk found 0 files")
            } else {
                append("root OK, $subdirCount subdirs, $totalFiles total files, $fitFiles .fit files")
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "fitquest_bridge_prefs"
        private const val SECURE_NAME = "fitquest_bridge_secure"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_GB_PACKAGE = "gb_package"
        private const val KEY_BEARER = "bearer"
        private const val KEY_USERNAME = "username"
        private const val KEY_LAST_UPLOAD = "last_upload_at"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_KNOWN_FILE_PATHS = "known_file_paths"
        private const val KEY_FIRST_SCAN_COMPLETE = "first_scan_complete"

        /**
         * Default Gadgetbridge application id. F-Droid and Play
         * Store both ship under this package. Fork authors can
         * override the value from the Settings screen.
         */
        const val DEFAULT_GB_PACKAGE = "nodomain.freeyourgadget.gadgetbridge"

        @Volatile private var instance: Settings? = null

        fun get(context: Context): Settings = instance ?: synchronized(this) {
            instance ?: build(context).also { instance = it }
        }

        private fun build(context: Context): Settings {
            val app = context.applicationContext
            val plain: SharedPreferences =
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val secure: SharedPreferences = try {
                val masterKey = MasterKey.Builder(app)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    app,
                    SECURE_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (e: Exception) {
                plain
            }
            return Settings(secure)
        }
    }
}