package com.littledumbduck.stickers.ui.update

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.littledumbduck.stickers.data.AppUpdate
import com.littledumbduck.stickers.data.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface UpdateState {
    data object Idle : UpdateState
    data class Available(val update: AppUpdate) : UpdateState
    data class Downloading(val update: AppUpdate, val progress: Float?) : UpdateState
    data class Ready(val update: AppUpdate, val apk: File) : UpdateState
    data class Failed(val update: AppUpdate, val message: String) : UpdateState
}

class UpdateViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = _state.asStateFlow()

    /** Mensajes cortos para la búsqueda manual ("Ya tienes la última versión"…). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val messages = _messages.asSharedFlow()

    private var checkJob: Job? = null
    private var autoChecked = false
    private val dismissed = mutableSetOf<Int>()

    /** Búsqueda automática al abrir la app: silenciosa si falla o no hay nada nuevo. */
    fun autoCheck() {
        if (autoChecked) return
        autoChecked = true
        check(manual = false)
    }

    fun check(manual: Boolean = true) {
        if (checkJob?.isActive == true || _state.value !is UpdateState.Idle) return
        if (manual && UpdateChecker.currentBuild <= 0) {
            _messages.tryEmit("Esta compilación es local: no busca actualizaciones")
            return
        }
        checkJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { UpdateChecker.available() } }
            val update = result.getOrNull()
            when {
                update != null && (manual || update.build !in dismissed) -> _state.value = UpdateState.Available(update)
                !manual -> Unit
                result.isFailure -> _messages.tryEmit("No se pudo comprobar si hay actualizaciones")
                else -> _messages.tryEmit("Ya tienes la última versión")
            }
        }
    }

    fun dismiss() {
        when (val s = _state.value) {
            is UpdateState.Available -> dismissed += s.update.build
            is UpdateState.Failed -> dismissed += s.update.build
            is UpdateState.Ready -> dismissed += s.update.build
            else -> return // no se cancela una descarga en curso
        }
        _state.value = UpdateState.Idle
    }

    fun download() {
        val update = when (val s = _state.value) {
            is UpdateState.Available -> s.update
            is UpdateState.Failed -> s.update
            else -> return
        }
        _state.value = UpdateState.Downloading(update, null)
        viewModelScope.launch {
            val app = getApplication<Application>()
            var last = -1
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    UpdateChecker.download(app, update) { p ->
                        // Actualizar la barra como mucho cada 1 %
                        val pct = p?.let { (it * 100).toInt() } ?: -2
                        if (pct != last) {
                            last = pct
                            _state.value = UpdateState.Downloading(update, p)
                        }
                    }
                }
            }
            _state.value = result.fold(
                onSuccess = { UpdateState.Ready(update, it) },
                onFailure = { UpdateState.Failed(update, it.message ?: "Error desconocido") },
            )
            result.getOrNull()?.let { install(it) }
        }
    }

    fun install(apk: File) {
        runCatching { UpdateChecker.install(getApplication(), apk) }
            .onFailure { _messages.tryEmit("No se pudo abrir el instalador") }
    }
}

/** Diálogo de actualización disponible / descargando / lista para instalar. */
@Composable
fun UpdatePrompt(vm: UpdateViewModel) {
    val context = LocalContext.current
    val state by vm.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { vm.autoCheck() }
    LaunchedEffect(vm) {
        vm.messages.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    val update = when (val s = state) {
        UpdateState.Idle -> return
        is UpdateState.Available -> s.update
        is UpdateState.Downloading -> s.update
        is UpdateState.Ready -> s.update
        is UpdateState.Failed -> s.update
    }
    val openInBrowser = {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.pageUrl))) }
        vm.dismiss()
    }

    AlertDialog(
        onDismissRequest = { if (state !is UpdateState.Downloading) vm.dismiss() },
        title = { Text("Nueva versión disponible") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(update.name, style = MaterialTheme.typography.titleSmall)
                if (update.notes.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        update.notes,
                        Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Tienes la compilación #${UpdateChecker.currentBuild}; la nueva es la #${update.build}. " +
                        "Se instala encima sin borrar tus paquetes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (val s = state) {
                    is UpdateState.Downloading -> {
                        Spacer(Modifier.height(16.dp))
                        Text("Descargando…", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(4.dp))
                        val p = s.progress
                        if (p != null) LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is UpdateState.Failed -> {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "No se pudo descargar: ${s.message}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    else -> Unit
                }
            }
        },
        confirmButton = {
            when (val s = state) {
                is UpdateState.Available -> TextButton(onClick = vm::download) { Text("Actualizar") }
                is UpdateState.Failed -> TextButton(onClick = vm::download) { Text("Reintentar") }
                is UpdateState.Ready -> TextButton(onClick = { vm.install(s.apk) }) { Text("Instalar") }
                else -> Unit
            }
        },
        dismissButton = {
            when (state) {
                is UpdateState.Failed -> TextButton(onClick = openInBrowser) { Text("Abrir en GitHub") }
                is UpdateState.Downloading -> Unit
                else -> TextButton(onClick = vm::dismiss) { Text("Más tarde") }
            }
        },
    )
}
