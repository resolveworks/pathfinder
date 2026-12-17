package works.resolve.pathfinder

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import works.resolve.pathfinder.ui.chat.ChatRoute
import works.resolve.pathfinder.ui.chat.ChatViewModel
import works.resolve.pathfinder.ui.theme.PathfinderTheme

class MainActivity : ComponentActivity() {

    private val viewModel: ChatViewModel by viewModels {
        (application as PathfinderApplication).chatViewModelFactory
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppForegrounded()
    }

    override fun onPause() {
        viewModel.onAppBackgrounded()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.identifier?.let(viewModel::openRun)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        ) {
            intent.identifier?.let(viewModel::openRun)
        }
        enableEdgeToEdge()
        setContent {
            PathfinderTheme {
                ChatRoute(viewModel)
            }
        }
    }
}
