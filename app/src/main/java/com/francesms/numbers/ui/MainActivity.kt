package com.francesms.numbers.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.francesms.numbers.data.FranceSmsRepository
import com.francesms.numbers.data.FrenchNumber
import com.francesms.numbers.databinding.ActivityMainBinding
import com.francesms.numbers.databinding.DialogPrivateApiBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: NumberAdapter
    private val privateNumbers = mutableListOf<FrenchNumber>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = NumberAdapter(
            onOpenInbox = { number -> openNumberInbox(number) },
            onQuickCopy = { number ->
                copyToClipboard("French Number", number.nationalWithoutCode)
                Toast.makeText(
                    this,
                    "تم نسخ الرقم بدون مفتاح الدولة: ${number.nationalWithoutCode}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )

        binding.rvNumbers.layoutManager = LinearLayoutManager(this)
        binding.rvNumbers.adapter = adapter

        binding.swipeNumbers.setOnRefreshListener {
            loadNumbers()
        }

        binding.btnPrivateApi.setOnClickListener {
            showPrivateApiDialog()
        }

        loadNumbers()
    }

    private fun loadNumbers() {
        binding.swipeNumbers.isRefreshing = true
        binding.tvErrorState.visibility = View.GONE

        lifecycleScope.launch {
            FranceSmsRepository.fetchAllFreeFrenchNumbers()
                .onSuccess { freeList ->
                    val all = privateNumbers + freeList
                    adapter.submit(all)
                    val mobileCount = all.count { it.isMobileRange }
                    binding.tvSubtitleCount.text =
                        "متاح الآن ${all.size} رقم فرنسي نشط ($mobileCount رقم موبايل +33 6/7)"
                }
                .onFailure { err ->
                    binding.tvErrorState.visibility = View.VISIBLE
                    binding.tvErrorState.text = err.message ?: "تعذر تحميل الأرقام"
                    binding.tvSubtitleCount.text = "اسحب للأسفل لإعادة المحاولة"
                }
            binding.swipeNumbers.isRefreshing = false
        }
    }

    private fun openNumberInbox(number: FrenchNumber) {
        val intent = Intent(this, InboxActivity::class.java).apply {
            putExtra(InboxActivity.EXTRA_NUMBER, number)
        }
        startActivity(intent)
    }

    private fun showPrivateApiDialog() {
        val dialog = BottomSheetDialog(this)
        val view = DialogPrivateApiBinding.inflate(layoutInflater)
        dialog.setContentView(view.root)

        val prefs = getSharedPreferences(PREFS_API, Context.MODE_PRIVATE)
        view.etFiveSimKey.setText(prefs.getString(KEY_FIVESIM_TOKEN, ""))

        view.btnRentPrivate.setOnClickListener {
            val token = view.etFiveSimKey.text?.toString().orEmpty().trim()
            val service = view.etServiceCode.text?.toString().orEmpty().trim().ifEmpty { "any" }
            if (token.isBlank()) {
                Toast.makeText(this, "أدخل مفتاح API أولاً", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            prefs.edit().putString(KEY_FIVESIM_TOKEN, token).apply()
            view.btnRentPrivate.isEnabled = false

            lifecycleScope.launch {
                FranceSmsRepository.rentPrivateFiveSimFrenchNumber(token, service)
                    .onSuccess { rented ->
                        privateNumbers.add(0, rented)
                        dialog.dismiss()
                        openNumberInbox(rented)
                    }
                    .onFailure { err ->
                        Toast.makeText(
                            this@MainActivity,
                            err.message ?: "تعذر طلب الرقم الخاص",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                view.btnRentPrivate.isEnabled = true
            }
        }

        dialog.show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    companion object {
        const val PREFS_API = "france_sms_api_prefs"
        const val KEY_FIVESIM_TOKEN = "fivesim_token"
    }
}
