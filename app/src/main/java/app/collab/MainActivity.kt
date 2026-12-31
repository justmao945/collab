package app.collab

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import app.collab.security.AppLockScreen
import app.collab.session.BackgroundWork
import app.collab.ui.CollabApp
import app.collab.ui.CollabTheme
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private val viewModel: CollabViewModel by viewModels()
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private var lockResolved by mutableStateOf(false)
    private var locked by mutableStateOf(false)
    private var lockError by mutableStateOf<String?>(null)
    private var pendingWorkerId: String? = null

    private val container: AppContainer
        get() = (application as CollabApplication).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Do not set FLAG_SECURE here: it suppresses Recents previews and screenshots.
        // Provider keys stay masked; ProtectRevealedSecret secures them only while revealed.
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        resolveAppLock(freshStart = savedInstanceState == null)
        setContent {
            CollabTheme {
                when {
                    !lockResolved -> Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background),
                    )
                    locked -> AppLockScreen(error = lockError, onUnlock = ::requestUnlock)
                    else -> CollabApp(viewModel = viewModel)
                }
            }
        }
        handleDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onStart() {
        super.onStart()
        if (lockResolved) {
            container.appLockController.onForeground()
            locked = container.appLockController.locked
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) container.appLockController.onBackground()
        super.onStop()
    }

    private fun resolveAppLock(freshStart: Boolean) {
        if (!freshStart) {
            locked = container.appLockController.locked
            lockResolved = true
            navigatePendingDeepLink()
            return
        }
        val controller = container.appLockController
        if (container.stores != null) {
            // Container is already open (process warm): resolve synchronously so the first frame
            // is the real gate instead of a placeholder.
            if (controller.enabled) controller.onColdStart()
            locked = controller.locked
            lockResolved = true
            navigatePendingDeepLink()
            return
        }
        lifecycleScope.launch {
            val enabled = if (container.open()) {
                container.stores?.settings?.getAppLockEnabled() == true
            } else {
                false
            }
            controller.setEnabled(enabled)
            if (enabled) controller.onColdStart()
            locked = controller.locked
            lockResolved = true
            navigatePendingDeepLink()
        }
    }

    private fun handleDeepLink(intent: Intent?) {
        val workerId = intent?.getStringExtra(BackgroundWork.EXTRA_WORKER_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(BackgroundWork.EXTRA_WORKER_ID)
        pendingWorkerId = workerId
        navigatePendingDeepLink()
    }

    private fun navigatePendingDeepLink() {
        if (locked || !lockResolved) return
        val workerId = pendingWorkerId ?: return
        pendingWorkerId = null
        viewModel.navigate(AppRoute.WorkerDetail(workerId))
    }

    private fun requestUnlock() {
        val executor = ContextCompat.getMainExecutor(this)
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                lockError = null
                container.appLockController.unlock()
                locked = false
                navigatePendingDeepLink()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                    errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                    errorCode == BiometricPrompt.ERROR_CANCELED
                if (!cancelled) lockError = getString(R.string.applock_error_unavailable)
            }
        }
        val prompt = BiometricPrompt(this, executor, callback)
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.applock_prompt_title))
            .setSubtitle(getString(R.string.applock_prompt_subtitle))
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }
            else -> builder.setNegativeButtonText(getString(R.string.applock_cancel))
        }
        runCatching { prompt.authenticate(builder.build()) }
            .onFailure { lockError = getString(R.string.applock_error_unavailable) }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
