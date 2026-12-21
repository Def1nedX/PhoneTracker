package ru.def1ned.phonetracker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
fun CameraDialog(
    modes: List<CameraMode>,
    current: CameraMode,
    auto: Boolean,
    diagnostics: String,
    dismiss: () -> Unit,
    apply: (CameraMode, Boolean) -> Unit
) {
    val available = remember(modes) { modes.filter { it.fps > 0 }.distinct() }
    val bySize = remember(available) { available.sortedBy { it.fps }.groupBy { it.size } }
    var request by remember(current, auto) {
        mutableStateOf(current.copy(fps = if (auto) 0 else current.fps))
    }
    val automatic = request.fps == 0
    val target = remember(request, available) { request.rank(available).firstOrNull() }
    val colors = MaterialTheme.colorScheme
    val styles = MaterialTheme.typography

    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = colors.surface,
        title = { Text("Настройки камеры") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val rate = if (current.fps > 0) "${current.fps} FPS" else "Авто"
                val suffix = if (auto && current.fps > 0) " (авто)" else ""
                Text("Текущая цель ARCore: ${current.size} · $rate$suffix")
                Text(
                    "Смена режима может сбросить калибровку.",
                    color = colors.error
                )
                if (target == null) {
                    Text("Нет доступных режимов ARCore.")
                } else {
                    Text("Разрешение", style = styles.titleSmall, color = colors.primary)
                    Column(Modifier.selectableGroup()) {
                        bySize.forEach { (size, options) ->
                            CameraChoice(size, size == target.size) {
                                request = options.first().copy(fps = request.fps)
                            }
                        }
                    }
                    Text("Целевая частота ARCore", style = styles.titleSmall, color = colors.primary)
                    Column(Modifier.selectableGroup()) {
                        CameraChoice("Авто", automatic) { request = target.copy(fps = 0) }
                        bySize.getValue(target.size).forEach { mode ->
                            CameraChoice("${mode.fps} FPS", !automatic && mode == target) {
                                request = mode
                            }
                        }
                    }
                    if (!automatic && request.fps != target.fps) {
                        Text(
                            "Для ${target.size} недоступно ${request.fps} FPS. " +
                                "Выбрана ближайшая частота: ${target.fps} FPS.",
                            color = colors.error
                        )
                    }
                }
                Text("Скоростные режимы Camera2", style = styles.titleSmall)
                Text("Только для диагностики. Эти режимы могут быть недоступны в ARCore.",
                    style = styles.bodySmall)
                Text(diagnostics.ifBlank { "Нет данных" }, style = styles.bodySmall)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Отмена") } },
        confirmButton = {
            TextButton(
                enabled = target != null,
                onClick = { target?.let { apply(it, automatic) } }
            ) { Text("Применить") }
        }
    )
}

@Composable
private fun CameraChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label)
    }
}
