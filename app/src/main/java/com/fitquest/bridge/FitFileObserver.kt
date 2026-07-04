package com.fitquest.bridge

import android.content.Context
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Watcher for Gadgetbridge's FIT exports. Works on rooted devices
 * (the primary use case) and degrades gracefully on non-rooted
 * ones.
 *
 * GB's file sync writes every downloaded FIT — activity, sleep,
 * monitor, metrics, HRV, device, segments, etc. — to
 *   /sdcard/Android/data/nodown.gadgetbridge/files/{mac}/{TYPE}/{YEAR}/{file}.fit
 * during a normal sync (FileTransferHandler.java:202
 * `saveFileToExternalStorage`). On Android 11+ scoped storage
 * blocks the unprivileged process from reading that path even
 * with MANAGE_EXTERNAL_STORAGE; the bridge uses `su` to bypass
 * the SELinux policy and read the bytes as root.
 *
 * On rooted devices:
 *  - `walk` uses `su -c "find …"` (root can traverse the path)
 *  - `read` uses `su -c "cat … | base64"` (root can read)
 *  - the unprivileged `File.listFiles()` probe is still useful
 *    as a "is the dir even there" signal but it can't see files
 *
 * On non-rooted devices the su paths are no-ops and the bridge
 * logs a "no files found" warning — the user has to reconfigure
 * GB to write to a public dir (e.g. /sdcard/Download/) for the
 * bridge to work without root.
 *
 * Dedup key is the absolute file path so two devices writing
 * to the same dir produce two distinct entries.
 *
 * Magisk superuser notifications can be disabled in Magisk
 * Manager → Settings → Superuser notifications → off, so the
 * per-poll "superuser was granted" toast can be silenced.
 */
