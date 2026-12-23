package com.streamtwin.ui.permissions

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PictureInPicture
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.streamtwin.ui.theme.*
import com.streamtwin.util.PermissionSettings

@Composable
fun PermissionsScreen(
    onAllPermissionsGranted: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = remember(context) {
        context.getSharedPreferences("permission_prefs", Context.MODE_PRIVATE)
    }

    val runtimePermissions = remember {
        buildList {
            add(
                PermissionSpec(
                    permission = Manifest.permission.RECORD_AUDIO,
                    title = "Microphone",
                    description = "Used only when you include mic audio in streams or clips. You can mute it anytime."
                )
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(
                    PermissionSpec(
                        permission = Manifest.permission.POST_NOTIFICATIONS,
                        title = "Notifications",
                        description = "Shows active recording status so Android keeps streaming and clipping reliable.",
                        icon = Icons.Default.Notifications
                    )
                )
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
                add(
                    PermissionSpec(
                        permission = Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        title = "Storage",
                        description = "Saves clips to your StreamTwin vault on older Android versions.",
                        icon = Icons.Default.Folder
                    )
                )
            }
        }
    }

    var refreshKey by remember { mutableIntStateOf(0) }
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var lastTappedPermissions by remember { mutableStateOf<List<String>>(emptyList()) }

    val runtimePermissionStates = remember(refreshKey, runtimePermissions) {
        runtimePermissions.associateWith { spec ->
            ContextCompat.checkSelfPermission(context, spec.permission) == PackageManager.PERMISSION_GRANTED
        }
    }
    val allRuntimePermissionsGranted = runtimePermissionStates.values.all { it }

    fun openSettingsForPermission(permission: String) {
        if (permission == Manifest.permission.POST_NOTIFICATIONS) {
            PermissionSettings.openNotificationSettings(context)
        } else {
            PermissionSettings.openAppDetailsSettings(context)
        }
    }

    fun isPermanentlyBlocked(permission: String, isGranted: Boolean): Boolean {
        if (isGranted) return false
        val wasRequested = prefs.getBoolean("requested_$permission", false)
        if (!wasRequested) return false
        return activity == null || !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
    }

    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        refreshKey++
        val targetPerm = lastTappedPermissions.firstOrNull { perm ->
            val granted = results[perm] == true ||
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            !granted && (activity == null || !ActivityCompat.shouldShowRequestPermissionRationale(activity, perm))
        }
        val anyGranted = results.values.any { it }
        // If OS suppressed the dialog or user selected Don't Ask Again, route straight to Android Settings
        if (targetPerm != null && !anyGranted) {
            openSettingsForPermission(targetPerm)
        }
        lastTappedPermissions = emptyList()
    }

    fun requestOrOpenSettings(specs: List<PermissionSpec>) {
        val pending = specs.filter { runtimePermissionStates[it] != true }
        if (pending.isEmpty()) return

        val blockedSpec = pending.firstOrNull { spec ->
            isPermanentlyBlocked(spec.permission, isGranted = false)
        }
        if (blockedSpec != null && pending.size == 1) {
            openSettingsForPermission(blockedSpec.permission)
            return
        }

        val requestable = pending.filter { !isPermanentlyBlocked(it.permission, isGranted = false) }
        if (requestable.isEmpty()) {
            openSettingsForPermission(pending.first().permission)
            return
        }

        val permList = requestable.map { it.permission }
        prefs.edit().apply {
            permList.forEach { putBoolean("requested_$it", true) }
        }.apply()
        lastTappedPermissions = permList
        refreshKey++
        runtimePermissionLauncher.launch(permList.toTypedArray())
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshKey++
                hasOverlayPermission = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(allRuntimePermissionsGranted, hasOverlayPermission) {
        if (allRuntimePermissionsGranted && hasOverlayPermission) {
            onAllPermissionsGranted()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "Permissions",
                fontFamily = Manrope,
                fontWeight = FontWeight.Bold,
                fontSize = 32.sp,
                color = OnSurface,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            Text(
                "StreamTwin asks only for the permissions needed to record, save, and control clips while you play.",
                fontFamily = Inter,
                fontSize = 16.sp,
                color = OnSurfaceVariant,
                modifier = Modifier.padding(bottom = 32.dp),
                textAlign = TextAlign.Center
            )

            runtimePermissions.forEachIndexed { index, spec ->
                val isGranted = runtimePermissionStates[spec] == true
                val blocked = isPermanentlyBlocked(spec.permission, isGranted)
                val statusLabel = when {
                    isGranted -> "Granted"
                    blocked -> "Open Settings"
                    else -> "Tap to Allow"
                }
                PermissionItem(
                    icon = spec.icon,
                    title = spec.title,
                    description = spec.description,
                    statusLabel = statusLabel,
                    isGranted = isGranted,
                    requiresSettings = blocked,
                    onClick = {
                        if (!isGranted) {
                            requestOrOpenSettings(listOf(spec))
                        }
                    }
                )
                if (index != runtimePermissions.lastIndex) {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            PermissionItem(
                icon = Icons.Default.PictureInPicture,
                title = "Floating Overlay",
                description = "Shows the clip button over your selected game. Android will open StreamTwin's overlay permission page.",
                statusLabel = if (hasOverlayPermission) "Granted" else "Open Settings",
                isGranted = hasOverlayPermission,
                requiresSettings = !hasOverlayPermission,
                onClick = {
                    if (!hasOverlayPermission) {
                        PermissionSettings.openOverlayPermission(context)
                    }
                }
            )

            Spacer(modifier = Modifier.height(40.dp))

            Button(
                onClick = {
                    if (!allRuntimePermissionsGranted) {
                        requestOrOpenSettings(runtimePermissions)
                    } else if (!hasOverlayPermission) {
                        PermissionSettings.openOverlayPermission(context)
                    } else {
                        onAllPermissionsGranted()
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Primary)
            ) {
                Text(
                    "Grant Permissions",
                    color = OnPrimary,
                    fontFamily = Inter,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private data class PermissionSpec(
    val permission: String,
    val title: String,
    val description: String,
    val icon: ImageVector = Icons.Default.Mic
)

@Composable
private fun PermissionItem(
    icon: ImageVector,
    title: String,
    description: String,
    statusLabel: String,
    isGranted: Boolean,
    requiresSettings: Boolean,
    onClick: () -> Unit
) {
    val badgeColor = when {
        isGranted -> Color(0xFF4CAF50)
        requiresSettings -> StandbyAmber
        else -> Primary
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (isGranted) SurfaceContainerHigh else SurfaceContainerLowest,
        border = if (isGranted) BorderStroke(1.dp, Color(0xFF4CAF50).copy(alpha = 0.5f))
        else BorderStroke(1.dp, Outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(
                        if (isGranted) Color(0xFF4CAF50).copy(alpha = 0.2f) else SurfaceContainerHigh,
                        RoundedCornerShape(12.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isGranted) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF4CAF50))
                } else {
                    Icon(icon, contentDescription = null, tint = OnSurface)
                }
            }

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        title,
                        fontFamily = Manrope,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = OnSurface
                    )
                    Text(
                        statusLabel,
                        fontFamily = Inter,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = badgeColor,
                        modifier = Modifier
                            .background(badgeColor.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    description,
                    fontFamily = Inter,
                    fontSize = 12.sp,
                    color = OnSurfaceVariant,
                    lineHeight = 16.sp
                )
            }
        }
    }
}
