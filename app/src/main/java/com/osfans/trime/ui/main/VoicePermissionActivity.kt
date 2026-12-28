/*
 * SPDX-FileCopyrightText: 2026 ylang-ylang
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Window
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.Permission
import com.hjq.permissions.XXPermissions
import com.osfans.trime.R
import com.osfans.trime.util.toast

/**
 * Lightweight transparent activity launched from the IME process to request
 * [Permission.RECORD_AUDIO] via [XXPermissions], automatically finishing once
 * the user responds.
 */
class VoicePermissionActivity : Activity() {
    private var requestInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        setFinishOnTouchOutside(true)
        requestRecordAudioIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestRecordAudioIfNeeded()
    }

    private fun requestRecordAudioIfNeeded() {
        if (XXPermissions.isGranted(this, Permission.RECORD_AUDIO)) {
            finish()
            return
        }
        if (requestInFlight) return
        requestInFlight = true
        XXPermissions
            .with(this)
            .permission(Permission.RECORD_AUDIO)
            .request(
                object : OnPermissionCallback {
                    override fun onGranted(
                        permissions: MutableList<String>,
                        allGranted: Boolean,
                    ) {
                        requestInFlight = false
                        finish()
                    }

                    override fun onDenied(
                        permissions: MutableList<String>,
                        doNotAskAgain: Boolean,
                    ) {
                        requestInFlight = false
                        if (doNotAskAgain) {
                            toast(R.string.voice_permission_denied_permanently)
                            XXPermissions.startPermissionActivity(this@VoicePermissionActivity, permissions)
                        } else {
                            toast(R.string.voice_permission_denied)
                        }
                        finish()
                    }
                },
            )
    }
}
