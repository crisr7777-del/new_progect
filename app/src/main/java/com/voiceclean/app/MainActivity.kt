package com.voiceclean.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.voiceclean.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val vm: MainViewModel by viewModels()

    private var bindingSettings = false
    private var shownResult: CleanResult? = null
    private var playingAfter = true
    private var playPosition = 0
    private var shownError: String? = null

    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { vm.select(it) }
    }

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let {
            runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.select(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, bottom = bars.bottom, left = bars.left, right = bars.right)
            insets
        }
        b.thumb.clipToOutline = true
        b.playerFrame.clipToOutline = true

        setupInputs()
        setupSettings()
        setupResult()
        observe()

        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        uri?.let { vm.select(it) }
    }

    // ------------------------------------------------------------------ inputs

    private fun setupInputs() {
        b.pickVideo.setOnClickListener {
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        b.pickFile.setOnClickListener {
            runCatching { openFile.launch(arrayOf("video/*", "audio/*")) }
        }
        b.startButton.setOnClickListener {
            stopPlayer()
            vm.start()
        }
        b.cancelButton.setOnClickListener { vm.cancel() }
    }

    // ---------------------------------------------------------------- settings

    private fun setupSettings() {
        val ids = mapOf(
            R.id.presetHome to Preset.HOME, R.id.presetStreet to Preset.STREET,
            R.id.presetSoft to Preset.SOFT, R.id.presetCustom to Preset.CUSTOM,
        )
        b.presetGroup.addOnButtonCheckedListener { _, id, checked ->
            if (checked && !bindingSettings) ids[id]?.let { vm.choosePreset(it) }
        }
        val listener = Slider.OnChangeListener { _, _, fromUser ->
            if (fromUser && !bindingSettings) vm.updateSettings(readSettings(), true)
        }
        listOf(b.sDenoise, b.sDereverb, b.sVoice, b.sLevel).forEach {
            it.addOnChangeListener(listener)
            it.setLabelFormatter { v -> "${v.roundToInt()}%" }
        }
        b.loudSwitch.setOnCheckedChangeListener { _, _ ->
            if (!bindingSettings) vm.updateSettings(readSettings(), false)
        }
    }

    private fun readSettings() = CleanSettings(
        denoise = b.sDenoise.value / 100f,
        dereverb = b.sDereverb.value / 100f,
        voice = b.sVoice.value / 100f,
        level = b.sLevel.value / 100f,
        loud = b.loudSwitch.isChecked,
    )

    private fun showSettings(p: Preset, s: CleanSettings) {
        bindingSettings = true
        val id = when (p) {
            Preset.HOME -> R.id.presetHome
            Preset.STREET -> R.id.presetStreet
            Preset.SOFT -> R.id.presetSoft
            Preset.CUSTOM -> R.id.presetCustom
        }
        if (b.presetGroup.checkedButtonId != id) b.presetGroup.check(id)
        b.presetHint.setText(
            when (p) {
                Preset.HOME -> R.string.hint_home
                Preset.STREET -> R.string.hint_street
                Preset.SOFT -> R.string.hint_soft
                Preset.CUSTOM -> R.string.hint_custom
            }
        )
        fun Slider.set(v: Float) {
            val x = (v * 100f).roundToInt().toFloat().coerceIn(valueFrom, valueTo)
            if (value != x) value = x
        }
        b.sDenoise.set(s.denoise); b.sDereverb.set(s.dereverb)
        b.sVoice.set(s.voice); b.sLevel.set(s.level)
        if (b.loudSwitch.isChecked != s.loud) b.loudSwitch.isChecked = s.loud
        bindingSettings = false
    }

    // ------------------------------------------------------------------ result

    private fun setupResult() {
        b.player.setOnPreparedListener { mp ->
            mp.isLooping = true
            if (playPosition > 0) b.player.seekTo(playPosition)
        }
        b.player.setOnErrorListener { _, _, _ -> b.playOverlay.visibility = View.VISIBLE; true }
        b.playerFrame.setOnClickListener { togglePlay() }
        b.abGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val after = id == R.id.abAfter
            if (after == playingAfter) return@addOnButtonCheckedListener
            val wasPlaying = b.player.isPlaying
            playPosition = b.player.currentPosition
            playingAfter = after
            loadPlayer()
            if (wasPlaying) { b.player.start(); b.playOverlay.visibility = View.GONE }
        }
        b.shareButton.setOnClickListener {
            val r = shownResult ?: return@setOnClickListener
            val send = Intent(Intent.ACTION_SEND).apply {
                type = if (r.isVideo) "video/mp4" else "audio/mp4"
                putExtra(Intent.EXTRA_STREAM, r.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.share)))
        }
        b.openButton.setOnClickListener {
            val r = shownResult ?: return@setOnClickListener
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(r.uri, if (r.isVideo) "video/mp4" else "audio/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(view)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadPlayer() {
        val w = vm.work.value as? Work.Done ?: return
        b.player.setVideoURI(if (playingAfter) w.result.uri else w.sourceUri)
    }

    private fun togglePlay() {
        if (b.player.isPlaying) {
            b.player.pause(); b.playOverlay.visibility = View.VISIBLE
        } else {
            b.player.start(); b.playOverlay.visibility = View.GONE
        }
    }

    private fun stopPlayer() {
        runCatching { b.player.stopPlayback() }
        b.playOverlay.visibility = View.VISIBLE
        playPosition = 0
    }

    override fun onPause() {
        super.onPause()
        if (b.player.isPlaying) {
            playPosition = b.player.currentPosition
            b.player.pause()
            b.playOverlay.visibility = View.VISIBLE
        }
    }

    // ----------------------------------------------------------------- observe

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.selected.collect { renderSelected(it) } }
                launch { vm.work.collect { renderWork(it) } }
                launch { vm.settings.collect { showSettings(vm.preset.value, it) } }
                launch { vm.preset.collect { showSettings(it, vm.settings.value) } }
            }
        }
    }

    private fun renderSelected(m: SelectedMedia?) {
        if (m == null) {
            b.selectedRow.visibility = View.GONE
            b.pickVideo.setText(R.string.pick_video)
        } else {
            b.selectedRow.visibility = View.VISIBLE
            b.fileName.text = m.name
            val sec = (m.durationMs / 1000).toInt()
            val dur = "%d:%02d".format(sec / 60, sec % 60)
            b.fileInfo.text = getString(if (m.hasVideo) R.string.kind_video else R.string.kind_audio, dur)
            if (m.thumbnail != null) {
                b.thumb.setImageBitmap(m.thumbnail); b.thumb.setPadding(0, 0, 0, 0)
            } else {
                val p = (18 * resources.displayMetrics.density).toInt()
                b.thumb.setImageResource(if (m.hasVideo) R.drawable.ic_video else R.drawable.ic_mic)
                b.thumb.setPadding(p, p, p, p)
            }
            b.pickVideo.setText(R.string.pick_another)
        }
        updateStartEnabled()
    }

    private fun updateStartEnabled() {
        b.startButton.isEnabled = vm.selected.value != null && vm.work.value !is Work.Running
    }

    private fun renderWork(w: Work) {
        val running = w is Work.Running
        b.progressCard.visibility = if (running) View.VISIBLE else View.GONE
        b.pickVideo.isEnabled = !running
        b.pickFile.isEnabled = !running
        updateStartEnabled()
        if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        when (w) {
            is Work.Running -> {
                b.progressStage.setText(
                    when (w.stage) {
                        MediaCleaner.STAGE_CLEAN -> R.string.stage_clean
                        MediaCleaner.STAGE_LEVEL -> R.string.stage_level
                        MediaCleaner.STAGE_ENCODE -> R.string.stage_encode
                        else -> R.string.stage_save
                    }
                )
                val pct = (w.fraction * 100).toInt().coerceIn(0, 100)
                b.progressPercent.text = getString(R.string.percent, pct)
                b.progressBar.setProgressCompat((w.fraction * 1000).toInt(), true)
                b.resultCard.visibility = View.GONE
                shownResult = null
            }
            is Work.Done -> {
                b.resultCard.visibility = View.VISIBLE
                if (shownResult != w.result) {
                    shownResult = w.result
                    playingAfter = true
                    playPosition = 0
                    b.abGroup.check(R.id.abAfter)
                    b.resultInfo.text = getString(R.string.result_info, w.result.folder, w.seconds)
                    b.playOverlay.visibility = View.VISIBLE
                    loadPlayer()
                    b.scroll.post { b.scroll.smoothScrollTo(0, b.resultCard.top) }
                }
            }
            is Work.Failed -> {
                b.resultCard.visibility = View.GONE
                if (shownError != w.message) {
                    shownError = w.message
                    MaterialAlertDialogBuilder(this)
                        .setMessage(w.message)
                        .setPositiveButton(android.R.string.ok) { _, _ -> vm.dismissResult() }
                        .setOnDismissListener { shownError = null; vm.dismissResult() }
                        .show()
                }
            }
            Work.Idle -> {
                b.resultCard.visibility = View.GONE
                shownResult = null
            }
        }
    }
}