class FitFileObserver(
    private val context: Context,
    private val settings: Settings,
    private val api: BridgeApi,
) {
    private val tag = "FitQuestBridge"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val knownFilePaths = mutableSetOf<String>()
    private val pendingUploads = ConcurrentLinkedQueue<Pair<File, String>>()
    private val rescanMutex = Mutex()
    private var pollJob: Job? = null
    private var consecutiveZeroCount = 0

    /**
     * How often the periodic poll re-evaluates the persisted
     * known-file-paths set against the current dir contents and
     * drops any entries that no longer exist on disk. Bounds
     * the persisted set's growth — files the user deletes from
     * GB's dir (or that GB prunes) get cleaned out of the dedup
     * table every PRUNE_EVERY_POLLS polls.
     */
    private var pollsSincePrune = 0

    /**
     * Freshness window in minutes. The su-find command uses
     * `-mmin -FRESHNESS_MIN` to ignore any file older than this.
     * Safety net for the case where the persisted dedup set
     * ever gets out of sync (e.g., user clears app data, GB
     * writes a new file with a path the bridge has never seen,
     * a clock-drift issue, etc.). 60 min is generous enough to
     * catch any in-flight GB sync without dragging in historical
     * files from past syncs.
     */
    /**
     * How often the periodic poll re-evaluates the persisted
     * known-file-paths set against the current dir contents and
     * drops any entries that no longer exist on disk. Bounds
     * the persisted set's growth — files the user deletes from
     * GB's dir (or that GB prunes) get cleaned out of the dedup
     * table every PRUNE_EVERY_POLLS polls.
     */

    fun start() {
        if (!settings.hasStoragePermission()) {
            Log.w(tag, "start(): no storage permission; clearing pending and waiting")
            settings.recordError(
                "Storage permission missing. Open the bridge and grant 'All files access' " +
                "in system Settings → Apps → FitQuestBridge."
            )
            return
        }

        val rootDir = resolveGbFilesDir()
        if (rootDir == null) {
            Log.w(tag, "start(): GB files dir not found (package not installed?)")
            settings.recordError("Gadgetbridge app data not found at the expected path")
            return
        }
        if (!rootDir.isDirectory) {
            Log.w(tag, "start(): $rootDir is not a directory")
            settings.recordError("Gadgetbridge app data path is not a directory")
            return
        }

        // Re-apply MANAGE_EXTERNAL_STORAGE via su for good measure
        // on rooted devices. On non-rooted, this is a no-op.
        if (hasSuBinary()) {
            val packageName = context.packageName
            val out = runAsRoot("appops set $packageName MANAGE_EXTERNAL_STORAGE allow")
            if (out.first == 0) {
                Log.i(tag, "root: re-applied AppOps MANAGE_EXTERNAL_STORAGE allow")
            } else {
                Log.w(tag, "root: appops set failed (exit=${out.first}): ${out.second.trim()}")
            }
            Log.i(tag, "root: using su-based file ops")
        } else {
            Log.i(tag, "no su binary; relying on standard File API")
        }

        // 1. Initial recursive walk — populate the dedup set so
        //    we don't re-upload history on every restart. Load
        //    the persisted known-paths set from settings FIRST so
        //    the diff against the walked set is correct (we only
        //    queue paths that aren't in the persisted set).
        knownFilePaths.addAll(settings.getKnownFilePaths())
        Log.i(tag, "loaded ${knownFilePaths.size} known paths from settings")
        scope.launch {
            try {
                walkAndDiff(rootDir)
            } catch (e: SecurityException) {
                Log.w(tag, "start(): permission revoked mid-walk", e)
                settings.recordError("Storage permission was revoked. Re-grant it in Settings.")
            } catch (e: Exception) {
                Log.w(tag, "start(): initial walk failed: ${e.message}", e)
            }
        }

        // 2. Periodic poll. The 15-min cadence is "good enough"
        // for the typical GB sync (daily/weekly). The walker
        // uses su-find on rooted devices and regular File.walkTopDown
        // elsewhere.
        pollJob = scope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                try {
                    walkAndDiff(rootDir)
                } catch (e: Exception) {
                    Log.w(tag, "poll: walk failed: ${e.message}", e)
                }
                // Periodic prune: every N polls, intersect the
                // persisted known-paths set with the current dir
                // contents. Anything in the persisted set that no
                // longer exists on disk gets dropped -- bounds the
                // set growth as files come and go from the watch
                // dir. Cheap: reuses the su-find we already do for
                // the walk.
                pollsSincePrune++
                if (pollsSincePrune >= PRUNE_EVERY_POLLS) {
                    pollsSincePrune = 0
                    try {
                        val currentPaths = findFitFilesViaSu(rootDir.absolutePath)
                            .map { File(it).absolutePath }
                            .toSet()
                        val before = settings.getKnownFilePaths().size
                        settings.pruneKnownFilePaths(currentPaths)
                        val after = settings.getKnownFilePaths().size
                        if (before != after) {
                            Log.i(tag, "prune: dedup set $before -> $after entries")
                        }
                    } catch (e: Exception) {
                        Log.w(tag, "prune: ${e.message}", e)
                    }
                }
            }
        }
        Log.i(tag, "watching: ${rootDir.absolutePath} (poll every ${POLL_INTERVAL_MS / 60000}min)")
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        scope.cancel()
    }

    private fun resolveGbFilesDir(): File? {
        val packageName = settings.gbPackageName
        val sdcard = Environment.getExternalStorageDirectory()?.absolutePath
            ?: return null
        return File("$sdcard/Android/data/$packageName/files").takeIf { it.exists() || it.parentFile?.exists() == true }
    }

    private suspend fun walkAndDiff(rootDir: File) {
        rescanMutex.withLock {
            val current = mutableSetOf<String>()
            // On rooted devices, use su-find to enumerate — bypasses
            // SELinux + AppOps because the find runs as root. On
            // non-rooted devices, fall back to File.walkTopDown
            // (which will return 0 due to scoped storage, but at
            // least the bridge won't crash).
            val files: List<File> = if (hasSuBinary()) {
                val paths = findFitFilesViaSu(rootDir.absolutePath)
                Log.i(tag, "walk: su-find returned ${paths.size} paths")
                paths.map { File(it) }
            } else {
                try {
                    rootDir.walkTopDown()
                        .maxDepth(GB_FILES_MAX_DEPTH)
                        .filter { it.isFile && it.name.endsWith(".fit", ignoreCase = true) }
                        .toList()
                } catch (e: SecurityException) {
                    // Permission got revoked between hasStoragePermission()
                    // and the walk. Surface and bail.
                    throw e
                }
            }
            for (f in files) {
                current.add(f.absolutePath)
            }
            val newPaths = current - knownFilePaths

            // Diagnostic: log every walk, not just on diff. Without
            // this, "I see zero files and zero new" looks identical
            // to "the walker never runs" from logcat. One log line
            // per poll tells the user exactly what the walker saw.
            Log.i(
                tag,
                "walk: rootDir=$rootDir fitFiles=${files.size} knownTotal=${knownFilePaths.size} new=${newPaths.size}",
            )

            // If the walker has consistently seen zero files for a
            // while, the user has almost certainly lost root or the
            // GB install moved. Surface a loud warning once, then go
            // quiet — repeating it every 5s floods logcat. The
            // notification ticker in BridgeService also re-derives
            // its subtext every minute so the user sees the hint
            // even when the app is in the background.
            if (files.isEmpty()) {
                consecutiveZeroCount++
                if (consecutiveZeroCount == 3) {
                    val permsGranted = settings.hasStoragePermission()
                    Log.w(
                        tag,
                        "walker has seen 0 files for 3 consecutive polls. " +
                            "rootDir=$rootDir " +
                            "MANAGE_EXTERNAL_STORAGE granted=$permsGranted. " +
                            "If granted=true but the dir appears empty, the " +
                            "permission was likely revoked or the path is wrong."
                    )
                    settings.recordError(
                        "Walker sees 0 .fit files. " +
                            "If on rooted device: check Magisk grant. " +
                            "If not: reconfigure GB's AutoExport FIT to write " +
                            "to a public dir (e.g. /sdcard/Download/) and update " +
                            "the package name in Settings."
                    )
                }
            } else {
                if (consecutiveZeroCount >= 3) {
                    Log.i(
                        tag,
                        "walker recovered — found ${files.size} files " +
                            "after $consecutiveZeroCount empty polls"
                    )
                    settings.recordError(null)
                }
                consecutiveZeroCount = 0
            }

            if (newPaths.isEmpty()) return@withLock
            // Persist the new paths FIRST so a crash between
            // here and the upload completing doesn't cause a
            // re-upload on next start. Worst case: the server
            // gets a duplicate POST which it dedupes via the
            // (userId, performedAt) unique index on Workout +
            // upsert on Measurement.
            knownFilePaths.addAll(newPaths)
            settings.addKnownFilePaths(newPaths)
            for (path in newPaths) {
                val file = File(path)
                pendingUploads.add(file to file.name)
                Log.i(tag, "queued new fit: ${file.name}")
            }
            drainQueue()
        }
    }

    private fun drainQueue() {
        if (scope.coroutineContext[Job]?.isActive != true) return
        // Snapshot the queue size at drain-start so the progress
        // bar shows a meaningful denominator. As uploads complete
        // pendingUploads shrinks; we report (current, total) each
        // iteration where current = 1-based index in the snapshot.
        val total = pendingUploads.size
        var done = 0
        scope.launch {
            // Tell the service we're mid-batch so the notification
            // can show a progress bar. The service resets to idle
            // when total hits 0.
            (context as? BridgeService)?.onUploadProgress(0, total)
            while (true) {
                val next = pendingUploads.poll() ?: break
                val (file, name) = next
                done++
                (context as? BridgeService)?.onUploadProgress(done, total)
                val ok = if (hasSuBinary()) {
                    // su-based read: bypasses SELinux. base64
                    // the bytes via su, decode, then upload.
                    val bytes = readFileViaSu(file.absolutePath)
                    if (bytes == null) {
                        Log.w(tag, "su-read returned null for $name")
                        false
                    } else {
                        api.uploadFitFromBytes(name, bytes)
                    }
                } else {
                    api.uploadFitFromFile(file)
                }
                if (ok) {
                    settings.recordUpload(System.currentTimeMillis())
                    Log.i(tag, "uploaded $name ($done/$total)")
                } else {
                    settings.recordError("Failed to upload $name")
                    Log.w(tag, "upload failed for $name")
                }
            }
            // Batch done -- reset notification to idle state.
            (context as? BridgeService)?.onUploadProgress(0, 0)
        }
    }

    companion object {
        /**
         * How often the periodic poll runs. 15 minutes is
         * responsive enough for typical GB syncs (daily/weekly)
         * and avoids burning the foreground-service quota with
         * useless polls. Magisk superuser notifications should
         * be disabled in Magisk Manager → Settings → Superuser
         * notifications → off, so even if the user keeps them
         * on, a poll every 15 min is bearable.
         */
        private const val POLL_INTERVAL_MS = 15L * 60L * 1000L

        /**
         * Freshness window in minutes. Only files modified within
         * the last N minutes are considered. Mitigates the
         * "ballooning file list" concern — a user with 18 months
         * of accumulated GB syncs has 100k+ files; we only ever
         * walk the ones from the last hour.
         */
        private const val FRESHNESS_MIN = 60L

        /**
         * How often the persisted dedup set is pruned (in poll
         * counts). Every 10 polls at the 15-min cadence = ~2.5 h.
         * Bounds the persisted set's growth without churn.
         */
        private const val PRUNE_EVERY_POLLS = 10

        /**
         * Cap on recursion depth. GB's layout is
         *   {root}/{mac}/{TYPE}/{YEAR}/{file}.fit  (4 deep)
         * so 5 is a safe upper bound; deeper trees are unexpected
         * and we skip them defensively.
         */
        private const val GB_FILES_MAX_DEPTH = 5

        /**
         * Common paths for the su binary on rooted Android
         * devices. Tried in order; first one that successfully
         * runs a no-op wins. We can't rely on PATH because the
         * bridge's process has a stripped PATH that usually
         * doesn't include /sbin.
         */
        private val SU_PATHS = listOf(
            "/sbin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/su",
            "/system/bin/su",
            "/system/xbin/su",
            "su",
        )

        /**
         * True iff the device has a working su binary at one of
         * the common paths. Probes each path with a no-op exec
         * (`echo ok`); the first one that returns 0 wins.
         *
         * Tries each path twice — the first call right after the
         * bridge process starts can race with Magisk's daemon
         * still spinning up.
         */
        internal fun hasSuBinary(): Boolean {
            for (path in SU_PATHS) {
                for (attempt in 1..2) {
                    try {
                        val p = Runtime.getRuntime().exec(arrayOf(path, "-c", "echo ok"))
                        val finished = p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                        if (finished && p.exitValue() == 0) return true
                    } catch (e: Exception) {
                        // try next path or retry
                    }
                }
            }
            return false
        }

        /**
         * Run a shell command as root via `su -c`. Returns
         * (exitCode, combinedOutput).
         */
        internal fun runAsRoot(cmd: String): Pair<Int, String> {
            for (su in SU_PATHS) {
                try {
                    val p = Runtime.getRuntime().exec(arrayOf(su, "-c", cmd))
                    val out = StringBuilder()
                    val stdout = p.inputStream.bufferedReader()
                    val stderr = p.errorStream.bufferedReader()
                    val tOut = Thread { stdout.forEachLine { out.append(it).append('\n') } }
                    val tErr = Thread { stderr.forEachLine { out.append(it).append('\n') } }
                    tOut.start(); tErr.start()
                    val finished = p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
                    if (!finished) {
                        p.destroyForcibly()
                        continue
                    }
                    tOut.join(2000); tErr.join(2000)
                    return Pair(p.exitValue(), out.toString())
                } catch (e: Exception) {
                    // try next path
                }
            }
            return Pair(-1, "no working su binary found")
        }

        /**
         * Use `su -c "find ..."` to enumerate .fit files at
         * depth ≤ [GB_FILES_MAX_DEPTH] under [rootDirPath].
         */
        internal fun findFitFilesViaSu(rootDirPath: String): List<String> {
            // `-mmin -N` means "modified within the last N minutes".
            // The freshness window limits the walker's scope to
            // recently-written files. Anything older is either
            // historical (already uploaded by a previous bridge
            // run) or stale data we don't care about. This is a
            // safety net on top of the persisted known-paths dedup
            // set; together they handle every restart case without
            // re-uploading the entire history.
            val cmd = "find '${rootDirPath}' -maxdepth ${GB_FILES_MAX_DEPTH} " +
                "-name '*.fit' -type f -mmin -${FRESHNESS_MIN} 2>/dev/null"
            val result = runAsRoot(cmd)
            if (result.first != 0 && result.second.isBlank()) return emptyList()
            return result.second.split('\n').filter { it.isNotBlank() }
        }

        /**
         * Read a file via `su -c "cat ... | base64"`. Returns
         * the raw bytes, or null if the read failed.
         */
        internal fun readFileViaSu(path: String): ByteArray? {
            val cmd = "cat '${path}' 2>/dev/null | base64 -w 0 2>/dev/null " +
                "|| cat '${path}' 2>/dev/null | base64 2>/dev/null | tr -d '\\n'"
            val result = runAsRoot(cmd)
            if (result.first != 0 && result.second.isBlank()) return null
            val cleaned = result.second.replace("\n", "").replace("\r", "").trim()
            return try {
                android.util.Base64.decode(cleaned, android.util.Base64.DEFAULT)
            } catch (e: Exception) {
                null
            }
        }

        /**
         * Pure diff function — given the current set of `.fit`
         * absolute paths and the previously-known set, return the
         * paths that are genuinely new. Extracted so it can be
         * unit-tested without an Android runtime.
         *
         * Dedup keys are full absolute paths, so two `.fit` files
         * with the same basename under different device subdirs
         * are correctly treated as distinct.
         */
        internal fun extractNewPaths(current: Set<String>, known: Set<String>): List<String> =
            (current - known).toList()
    }
}