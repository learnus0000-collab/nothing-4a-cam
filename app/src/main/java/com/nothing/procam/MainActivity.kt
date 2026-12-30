package com.nothing.procam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.nothing.procam.camera.ProCameraController
import com.nothing.procam.ui.CameraScreen
import com.nothing.procam.ui.PermissionScreen
import com.nothing.procam.ui.theme.NothingProCamTheme

class MainActivity : ComponentActivity() {

    private lateinit var cameraController: ProCameraController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        cameraController = ProCameraController(this)
        val initialGranted = hasAllPermissions()
        cameraController.initialize(initialGranted)

        setContent {
            NothingProCamTheme {
                val uiState by cameraController.uiState.collectAsState()
                var permanentlyDenied by remember { mutableStateOf(false) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    val camOk = results[Manifest.permission.CAMERA] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

                    if (camOk && micOk) {
                        permanentlyDenied = false
                        cameraController.onPermissionsGranted()
                    } else {
                        val showCamRationale = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                        val showMicRationale = shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                        permanentlyDenied = !showCamRationale && !showMicRationale
                    }
                }

                LaunchedEffect(Unit) {
                    if (!initialGranted) {
                        permissionLauncher.launch(REQUIRED_PERMISSIONS)
                    }
                }

                if (uiState.permissionsGranted) {
                    CameraScreen(
                        uiState = uiState,
                        controller = cameraController
                    )
                } else {
                    PermissionScreen(
                        permanentlyDenied = permanentlyDenied,
                        onRequestPermissions = {
                            permissionLauncher.launch(REQUIRED_PERMISSIONS)
                        },
                        onOpenSettings = {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null)
                            )
                            startActivity(intent)
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasAllPermissions() && !cameraController.uiState.value.permissionsGranted) {
            cameraController.onPermissionsGranted()
        } else {
            cameraController.onResume()
        }
    }

    override fun onPause() {
        cameraController.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        cameraController.release()
        super.onDestroy()
    }

    private fun hasAllPermissions(): Boolean {
        return REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
    }
}
