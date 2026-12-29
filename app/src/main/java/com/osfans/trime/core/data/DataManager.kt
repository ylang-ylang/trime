/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import android.content.res.AssetManager
import com.osfans.trime.TrimeApplication
import com.osfans.trime.util.FileUtils
import com.osfans.trime.util.appContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object DataManager {
    private const val DATA_CHECKSUMS_NAME = "checksums.json"
    private const val LOCAL_CHECKSUMS_NAME = ".checksums.json"

    private val lock = ReentrantLock()

    private val json by lazy { Json }

    private fun deserializeDataChecksums(raw: String): DataChecksums = json.decodeFromString<DataChecksums>(raw)

    private fun serializeDataChecksums(checksums: DataChecksums): String = json.encodeToString(checksums)

    private fun AssetManager.dataChecksums(): DataChecksums = open(DATA_CHECKSUMS_NAME)
        .bufferedReader()
        .use { it.readText() }
        .let { deserializeDataChecksums(it) }

    private val externalFilesDir get() = TrimeApplication.getInstance().externalFilesDir

    val sharedDataDir = File(externalFilesDir, "shared").also { it.mkdirs() }
    val userDataDir = File(externalFilesDir, "rime").also { it.mkdirs() }

    val prebuiltDataDir = File(sharedDataDir, "build")
    val stagingDir = File(userDataDir, "build")

    /**
     * Return the absolute path of the compiled config file
     * based on given resource id.
     *
     * @param resourceId usually equals the config file name without the extension
     * @return the absolute path of the compiled config file
     */
    @JvmStatic
    fun resolveDeployedResourcePath(resourceId: String): String {
        val defaultPath = File(stagingDir, "$resourceId.yaml")
        if (!defaultPath.exists()) {
            val fallbackPath = File(prebuiltDataDir, "$resourceId.yaml")
            if (fallbackPath.exists()) return fallbackPath.absolutePath
        }
        return defaultPath.absolutePath
    }

    fun sync(): Boolean = lock.withLock {
        // Co-locate checksums with the active externalFilesDir so Direct Boot (DE)
        // and unlocked (CE) storage tracks its own synced state independently.
        val destChecksumsFile = File(externalFilesDir, LOCAL_CHECKSUMS_NAME)
        val oldChecksums =
            destChecksumsFile
                .runCatching { deserializeDataChecksums(bufferedReader().use { it.readText() }) }
                .getOrElse { DataChecksums("", emptyMap()) }

        val newChecksums = appContext.assets.dataChecksums()
        val diffs = DataDiff.diff(oldChecksums, newChecksums)
        if (diffs.isEmpty()) {
            Timber.d("DataManager already up to date")
            return false
        }

        diffs.sortedByDescending { it.ordinal }.forEach {
            Timber.d("Diff: $it")
            when (it) {
                is DataDiff.CreateFile,
                is DataDiff.UpdateFile,
                -> appContext.assets.copyFile(it.path)

                is DataDiff.DeleteDir,
                is DataDiff.DeleteFile,
                -> removePath(it.path).getOrThrow()
            }
        }

        purgeStaleThemeCaches(stagingDir, diffs.map { it.path })

        destChecksumsFile.parentFile?.mkdirs()
        destChecksumsFile.bufferedWriter().use {
            it.write(serializeDataChecksums(newChecksums))
        }

        Timber.d("Synced ${diffs.size} asset change(s)!")
        true
    }

    private fun AssetManager.copyFile(filename: String) {
        open(filename).use { i ->
            File(externalFilesDir, filename)
                .also { it.parentFile?.mkdirs() }
                .outputStream()
                .use { o -> i.copyTo(o) }
        }
    }

    private fun removePath(path: String) = FileUtils.delete(externalFilesDir.resolve(path))
}

internal fun extractAffectedThemeIds(paths: Iterable<String>): Set<String> = buildSet {
    for (rawPath in paths) {
        val fileName = rawPath.substringAfterLast('/')
        when {
            fileName.endsWith(".trime.custom.yaml") ->
                add(fileName.removeSuffix(".custom.yaml"))

            fileName.endsWith(".trime.yaml") ->
                add(fileName.removeSuffix(".yaml"))

            fileName == "trime.custom.yaml" || fileName == "trime.yaml" ->
                add("trime")
        }
    }
}

internal fun purgeStaleThemeCaches(
    targetStagingDir: File,
    changedPaths: Iterable<String>,
): List<File> {
    val purged = mutableListOf<File>()
    for (themeId in extractAffectedThemeIds(changedPaths)) {
        val cacheFile = File(targetStagingDir, "$themeId.yaml")
        if (cacheFile.isFile && cacheFile.delete()) {
            Timber.i("Purged stale deployed theme cache: %s", cacheFile.absolutePath)
            purged += cacheFile
        }
    }
    return purged
}
