/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import com.osfans.trime.BuildConfig
import com.osfans.trime.R
import com.osfans.trime.core.data.AppUpdateManager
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
            onUpdateClicked(fragment)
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

    private fun onUpdateClicked(fragment: Fragment) {
        val ctx = fragment.context ?: return
        when (val state = AppUpdateManager.state.value) {
            is AppUpdateManager.State.Checking -> {
                ctx.toast(R.string.app_update_checking_summary)
            }

            is AppUpdateManager.State.Downloading -> {
                AlertDialog
                    .Builder(ctx)
                    .setTitle(R.string.app_update_title)
                    .setMessage(R.string.app_update_cancel_download_message)
                    .setPositiveButton(R.string.app_update_cancel_action) { _, _ ->
                        AppUpdateManager.cancelDownload()
                    }.setNegativeButton(android.R.string.cancel, null)
                    .show()
            }

            is AppUpdateManager.State.ReadyToInstall -> {
                if (state.apkFile.isFile) {
                    promptOrLaunchInstall(fragment, state.apkFile)
                } else {
                    showUpdateAvailableDialog(fragment, state.manifest)
                }
            }

            is AppUpdateManager.State.Available -> {
                showUpdateAvailableDialog(fragment, state.manifest)
            }

            is AppUpdateManager.State.Idle,
            is AppUpdateManager.State.UpToDate,
            is AppUpdateManager.State.Failed,
            -> {
                fragment.lifecycleScope.launch {
                    when (val result = AppUpdateManager.checkForUpdate()) {
                        is AppUpdateManager.State.Available -> {
                            if (fragment.isAdded) {
                                showUpdateAvailableDialog(fragment, result.manifest)
                            }
                        }

                        is AppUpdateManager.State.UpToDate -> {
                            fragment.context?.let { activeCtx ->
                                AlertDialog
                                    .Builder(activeCtx)
                                    .setTitle(R.string.app_update_title)
                                    .setMessage(
                                        activeCtx.getString(
                                            R.string.app_update_up_to_date_dialog,
                                            result.currentVersionName,
                                        ),
                                    ).setPositiveButton(android.R.string.ok, null)
                                    .show()
                            }
                        }

                        is AppUpdateManager.State.Failed -> {
                            fragment.context?.toast(
                                fragment.getString(R.string.app_update_failed_summary, result.reason),
                            )
                        }

                        else -> {}
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(
        fragment: Fragment,
        manifest: UpdateManifest,
    ) {
        val ctx = fragment.context ?: return
        val notes = manifest.notes.ifBlank { ctx.getString(R.string.app_update_no_notes) }
        val message =
            ctx.getString(
                R.string.app_update_available_dialog_message,
                BuildConfig.VERSION_NAME,
                manifest.versionName,
                AppUpdateManager.formatMiB(manifest.size),
                notes,
            )
        AlertDialog
            .Builder(ctx)
            .setTitle(R.string.app_update_available_dialog_title)
            .setMessage(message)
            .setPositiveButton(R.string.app_update_now_action) { _, _ ->
                AppUpdateManager.startDownload(manifest) { downloadedApk ->
                    if (fragment.isAdded) {
                        promptOrLaunchInstall(fragment, downloadedApk)
                    }
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptOrLaunchInstall(
        fragment: Fragment,
        apkFile: File,
    ) {
        val ctx = fragment.context ?: return
        if (!AppUpdateManager.canInstallPackages(ctx)) {
            AlertDialog
                .Builder(ctx)
                .setTitle(R.string.app_update_permission_title)
                .setMessage(R.string.app_update_permission_message)
                .setPositiveButton(R.string.app_update_permission_action) { _, _ ->
                    runCatching {
                        ctx.startActivity(AppUpdateManager.buildUnknownSourcesIntent(ctx))
                    }.onFailure {
                        Timber.w(it, "Failed to open unknown sources settings")
                    }
                }.setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        runCatching {
            ctx.startActivity(AppUpdateManager.buildInstallIntent(ctx, apkFile))
        }.onFailure {
            Timber.e(it, "Failed to launch APK installer")
            ctx.toast(R.string.app_update_install_launch_failed)
        }
    }
}
