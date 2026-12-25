package app.collab

import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import app.collab.ui.CollabApp
import app.collab.ui.CollabTheme

class MainActivity : ComponentActivity() {

    private val viewModel: CollabViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WebView.setWebContentsDebuggingEnabled(false)

        setContent {
            CollabTheme {
                CollabApp(
                    viewModel = viewModel,
                    webController = viewModel.webController,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.webController.onResume()
    }

    override fun onPause() {
        viewModel.webController.onPause()
        super.onPause()
    }
}
