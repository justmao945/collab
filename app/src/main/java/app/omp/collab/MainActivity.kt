package app.omp.collab

import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import app.omp.collab.ui.CollabApp
import app.omp.collab.ui.CollabTheme
import app.omp.collab.web.CollabWebController

class MainActivity : ComponentActivity() {

    private val viewModel: CollabViewModel by viewModels()
    private lateinit var webController: CollabWebController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WebView.setWebContentsDebuggingEnabled(false)

        webController = CollabWebController(
            context = this,
            onPageTitle = { entryId, title ->
                val current = viewModel.uiState.value
                if (current.currentEntryId == entryId && current.entries.any { it.id == entryId }) {
                    viewModel.updatePageTitle(title)
                }
            },
        )

        setContent {
            CollabTheme {
                CollabApp(
                    viewModel = viewModel,
                    webController = webController,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        webController.onResume()
    }

    override fun onPause() {
        webController.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        webController.destroy()
        super.onDestroy()
    }
}
