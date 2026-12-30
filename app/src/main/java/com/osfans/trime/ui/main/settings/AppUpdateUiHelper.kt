/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import com.osfans.trime.BuildConfig
import com.osfans.trime.R
import com.osfans.trime.core.data.AppUpdateManager
import com.osfans.trime.core.data.AppUpdateProtocol
import com.osfans.trime.core.data.UpdateManifest
import com.osfans.trime.util.toast
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

object AppUpdateUiHelper {
    fun createUpdatePreference(
        fragment: Fragment,
        context: Context,
    ): Preference = Preference(context).apply {
        isIconSpaceReserved = false
        setTitle(R.string.app_update_title)
        summary = summaryForState(context, AppUpdateManager.state.value)
        setOnPreferenceClickListener {
            val activity = fragment.activity as? AppCompatActivity ?: return@setOnPreferenceClickListener true
            checkAndPromptUpdate(activity)
            true
        }
    }

    fun observeState(
        fragment: Fragment,
        preference: Preference,
    ) {
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            fragment.viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppUpdateManager.state.collect { state ->
                    val ctx = fragment.context ?: return@collect
                    preference.summary = summaryForState(ctx, state)
                }
            }
        }
    }

    fun checkAndPromptUpdate(activity: AppCompatActivity) {
        if (!activity.isDialogHostAlive()) return
        when (val state = AppUpdateManager.state.value) {
            is AppUpdateManager.State.Checking -> {
                activity.toast(R.string.app_update_checking_summary)
            }

            is AppUpdateManager.State.Downloading -> {
                AlertDialog
                    .Builder(activity)
                    .setTitle(R.string.app_update_title)
                    .setMessage(R.string.app_update_cancel_download_message)
                    .setPositiveButton(R.string.app_update_cancel_action) { _, _ ->
                        AppUpdateManager.cancelDownload()
                    }.setNegativeButton(android.R.string.cancel, null)
                    .show()
            }

            is AppUpdateManager.State.ReadyToInstall -> {
                if (state.apkFile.isFile) {
                    promptOrLaunchInstall(activity, state.apkFile)
                } else {
                    showUpdateAvailableDialog(
                        activity = activity,
                        manifest = state.manifest,
                        sourceLabel = state.sourceLabel,
                        downloadUrls = state.downloadUrls,
                    )
                }
            }

            is AppUpdateManager.State.Available -> {
                showUpdateAvailableDialog(
                    activity = activity,
                    manifest = state.manifest,
                    sourceLabel = state.sourceLabel,
                    downloadUrls = state.downloadUrls,
                )
            }

            is AppUpdateManager.State.Idle,
            is AppUpdateManager.State.UpToDate,
            is AppUpdateManager.State.Failed,
            -> {
                activity.toast(R.string.app_update_checking_summary)
                activity.lifecycleScope.launch {
                    val result = AppUpdateManager.checkForUpdate()
                    if (!activity.isDialogHostAlive()) return@launch
                    when (result) {
                        is AppUpdateManager.State.Available -> {
                            showUpdateAvailableDialog(
                                activity = activity,
                                manifest = result.manifest,
                                sourceLabel = result.sourceLabel,
                                downloadUrls = result.downloadUrls,
                            )
                        }

                        is AppUpdateManager.State.UpToDate -> {
                            AlertDialog
                                .Builder(activity)
                                .setTitle(R.string.app_update_title)
                                .setMessage(
                                    activity.getString(
                                        R.string.app_update_up_to_date_dialog,
                                        result.currentVersionName,
                                    ),
                                ).setPositiveButton(android.R.string.ok, null)
                                .show()
                        }

                        is AppUpdateManager.State.Failed -> {
                            showUpdateFailedDialog(activity, result.reason)
                        }

                        else -> {}
                    }
                }
            }
        }
    }

    private fun summaryForState(
        context: Context,
        state: AppUpdateManager.State,
    ): String = when (state) {
        is AppUpdateManager.State.Idle ->
            context.getString(R.string.app_update_idle_summary, BuildConfig.VERSION_NAME)

        is AppUpdateManager.State.Checking ->
            context.getString(R.string.app_update_checking_summary)

        is AppUpdateManager.State.UpToDate ->
            context.getString(R.string.app_update_up_to_date_summary, state.currentVersionName)

        is AppUpdateManager.State.Available ->
            context.getString(
                R.string.app_update_available_summary,
                state.manifest.versionName,
                AppUpdateManager.formatMiB(state.manifest.size),
            )

        is AppUpdateManager.State.Downloading ->
            context.getString(
                R.string.app_update_downloading_summary,
                state.manifest.versionName,
                state.progressPercent,
                AppUpdateManager.formatMiB(state.downloadedBytes),
                AppUpdateManager.formatMiB(state.totalBytes),
            )

        is AppUpdateManager.State.ReadyToInstall ->
            context.getString(R.string.app_update_ready_summary, state.manifest.versionName)

        is AppUpdateManager.State.Failed ->
            context.getString(R.string.app_update_failed_summary, state.reason)
    }

    private fun showUpdateFailedDialog(
        activity: AppCompatActivity,
        reason: String,
    ) {
        if (!activity.isDialogHostAlive()) return
        AlertDialog
            .Builder(activity)
            .setTitle(R.string.app_update_failed_dialog_title)
            .setMessage(activity.getString(R.string.app_update_failed_dialog_message, reason))
            .setPositiveButton(R.string.app_update_retry_action) { _, _ ->
                checkAndPromptUpdate(activity)
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showUpdateAvailableDialog(
        activity: AppCompatActivity,
        manifest: UpdateManifest,
        sourceLabel: String = "",
        downloadUrls: List<String> = AppUpdateProtocol.buildDownloadCandidates(manifest),
    ) {
        if (!activity.isDialogHostAlive()) return
        val notes = manifest.notes.ifBlank { activity.getString(R.string.app_update_no_notes) }
        val baseMessage =
            activity.getString(
                R.string.app_update_available_dialog_message,
                BuildConfig.VERSION_NAME,
                manifest.versionName,
                AppUpdateManager.formatMiB(manifest.size),
                notes,
            )
        val message =
            if (sourceLabel.isNotBlank()) {
                "$baseMessage\n\n${activity.getString(R.string.app_update_source_line, sourceLabel)}"
            } else {
                baseMessage
            }
        AlertDialog
            .Builder(activity)
            .setTitle(R.string.app_update_available_dialog_title)
            .setMessage(message)
            .setPositiveButton(R.string.app_update_now_action) { _, _ ->
                AppUpdateManager.startDownload(
                    manifest = manifest,
                    downloadUrls = downloadUrls,
                    sourceLabel = sourceLabel,
                ) { downloadedApk ->
                    if (activity.isDialogHostAlive()) {
                        promptOrLaunchInstall(activity, downloadedApk)
                    }
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptOrLaunchInstall(
        activity: AppCompatActivity,
        apkFile: File,
    ) {
        if (!activity.isDialogHostAlive()) return
        if (!AppUpdateManager.canInstallPackages(activity)) {
            AlertDialog
                .Builder(activity)
                .setTitle(R.string.app_update_permission_title)
                .setMessage(R.string.app_update_permission_message)
                .setPositiveButton(R.string.app_update_permission_action) { _, _ ->
                    runCatching {
                        activity.startActivity(AppUpdateManager.buildUnknownSourcesIntent(activity))
                    }.onFailure {
                        Timber.w(it, "Failed to open unknown sources settings")
                    }
                }.setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        runCatching {
            activity.startActivity(AppUpdateManager.buildInstallIntent(activity, apkFile))
        }.onFailure {
            Timber.e(it, "Failed to launch APK installer")
            activity.toast(R.string.app_update_install_launch_failed)
        }
    }

    private fun AppCompatActivity.isDialogHostAlive(): Boolean = !isFinishing && !isDestroyed
}
