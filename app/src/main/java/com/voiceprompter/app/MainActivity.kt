package com.voiceprompter.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.voiceprompter.app.data.PrefsManager
import com.voiceprompter.app.databinding.ActivityMainBinding
import com.voiceprompter.app.overlay.TeleprompterOverlayService
import com.voiceprompter.app.text.TextAutoFormatter

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)
        setupUi()
        refreshPermissionStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun setupUi() {
        binding.etScript.setText(prefs.scriptText)
        binding.switchAutoFormat.isChecked = prefs.autoFormatEnabled

        // 一键清除当前文案并粘贴剪贴板内容
        binding.btnClearAndPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            val pasted = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } else {
                ""
            }
            binding.etScript.setText(pasted)
            binding.etScript.setSelection(pasted.length)
            prefs.scriptText = pasted
            if (pasted.isNotEmpty()) {
                Toast.makeText(this, "已清除并粘贴新文案（${pasted.length} 字）", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "已清空文案（剪贴板暂无文字）", Toast.LENGTH_SHORT).show()
            }
        }

        // 每行最大字数滑块（8~24字）
        binding.seekMaxChars.max = 16
        binding.seekMaxChars.progress = (prefs.maxCharsPerLine - 8).coerceIn(0, 16)
        binding.tvMaxCharsLabel.text = "每行自动换行字数：${prefs.maxCharsPerLine} 字"
        binding.seekMaxChars.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val chars = progress + 8
                prefs.maxCharsPerLine = chars
                binding.tvMaxCharsLabel.text = "每行自动换行字数：$chars 字"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // 停顿符号样式选择
        val styles = TextAutoFormatter.PauseStyle.entries.map { it.label }
        binding.spinnerPauseStyle.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, styles
        )
        binding.spinnerPauseStyle.setSelection(prefs.pauseStyle.coerceIn(0, styles.lastIndex))

        binding.switchAutoFormat.setOnCheckedChangeListener { _, checked ->
            prefs.autoFormatEnabled = checked
        }

        // 一键智能修整文案（长句换行 + 插入明显停顿符号）
        binding.btnAutoFormat.setOnClickListener {
            val raw = binding.etScript.text.toString()
            if (raw.isBlank()) {
                Toast.makeText(this, "请先粘贴或输入口播台词", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val selectedStyleId = binding.spinnerPauseStyle.selectedItemPosition
            prefs.pauseStyle = selectedStyleId
            val formatted = TextAutoFormatter.format(
                rawInput = raw,
                maxCharsPerLine = prefs.maxCharsPerLine,
                style = TextAutoFormatter.PauseStyle.fromId(selectedStyleId),
                insertPauseMarkers = true
            )
            binding.etScript.setText(formatted)
            prefs.scriptText = formatted
            Toast.makeText(this, "已完成长句换行与停顿标记修整", Toast.LENGTH_SHORT).show()
        }

        // 清除停顿标记恢复纯文本
        binding.btnStripMarkers.setOnClickListener {
            val stripped = TextAutoFormatter.stripPauseMarkers(binding.etScript.text.toString())
            binding.etScript.setText(stripped)
            prefs.scriptText = stripped
            Toast.makeText(this, "已清除停顿符号", Toast.LENGTH_SHORT).show()
        }

        // 权限引导按钮
        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnGrantMic.setOnClickListener {
            val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                list.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissionLauncher.launch(list.toTypedArray())
        }

        binding.btnGrantAccessibility.setOnClickListener {
            Toast.makeText(
                this,
                "开启「轻量提词器-边录边听保活」可防止相机录像时抢占麦克风",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        // 启动悬浮提词器
        binding.btnStartOverlay.setOnClickListener {
            val text = binding.etScript.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, "请先输入口播稿件", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先开启「悬浮窗权限」", Toast.LENGTH_SHORT).show()
                binding.btnGrantOverlay.performClick()
                return@setOnClickListener
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "请先开启「麦克风权限」以启用语音跟读", Toast.LENGTH_SHORT).show()
                binding.btnGrantMic.performClick()
                return@setOnClickListener
            }

            prefs.pauseStyle = binding.spinnerPauseStyle.selectedItemPosition
            prefs.scriptText = text

            val serviceIntent = Intent(this, TeleprompterOverlayService::class.java).apply {
                action = TeleprompterOverlayService.ACTION_UPDATE_SCRIPT
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            moveTaskToBack(true)
        }

        binding.btnStopOverlay.setOnClickListener {
            stopService(Intent(this, TeleprompterOverlayService::class.java))
            Toast.makeText(this, "已关闭悬浮提词器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshPermissionStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val micOk = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        binding.btnGrantOverlay.text = if (overlayOk) "悬浮窗权限：已开启 ✓" else "1. 开启悬浮窗权限（必选）"
        binding.btnGrantMic.text = if (micOk) "麦克风权限：已开启 ✓" else "2. 开启麦克风权限（必选）"
    }
}
