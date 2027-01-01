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
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.collab.session.BackgroundWork
import app.collab.ui.CollabApp
import app.collab.ui.CollabTheme

class MainActivity : FragmentActivity() {
    private val viewModel: CollabViewModel by viewModels()
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private var pendingWorkerId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Do not set FLAG_SECURE here: it suppresses Recents previews and screenshots.
        // Provider keys stay masked; ProtectRevealedSecret secures them only while revealed.
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        setContent {
            CollabTheme {
                CollabApp(viewModel = viewModel)
            }
        }
        handleDeepLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        val workerId = intent?.getStringExtra(BackgroundWork.EXTRA_WORKER_ID)
            ?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(BackgroundWork.EXTRA_WORKER_ID)
        pendingWorkerId = workerId
        navigatePendingDeepLink()
    }

    private fun navigatePendingDeepLink() {
        val workerId = pendingWorkerId ?: return
        pendingWorkerId = null
        viewModel.openDeepLink(AppRoute.WorkerDetail(workerId))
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
