package ai.strawberry

import ai.strawberry.ui.AssistScreen
import ai.strawberry.ui.ChatScreen
import ai.strawberry.ui.HomeScreen
import ai.strawberry.ui.SettingsScreen
import ai.strawberry.ui.theme.StrawberryTheme
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

/** Top-level destinations; plain state navigation, no navigation library. */
enum class Screen { Home, Chat, Assist, Settings }

/** Single-activity Compose shell. Task 5 adds the shared object graph. */
class MainActivity : ComponentActivity() {

    private var screen by mutableStateOf(Screen.Home)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            StrawberryTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    when (screen) {
                        Screen.Home -> HomeScreen()
                        Screen.Chat -> ChatScreen()
                        Screen.Assist -> AssistScreen()
                        Screen.Settings -> SettingsScreen()
                    }
                }
            }
        }
    }
}
