package com.pockref.app.core

import android.util.Log
import com.pockref.app.BuildConfig
import java.util.Locale

enum class CoreMode {
    KOTLIN,
    SHADOW,
    RUST;

    companion object {
        fun configured(): CoreMode = parse(BuildConfig.POCKREF_CORE_MODE)

        fun parse(value: String): CoreMode {
            val mode = entries.firstOrNull { it.name == value.trim().uppercase(Locale.ROOT) }
            if (mode == null) Log.w("PockRefCore", "Unknown core mode '$value', using KOTLIN")
            return mode ?: KOTLIN
        }
    }
}
