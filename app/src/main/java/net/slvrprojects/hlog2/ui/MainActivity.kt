package net.slvrprojects.hlog2.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import net.slvrprojects.hlog2.Hlog2Application

class MainActivity : ComponentActivity() {

    private val viewModelFactory by lazy {
        Hlog2ViewModelFactory(application as Hlog2Application)
    }
    private val recognitionViewModel: RecognitionViewModel by viewModels { viewModelFactory }
    private val captureViewModel: CaptureViewModel by viewModels { viewModelFactory }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            Hlog2Theme {
                // Callsign recognition is the default tab; sample recording lives
                // on the second tab. The selected tab survives rotation.
                var activeTabName by rememberSaveable {
                    mutableStateOf(MainTab.RECOGNITION.name)
                }
                val activeTab = MainTab.entries.firstOrNull { it.name == activeTabName }
                    ?: MainTab.RECOGNITION

                MainScreen(
                    activeTab = activeTab,
                    onTabSelected = { tab -> activeTabName = tab.name },
                ) {
                    when (activeTab) {
                        MainTab.RECOGNITION -> RecognitionScreen(recognitionViewModel)
                        MainTab.SAMPLES -> ListenerScreen(captureViewModel)
                    }
                }
            }
        }
    }
}
