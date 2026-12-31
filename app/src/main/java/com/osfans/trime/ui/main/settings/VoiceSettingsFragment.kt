/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.Permission
import com.hjq.permissions.XXPermissions
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegateFragment
import com.osfans.trime.ime.voice.TrimeVoiceBridge
import com.osfans.trime.ui.common.withLoadingDialog
import com.osfans.trime.util.addCategory
import com.osfans.trime.util.addPreference
import com.osfans.trime.util.toast
import io.voicebridge.core.BridgeHealthSummary
import kotlinx.coroutines.launch

class VoiceSettingsFragment : PreferenceDelegateFragment(AppPrefs.defaultInstance().voice) {
    private val voicePrefs = AppPrefs.defaultInstance().voice
    private var permissionPreference: Preference? = null

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        screen.addCategory(R.string.voice_diagnostics_category) {
            isIconSpaceReserved = false
            val permPref =
                Preference(ctx).apply {
                    isIconSpaceReserved = false
                    isSingleLineTitle = false
                    setTitle(R.string.voice_permission_status)
                    setOnPreferenceClickListener {
                        requestRecordAudioPermission()
                        true
                    }
                }
            permissionPreference = permPref
            addPreference(permPref)

            addPreference(
                R.string.voice_test_connection,
                R.string.voice_test_connection_summary,
            ) {
                runConnectionTest()
            }
        }
        refreshPermissionSummary()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionSummary()
    }

    override fun onDestroyView() {
        permissionPreference = null
        super.onDestroyView()
    }

    private fun refreshPermissionSummary() {
        val ctx = context ?: return
        val granted = XXPermissions.isGranted(ctx, Permission.RECORD_AUDIO)
        permissionPreference?.setSummary(
            if (granted) {
                R.string.voice_permission_granted
            } else {
                R.string.voice_permission_not_granted
            },
        )
    }

    private fun requestRecordAudioPermission() {
        val ctx = requireContext()
        if (XXPermissions.isGranted(ctx, Permission.RECORD_AUDIO)) {
            ctx.toast(R.string.voice_permission_already_granted)
            refreshPermissionSummary()
            return
        }
        XXPermissions
            .with(ctx)
            .permission(Permission.RECORD_AUDIO)
            .request(
                object : OnPermissionCallback {
                    override fun onGranted(
                        permissions: MutableList<String>,
                        allGranted: Boolean,
                    ) {
                        refreshPermissionSummary()
                        if (allGranted) {
                            ctx.toast(R.string.voice_permission_granted)
                        }
                    }

                    override fun onDenied(
                        permissions: MutableList<String>,
                        doNotAskAgain: Boolean,
                    ) {
                        refreshPermissionSummary()
                        if (doNotAskAgain) {
                            ctx.toast(R.string.voice_permission_denied_permanently)
                            XXPermissions.startPermissionActivity(ctx, permissions)
                        } else {
                            ctx.toast(R.string.voice_permission_denied)
                        }
                    }
                },
            )
    }

    private fun runConnectionTest() {
        val ctx = requireContext()
        val enableRefine = voicePrefs.enableRefine.getValue()

        viewLifecycleOwner.lifecycleScope.launch {
            var result: BridgeHealthSummary? = null
            var failureMessage: String? = null
            withLoadingDialog(ctx, R.string.voice_test_connection_testing) {
                TrimeVoiceBridge.client.testConnection(enableRefine = enableRefine).fold(
                    onSuccess = { result = it },
                    onFailure = { failureMessage = it.message ?: it.javaClass.simpleName },
                )
            }
            if (!isAdded) return@launch
            val summary =
                result
                    ?: BridgeHealthSummary(
                        healthy = false,
                        healthError = failureMessage ?: getString(R.string.voice_error_network_generic),
                    )
            showConnectionTestDialog(summary)
        }
    }

    private fun showConnectionTestDialog(result: BridgeHealthSummary) {
        val ctx = requireContext()
        val message =
            buildString {
                if (result.healthy) {
                    val codecs = result.codecs.filter { it.isNotBlank() }
                    if (codecs.isNotEmpty()) {
                        appendLine(getString(R.string.voice_test_health_ok_codecs, codecs.joinToString(", ")))
                    } else {
                        appendLine(getString(R.string.voice_test_health_ok))
                    }
                } else {
                    appendLine(
                        getString(
                            R.string.voice_test_health_failed,
                            result.healthError ?: getString(R.string.voice_error_network_generic),
                        ),
                    )
                }

                when {
                    !result.healthy -> Unit

                    !result.tokenChecked ->
                        appendLine(getString(R.string.voice_test_auth_skipped))

                    result.authOk ->
                        appendLine(getString(R.string.voice_test_auth_ok))

                    result.authHttpCode == 401 || result.authHttpCode == 403 ->
                        appendLine(getString(R.string.voice_test_auth_invalid_token, result.authHttpCode))

                    else ->
                        appendLine(
                            getString(
                                R.string.voice_test_auth_failed,
                                result.authError ?: getString(R.string.voice_error_network_generic),
                            ),
                        )
                }

                val identity = result.policy?.identity
                if (result.healthy && result.authOk && identity != null) {
                    val userLabel =
                        identity.displayName?.takeIf { it.isNotBlank() }
                            ?: identity.resolvedUserId?.takeIf { it.isNotBlank() }
                            ?: result.client?.takeIf { it.isNotBlank() }
                    val vpMode = identity.voiceprintMode.takeIf { it.isNotBlank() } ?: "off"
                    if (userLabel != null) {
                        appendLine(getString(R.string.voice_test_bridge_identity, userLabel, vpMode))
                    }
                }

                val version = result.version?.takeIf { it.isNotBlank() }
                if (result.healthy && version != null) {
                    val protos = result.protocolVersions.joinToString("/")
                    append(
                        if (protos.isNotEmpty()) {
                            getString(R.string.voice_test_bridge_capabilities, version, protos)
                        } else {
                            getString(R.string.voice_test_bridge_version, version)
                        },
                    )
                }
            }.trimEnd()

        AlertDialog
            .Builder(ctx)
            .setTitle(R.string.voice_test_connection)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
