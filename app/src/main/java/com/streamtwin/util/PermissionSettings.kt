package com.streamtwin.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast

object PermissionSettings {
    fun openOverlayPermission(context: Context) {
        val packageUri = Uri.fromParts("package", context.packageName, null)
        val candidates = mutableListOf<Intent>()

        // MIUI / HyperOS deep-links first
        candidates += Intent("miui.intent.action.APP_PERM_EDITOR").apply {
            setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.PermissionsEditorActivity"
            )
            putExtra("extra_pkgname", context.packageName)
        }
        candidates += Intent("miui.intent.action.APP_PERM_EDITOR").apply {
            setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.permissions.AppPermissionsEditorActivity"
            )
            putExtra("extra_pkgname", context.packageName)
        }

        // Stock Android / Samsung / OnePlus / standard OEMs
        candidates += Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri)
        candidates += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        candidates += Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)

        context.startFirstAvailableSettingsActivity(*candidates.toTypedArray())
    }

    fun openUsageAccess(context: Context) {
        val packageUri = Uri.fromParts("package", context.packageName, null)
        context.startFirstAvailableSettingsActivity(
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                data = packageUri
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            },
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
    }

    fun openNotificationSettings(context: Context) {
        val packageUri = Uri.fromParts("package", context.packageName, null)
        context.startFirstAvailableSettingsActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra("app_package", context.packageName)
                putExtra("app_uid", context.applicationInfo.uid)
            },
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
    }

    fun openAppDetailsSettings(context: Context) {
        val packageUri = Uri.fromParts("package", context.packageName, null)
        context.startFirstAvailableSettingsActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
    }

    private fun Context.startFirstAvailableSettingsActivity(vararg intents: Intent) {
        if (this !is Activity) {
            intents.forEach { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        }

        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Try next fallback intent
            }
        }

        Toast.makeText(this, "Unable to open Android settings for this permission.", Toast.LENGTH_LONG).show()
    }
}
