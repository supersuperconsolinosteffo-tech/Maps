package com.maps.navigator.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.maps.navigator.road.RoadDataStatus
import com.maps.navigator.road.RoadLayerSettings
import com.maps.navigator.road.TrafficServiceStatus

/**
 * Layers panel for road intelligence. It lists each switch with its current data status and the
 * required attribution, and it never implies that the data is complete.
 */
@Composable
fun RoadLayersDialog(
    layers: RoadLayerSettings,
    trafficStatus: TrafficServiceStatus,
    dataStatus: RoadDataStatus,
    onChange: ((RoadLayerSettings) -> RoadLayerSettings) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Livelli mappa") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                LayerSwitchRow(
                    title = "Traffico",
                    description = trafficStatusText(trafficStatus),
                    checked = layers.trafficEnabled,
                    onCheckedChange = { value -> onChange { it.copy(trafficEnabled = value) } }
                )
                LayerSwitchRow(
                    title = "Autovelox fissi",
                    description = "Icone dei punti OpenStreetMap (highway=speed_camera).",
                    checked = layers.speedCamerasEnabled,
                    onCheckedChange = { value -> onChange { it.copy(speedCamerasEnabled = value) } }
                )
                LayerSwitchRow(
                    title = "Semafori",
                    description = "Icone dei punti OpenStreetMap (highway=traffic_signals).",
                    checked = layers.trafficLightsEnabled,
                    onCheckedChange = { value -> onChange { it.copy(trafficLightsEnabled = value) } }
                )
                LayerSwitchRow(
                    title = "Avvisi vocali autovelox",
                    description = "Avviso sul percorso attivo, una sola volta per autovelox.",
                    checked = layers.cameraVoiceWarningsEnabled,
                    onCheckedChange = { value -> onChange { it.copy(cameraVoiceWarningsEnabled = value) } }
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = dataStatusText(dataStatus),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Autovelox e semafori provengono da OpenStreetMap e non sono un database completo. " +
                        "Verifica sempre la segnaletica stradale.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Chiudi") }
        }
    )
}

@Composable
private fun LayerSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

internal fun trafficStatusText(status: TrafficServiceStatus): String = when (status) {
    TrafficServiceStatus.DISABLED -> "Disattivato."
    TrafficServiceStatus.NOT_CONFIGURED -> "Non disponibile: chiave TomTom non configurata. Dati © TomTom."
    TrafficServiceStatus.READY -> "Attivo sulle strade visualizzate. Dati © TomTom."
    TrafficServiceStatus.OFFLINE -> "Servizio non raggiungibile, nuovo tentativo tra poco."
    TrafficServiceStatus.RATE_LIMITED -> "Limite richieste raggiunto, nuovo tentativo più tardi."
    TrafficServiceStatus.INVALID_KEY -> "Chiave TomTom non valida."
    TrafficServiceStatus.BUDGET_EXHAUSTED -> "Limite giornaliero di richieste raggiunto."
}

internal fun dataStatusText(status: RoadDataStatus): String = when (status) {
    RoadDataStatus.IDLE -> "Dati OSM: in attesa dell'area della mappa. © OpenStreetMap contributors (ODbL)."
    RoadDataStatus.LOADING -> "Dati OSM: caricamento in corso. © OpenStreetMap contributors (ODbL)."
    RoadDataStatus.READY -> "Dati OSM aggiornati. © OpenStreetMap contributors (ODbL)."
    RoadDataStatus.UNAVAILABLE -> "Dati OSM non disponibili, nuovo tentativo più tardi."
}
