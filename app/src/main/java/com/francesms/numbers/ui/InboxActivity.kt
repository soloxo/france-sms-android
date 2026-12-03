package com.francesms.numbers.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.francesms.numbers.R
import com.francesms.numbers.data.FranceSmsRepository
import com.francesms.numbers.data.FrenchNumber
import com.francesms.numbers.databinding.ActivityInboxBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class InboxActivity : AppCompatActivity() {

    private lateinit var binding: ActivityInboxBinding
    private lateinit var number: FrenchNumber
    private lateinit var adapter: SmsAdapter

    private var baselineLoaded = false
    private val knownFingerprints = HashSet<String>()
    private val newlyArrivedFingerprints = HashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityInboxBinding.inflate(layoutInflater)
        setContentView(binding.root)

        @Suppress("DEPRECATION")
        val passed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getSerializableExtra(EXTRA_NUMBER, FrenchNumber::class.java)
        } else {
            intent.getSerializableExtra(EXTRA_NUMBER) as? FrenchNumber
        }

        if (passed == null) {
            finish()
            return
        }
        number = passed

        setupHeaderAndCopyButtons()
        setupRecycler()
        startAutoPollLoop()
    }

    private fun setupHeaderAndCopyButtons() {
        binding.tvInboxProvider.text = "${number.flagEmoji} ${number.provider}"
        binding.tvActivePhoneBig.text = number.formattedDisplay
        binding.btnCopyNational.text = "بدون ${number.dialCode}"
        binding.btnCopyIntl.text = "دولي ${number.dialCode}"

        binding.btnBack.setOnClickListener { finish() }

        binding.btnCopyNational.setOnClickListener {
            copyText(number.nationalWithoutCode, "تم نسخ الرقم بدون (${number.dialCode}): ${number.nationalWithoutCode}")
        }

        binding.btnCopyIntl.setOnClickListener {
            copyText(number.e164, "تم نسخ الرقم الدولي: ${number.e164}")
        }

        binding.btnCopyLocalZero.setOnClickListener {
            copyText(number.frenchLocalZero, "تم نسخ الرقم المحلي: ${number.frenchLocalZero}")
        }

        binding.btnManualRefresh.setOnClickListener {
            refreshInbox(isManual = true)
        }

        binding.swipeInbox.setOnRefreshListener {
            refreshInbox(isManual = true)
        }

        binding.switchAutoPoll.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                binding.tvAutoWatchStatus.text = "🟢 مراقبة تلقائية للأكواد كل 6 ثوانٍ"
                binding.tvAutoWatchStatus.setTextColor(ContextCompat.getColor(this, R.color.emerald_accent))
            } else {
                binding.tvAutoWatchStatus.text = "⏸ المراقبة التلقائية متوقفة (حدّث يدوياً)"
                binding.tvAutoWatchStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    private fun setupRecycler() {
        adapter = SmsAdapter(
            onCopyCode = { code ->
                copyText(code, "✅ تم نسخ كود التفعيل: $code")
            },
            onCopyMessage = { fullMsg ->
                copyText(fullMsg, "تم نسخ نص الرسالة بالكامل")
            }
        )
        binding.rvMessages.layoutManager = LinearLayoutManager(this)
        binding.rvMessages.adapter = adapter
    }

    private fun startAutoPollLoop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                refreshInbox(isManual = true)
                while (isActive) {
                    delay(6000)
                    if (binding.switchAutoPoll.isChecked) {
                        refreshInbox(isManual = false)
                    }
                }
            }
        }
    }

    private fun refreshInbox(isManual: Boolean) {
        if (isManual) binding.swipeInbox.isRefreshing = true
        val apiKey = getSharedPreferences(MainActivity.PREFS_API, Context.MODE_PRIVATE)
            .getString(MainActivity.KEY_FIVESIM_TOKEN, "").orEmpty()

        lifecycleScope.launch {
            FranceSmsRepository.fetchInboxMessages(number, apiKey)
                .onSuccess { messages ->
                    if (!baselineLoaded) {
                        messages.forEach { knownFingerprints.add(it.fingerprint) }
                        baselineLoaded = true
                    } else {
                        var firstNewCode: String? = null
                        for (m in messages) {
                            if (knownFingerprints.add(m.fingerprint)) {
                                newlyArrivedFingerprints.add(m.fingerprint)
                                if (firstNewCode == null && !m.extractedCode.isNullOrBlank()) {
                                    firstNewCode = m.extractedCode
                                }
                            }
                        }
                        if (firstNewCode != null) {
                            vibrateAlert()
                            copyText(
                                firstNewCode,
                                "🔔 وصل كود تفعيل جديد وتم نسخه تلقائياً: $firstNewCode"
                            )
                        }
                    }

                    val decorated = messages.map { msg ->
                        msg.copy(isNewArrival = msg.fingerprint in newlyArrivedFingerprints)
                    }
                    adapter.submit(decorated)

                    binding.tvInboxHint.text = if (decorated.isEmpty()) {
                        "بانتظار وصول أول رسالة تفعيل على هذا الرقم..."
                    } else {
                        "آخر تحديث الآن • إجمالي الرسائل المعروضة: ${decorated.size}"
                    }
                }
                .onFailure { err ->
                    if (isManual) {
                        Toast.makeText(
                            this@InboxActivity,
                            "تعذر تحديث الرسائل: ${err.message}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

            binding.swipeInbox.isRefreshing = false
        }
    }

    private fun copyText(value: String, toastMsg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OTP", value))
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private fun vibrateAlert() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(250)
            }
        }
    }

    companion object {
        const val EXTRA_NUMBER = "extra_french_number"
    }
}
