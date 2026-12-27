package net.slvrprojects.hlog2.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.slvrprojects.hlog2.R

/** Bottom tabs of the app: callsign recognition is the default screen. */
enum class MainTab {
    RECOGNITION,
    SAMPLES,
    LABELING,
}

@Composable
fun MainScreen(
    activeTab: MainTab,
    onTabSelected: (MainTab) -> Unit,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            content()
        }

        MainBottomBar(
            activeTab = activeTab,
            onTabSelected = onTabSelected,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun MainBottomBar(
    activeTab: MainTab,
    onTabSelected: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .padding(vertical = 12.dp),
        ) {
            MainTabItem(
                title = stringResource(R.string.tab_recognition),
                selected = activeTab == MainTab.RECOGNITION,
                onClick = { onTabSelected(MainTab.RECOGNITION) },
                modifier = Modifier.weight(1f),
            )
            MainTabItem(
                title = stringResource(R.string.tab_samples),
                selected = activeTab == MainTab.SAMPLES,
                onClick = { onTabSelected(MainTab.SAMPLES) },
                modifier = Modifier.weight(1f),
            )
            MainTabItem(
                title = stringResource(R.string.tab_labeling),
                selected = activeTab == MainTab.LABELING,
                onClick = { onTabSelected(MainTab.LABELING) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MainTabItem(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.Tab,
            )
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = title,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
