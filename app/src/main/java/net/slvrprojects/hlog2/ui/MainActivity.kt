package net.slvrprojects.hlog2.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.slvrprojects.hlog2.Hlog2Application
import net.slvrprojects.hlog2.R

class MainActivity : ComponentActivity() {

    private val viewModelFactory by lazy {
        Hlog2ViewModelFactory(application as Hlog2Application)
    }
    private val recognitionViewModel: RecognitionViewModel by viewModels { viewModelFactory }
    private val captureViewModel: CaptureViewModel by viewModels { viewModelFactory }
    private val labelingViewModel: LabelingViewModel by viewModels { viewModelFactory }
    private val updateViewModel: UpdateViewModel by viewModels { viewModelFactory }

    override fun onResume() {
        super.onResume()
        updateViewModel.onResume()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            Hlog2Theme {
                val context = LocalContext.current
                val availableUpdate by updateViewModel.update.collectAsStateWithLifecycle()

                // Recognition is temporarily hidden; sample recording is the
                // default tab and labeling is the second one. The selected tab
                // survives rotation, but a previously saved hidden tab falls
                // back to samples.
                var activeTabName by rememberSaveable {
                    mutableStateOf(MainTab.default.name)
                }
                val activeTab = MainTab.visible.firstOrNull { it.name == activeTabName }
                    ?: MainTab.default

                MainScreen(
                    activeTab = activeTab,
                    onTabSelected = { tab -> activeTabName = tab.name },
                ) {
                    when (activeTab) {
                        MainTab.RECOGNITION -> RecognitionScreen(recognitionViewModel)
                        MainTab.SAMPLES -> ListenerScreen(captureViewModel)
                        MainTab.LABELING -> LabelingScreen(labelingViewModel)
                    }
                }

                val update = availableUpdate
                if (update != null) {
                    UpdateAvailableDialog(
                        info = update,
                        onOpen = {
                            updateViewModel.dismiss()
                            val opened = runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(update.release.url)),
                                )
                            }.isSuccess
                            if (!opened) {
                                Toast.makeText(
                                    context,
                                    R.string.update_open_failed,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        onDismiss = updateViewModel::dismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdateAvailableDialog(
    info: UpdateInfo,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.update_available_title)) },
        text = {
            Text(
                stringResource(
                    R.string.update_available_text,
                    info.release.versionName,
                    info.currentVersion,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onOpen) {
                Text(stringResource(R.string.update_open_release))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.update_later))
            }
        },
    )
}
