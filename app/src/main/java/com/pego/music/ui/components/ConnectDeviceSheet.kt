package com.pego.music.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pego.music.player.CastUiState
import com.pego.music.player.DlnaDevice
import com.pego.music.ui.theme.PegoCard
import com.pego.music.ui.theme.PegoGreen
import com.pego.music.ui.theme.PegoSurface
import com.pego.music.ui.theme.PegoTextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectDeviceSheet(
    state: CastUiState,
    onDismiss: () -> Unit,
    onRefreshScan: () -> Unit,
    onSelectPhone: () -> Unit,
    onOpenBluetoothAlexaSwitcher: () -> Unit,
    onSelectDlnaDevice: (DlnaDevice) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    LaunchedEffect(Unit) {
        onRefreshScan()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = PegoSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Conectar a un dispositivo",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (state.activeDlnaDevice != null) {
                                Icons.Rounded.CastConnected
                            } else if (state.systemOutputs.any { it.isBluetooth }) {
                                Icons.Rounded.BluetoothAudio
                            } else {
                                Icons.Rounded.Smartphone
                            },
                            contentDescription = null,
                            tint = PegoGreen,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = state.activeDeviceLabel,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = PegoGreen,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(onClick = onRefreshScan) {
                    if (state.isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = PegoGreen,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Buscar dispositivos",
                            tint = PegoTextSecondary
                        )
                    }
                }
            }

            state.statusMessage?.let { msg ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = PegoGreen
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 1. This Phone
            val isPhoneActive = state.activeDlnaDevice == null && state.systemOutputs.isEmpty()
            DeviceOptionRow(
                icon = Icons.Rounded.Smartphone,
                title = "Este teléfono",
                subtitle = if (state.activeDlnaDevice != null) "Volver a reproducir aquí" else "Salida local",
                selected = isPhoneActive,
                onClick = {
                    onSelectPhone()
                    onDismiss()
                }
            )

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = PegoCard)
            Spacer(modifier = Modifier.height(12.dp))

            // 2. Alexa / Bluetooth / System Audio Output
            Text(
                text = "Alexa / Bluetooth / Audio del sistema",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = PegoTextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))

            if (state.systemOutputs.isNotEmpty()) {
                state.systemOutputs.forEach { out ->
                    DeviceOptionRow(
                        icon = if (out.isBluetooth) Icons.Rounded.BluetoothAudio else Icons.Rounded.Headphones,
                        title = out.name,
                        subtitle = out.typeLabel,
                        selected = state.activeDlnaDevice == null,
                        onClick = {
                            if (state.activeDlnaDevice != null) {
                                onSelectPhone()
                            }
                            onOpenBluetoothAlexaSwitcher()
                        }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            OutlinedButton(
                onClick = onOpenBluetoothAlexaSwitcher,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Rounded.BluetoothAudio,
                    contentDescription = null,
                    tint = PegoGreen,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Elegir Alexa o dispositivo Bluetooth",
                    color = PegoGreen,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = PegoCard)
            Spacer(modifier = Modifier.height(12.dp))

            // 3. Wi-Fi DLNA / UPnP Devices (Rust pego-core)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Dispositivos Wi-Fi (DLNA / Smart TV)",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = PegoTextSecondary
                )
                if (state.isConnecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = PegoGreen,
                        strokeWidth = 2.dp
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            if (state.dlnaDevices.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = PegoCard,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (state.isScanning) {
                                "Buscando Smart TVs y parlantes en tu Wi-Fi..."
                            } else {
                                "No se encontraron dispositivos DLNA/UPnP en esta red Wi-Fi"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = PegoTextSecondary
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(state.dlnaDevices, key = { it.id }) { device ->
                        val isSelected = state.activeDlnaDevice?.id == device.id
                        val isTv = device.name.contains("TV", ignoreCase = true) ||
                            device.model.contains("TV", ignoreCase = true)
                        val detail = listOf(device.manufacturer, device.model)
                            .filter { it.isNotBlank() }
                            .joinToString(" • ")
                            .ifBlank { "Wi-Fi DLNA" }

                        DeviceOptionRow(
                            icon = if (isTv) Icons.Rounded.Tv else Icons.Rounded.Speaker,
                            title = device.name,
                            subtitle = detail,
                            selected = isSelected,
                            onClick = {
                                onSelectDlnaDevice(device)
                                onDismiss()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceOptionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) PegoCard else PegoSurface)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) PegoGreen else PegoTextSecondary,
            modifier = Modifier.size(26.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (selected) PegoGreen else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = PegoTextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = "Conectado",
                tint = PegoGreen,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
