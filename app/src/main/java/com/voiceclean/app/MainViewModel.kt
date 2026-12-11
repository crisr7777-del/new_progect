package com.voiceclean.app

import android.app.Application
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SelectedMedia(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val hasVideo: Boolean,
    val thumbnail: Bitmap?,
)

sealed interface Work {
    data object Idle : Work
    data class Running(val fraction: Float, val stage: Int) : Work
    data class Done(val result: CleanResult, val sourceUri: Uri, val seconds: Int) : Work
    data class Failed(val message: String) : Work
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val _selected = MutableStateFlow<SelectedMedia?>(null)
    val selected: StateFlow<SelectedMedia?> = _selected

    private val _work = MutableStateFlow<Work>(Work.Idle)
    val work: StateFlow<Work> = _work

    private val _preset: MutableStateFlow<Preset>
    val preset: StateFlow<Preset>
    private val _settings: MutableStateFlow<CleanSettings>
    val settings: StateFlow<CleanSettings>

    private var job: Job? = null

    init {
        val (p, s) = CleanSettings.load(app)
        _preset = MutableStateFlow(p); preset = _preset
        _settings = MutableStateFlow(s); settings = _settings
    }

    fun choosePreset(p: Preset) {
        _preset.value = p
        p.settings?.let { _settings.value = it.copy(loud = _settings.value.loud) }
        _settings.value.save(getApplication(), p)
    }

    fun updateSettings(s: CleanSettings, fromUser: Boolean) {
        _settings.value = s
        if (fromUser && _preset.value != Preset.CUSTOM && _preset.value.settings?.copy(loud = s.loud) != s)
            _preset.value = Preset.CUSTOM
        s.save(getApplication(), _preset.value)
    }

    fun select(uri: Uri) {
        if (_work.value is Work.Running) return
        _work.value = Work.Idle
        viewModelScope.launch {
            val media = withContext(Dispatchers.IO) { describe(uri) }
            if (media == null) _work.value = Work.Failed(getApplication<Application>().getString(R.string.err_open))
            _selected.value = media
        }
    }

    fun start() {
        val media = _selected.value ?: return
        if (_work.value is Work.Running) return
        val app = getApplication<Application>()
        _work.value = Work.Running(0f, MediaCleaner.STAGE_CLEAN)
        job = viewModelScope.launch {
            val t0 = System.currentTimeMillis()
            try {
                val result = MediaCleaner(app).process(media.uri, media.name, _settings.value) { f, stage ->
                    _work.value = Work.Running(f, stage)
                }
                _work.value = Work.Done(result, media.uri, ((System.currentTimeMillis() - t0) / 1000).toInt())
            } catch (e: CancellationException) {
                _work.value = Work.Idle
                throw e
            } catch (e: CleanException) {
                _work.value = Work.Failed(e.message ?: app.getString(R.string.err_internal))
            } catch (e: OutOfMemoryError) {
                _work.value = Work.Failed(app.getString(R.string.err_memory))
            } catch (e: Exception) {
                _work.value = Work.Failed(app.getString(R.string.err_generic, e.javaClass.simpleName))
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _work.value = Work.Idle
    }

    fun dismissResult() {
        if (_work.value !is Work.Running) _work.value = Work.Idle
    }

    private fun describe(uri: Uri): SelectedMedia? {
        val app = getApplication<Application>()
        var name = "video"
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { name = it }
            }
        }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(app, uri)
            val hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val thumb = if (hasVideo) runCatching {
                r.getScaledFrameAtTime(
                    minOf(1_000_000L, dur * 500L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480
                )
            }.getOrNull() else null
            if (!hasAudio && !hasVideo) null
            else SelectedMedia(uri, name, dur, hasVideo, thumb)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }
}
