package com.sven.cardesk.widget

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.WindowManager
import com.sven.cardesk.databinding.DialogMediaAccessBinding

class MediaAccessDialog(
    context: Context,
    private val onOpenSettings: () -> Unit
) : Dialog(context) {

    private val binding = DialogMediaAccessBinding.inflate(LayoutInflater.from(context))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.5f)
            val metrics = context.resources.displayMetrics
            setLayout(
                (metrics.widthPixels * 0.42f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        setCanceledOnTouchOutside(false)

        binding.mediaAccessCancel.setOnClickListener { dismiss() }
        binding.mediaAccessOpen.setOnClickListener {
            dismiss()
            onOpenSettings()
        }
    }
}
