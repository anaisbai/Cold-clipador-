package com.coldclipador

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START
                putExtra(RecorderService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(RecorderService.EXTRA_RESULT_DATA, result.data)
            }
            startForegroundService(serviceIntent)
            Toast.makeText(this, "Permissão concedida. Preparando gravação.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        setContent {
            var resolution by remember { mutableStateOf(prefs.getString("resolution", "720p") ?: "720p") }
            var fps by remember { mutableStateOf(prefs.getInt("fps", 60)) }
            var bitrate by remember { mutableStateOf(prefs.getInt("bitrate", 6)) }
            var lowPower by remember { mutableStateOf(prefs.getBoolean("low_power", true)) }
            var tempWarning by remember { mutableStateOf(prefs.getBoolean("temp_warning", true)) }
            var recovery by remember { mutableStateOf(prefs.getBoolean("recovery", true)) }
            var audio by remember { mutableStateOf("Microfone") }
            var performance by remember { mutableStateOf("Ainda não testado") }
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("COLD-CLIPADOR", style = MaterialTheme.typography.headlineMedium)
                        Text("Gravador de tela • versão inicial")
                        Text("Resolução")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("480p", "720p", "1080p").forEach { option ->
                                FilterChip(selected = resolution == option, onClick = { resolution = option; prefs.edit().putString("resolution", option).apply() }, label = { Text(option) })
                            }
                        }
                        Text("Taxa de quadros: $fps FPS")
                        Slider(value = fps.toFloat(), onValueChange = { fps = if (it < 45) 30 else 60; prefs.edit().putInt("fps", fps).apply() }, valueRange = 30f..60f, steps = 0)
                        Text("Bitrate: $bitrate Mbps")
                        Slider(value = bitrate.toFloat(), onValueChange = { bitrate = it.toInt().coerceIn(4, 8); prefs.edit().putInt("bitrate", bitrate).apply() }, valueRange = 4f..8f, steps = 3)
                        Text("Áudio")
                        listOf("Microfone", "Áudio interno", "Microfone + interno", "Sem áudio").forEach { option ->
                            Row { RadioButton(selected = audio == option, onClick = { audio = option }); Text(option, Modifier.padding(top = 12.dp)) }
                        }
                        HorizontalDivider()
                        Text("Otimizações")
                        SettingSwitch("Economia de bateria", lowPower) { lowPower = it; prefs.edit().putBoolean("low_power", it).apply() }
                        SettingSwitch("Aviso de temperatura", tempWarning) { tempWarning = it; prefs.edit().putBoolean("temp_warning", it).apply() }
                        SettingSwitch("Recuperação após interrupção", recovery) { recovery = it; prefs.edit().putBoolean("recovery", it).apply() }
                        Button(onClick = {
                            val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
                            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                            @Suppress("DEPRECATION")
                            val refresh = windowManager.defaultDisplay.refreshRate
                            performance = "Bateria: $level% • Tela: ${refresh.toInt()} Hz. Teste preliminar; não mede FPS real de gravação."
                            Toast.makeText(this@MainActivity, "Teste preliminar concluído", Toast.LENGTH_SHORT).show()
                        }, modifier = Modifier.fillMaxWidth()) { Text("Testar desempenho") }
                        Text(performance, style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                        Button(onClick = {
                            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                            captureLauncher.launch(manager.createScreenCaptureIntent())
                        }, modifier = Modifier.fillMaxWidth()) { Text("Iniciar gravação de tela") }
                        OutlinedButton(onClick = {
                            startService(Intent(this@MainActivity, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
                        }, modifier = Modifier.fillMaxWidth()) { Text("Parar gravação") }
                        Text("O clipe dos últimos 30 segundos, bolha flutuante e captura de áudio ainda precisam ser implementados e testados. A versão inicial não promete 1080p/60 FPS estáveis no Moto G20.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.padding(top = 12.dp))
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}