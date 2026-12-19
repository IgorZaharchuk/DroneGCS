package ru.dronegcs

import android.content.Context

/** One persisted model choice shared by phone-camera and USB capture test screens. */
internal object AiModelSelection {
    const val MODEL_YOLO11 = "YOLO11"
    const val MODEL_YOLO26 = "YOLO26"

    private const val PREFERENCES_NAME = "dronegcs_ai_settings"
    private const val KEY_ACTIVE_MODEL = "active_model"

    fun load(context: Context, legacyValue: String? = null): String {
        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val stored = if (preferences.contains(KEY_ACTIVE_MODEL)) {
            preferences.getString(KEY_ACTIVE_MODEL, null)
        } else {
            legacyValue
        }
        return stored?.takeIf { it == MODEL_YOLO26 } ?: MODEL_YOLO11
    }

    fun save(context: Context, model: String) {
        require(model == MODEL_YOLO11 || model == MODEL_YOLO26) { "Unsupported AI model: $model" }
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE_MODEL, model).apply()
    }

    fun modelAsset(model: String): String = when (model) {
        MODEL_YOLO11 -> "yolo11n-960.tflite"
        MODEL_YOLO26 -> "yolo26n-960.tflite"
        else -> error("Unsupported AI model: $model")
    }
}
