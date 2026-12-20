package com.trade.whatsapptranslator.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.trade.whatsapptranslator.R
import com.trade.whatsapptranslator.TradeTranslatorApp
import com.trade.whatsapptranslator.audio.MediaButtonGuard
import com.trade.whatsapptranslator.core.DuplexCallController
import com.trade.whatsapptranslator.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    val controller: DuplexCallController
        get() = (application as TradeTranslatorApp).controller

    private val callFragment by lazy { CallFragment() }
    private val trainFragment by lazy { TrainFragment() }
    private val kbFragment by lazy { KbFragment() }
    private val settingsFragment by lazy { SettingsFragment() }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] ?: hasMicPermission()
        if (!micGranted) {
            Toast.makeText(this, "需要麦克风权限才能采集 USB 声卡与本机语音", Toast.LENGTH_LONG).show()
        }
        controller.deviceManager.refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestRequiredPermissions()
        setupBottomNav()
        observeGlobalState()

        if (savedInstanceState == null) {
            showFragment(callFragment)
        }
    }

    override fun onStart() {
        super.onStart()
        MediaButtonGuard.acquire(this)
    }

    override fun onStop() {
        MediaButtonGuard.release()
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (MediaButtonGuard.isBlockedMediaKey(event.keyCode)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        val needed = ArrayList<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_call -> showFragment(callFragment)
                R.id.nav_train -> showFragment(trainFragment)
                R.id.nav_kb -> showFragment(kbFragment)
                R.id.nav_settings -> showFragment(settingsFragment)
                else -> return@setOnItemSelectedListener false
            }
            true
        }
    }

    private fun showFragment(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    private fun observeGlobalState() {
        lifecycleScope.launch {
            controller.deviceManager.snapshot.collectLatest { snap ->
                val usbText = if (snap.hasUsbInput && snap.hasUsbOutput) {
                    "USB声卡2：已就绪(双工)"
                } else if (snap.hasUsbInput || snap.hasUsbOutput) {
                    "USB声卡2：部分识别"
                } else {
                    "USB声卡2：未插入"
                }
                val btText = if (snap.hasBluetooth) "蓝牙耳机：已连接" else "本地：手机麦/外放"
                binding.tvTopHardwareStatus.text = "$usbText · $btText"
            }
        }

        lifecycleScope.launch {
            controller.telemetry.collectLatest { tel ->
                binding.tvTopModeBadge.text = when (tel.activeMode) {
                    "full_duplex" -> "全双工运行"
                    "ptt_assist" -> "兼容双工(PTT)"
                    "loopback" -> "硬件测线中"
                    else -> "待机"
                }
            }
        }

        lifecycleScope.launch {
            controller.notices.collectLatest { msg ->
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
