#!/usr/bin/env python3
"""Apply safe Android API replacements to the pinned AUSBC 3.6.0 sources."""
from pathlib import Path

ROOT = Path("uvc/libausbc/src/main/java/com/jiangdg/ausbc")

def replace_once(path: str, old: str, new: str) -> None:
    file = ROOT / path
    text = file.read_text()
    if old in text:
        text = text.replace(old, new)
    elif new not in text:
        raise SystemExit(f"Android API patch anchor not found in {file}: {old[:90]!r}")
    file.write_text(text)

# minSdk is 29, so the pre-Lollipop MediaCodec buffer-array fallback is unreachable.
processor = ROOT / "encode/AbstractProcessor.kt"
text = processor.read_text()
text = text.replace("import android.os.Build\n", "")
text = text.replace("    private fun isLowerLollipop() = Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP\n\n", "")
text = text.replace("""                                    val outputBuffer = if (isLowerLollipop()) {
                                        codec.outputBuffers[outputIndex]
                                    } else {
                                        codec.getOutputBuffer(outputIndex)
                                    }""", """                                    val outputBuffer = codec.getOutputBuffer(outputIndex)""")
text = text.replace("""            val inputBuffer = if (isLowerLollipop()) {
                codec.inputBuffers[inputIndex]
            } else {
                codec.getInputBuffer(inputIndex)
            }""", """            val inputBuffer = codec.getInputBuffer(inputIndex)""")
if "outputBuffers[" in text or "inputBuffers[" in text or "isLowerLollipop()" in text:
    raise SystemExit("MediaCodec deprecated buffer-array fallback remains")
processor.write_text(text)

# AudioTrack.Builder is the supported API and preserves STREAM_MUSIC semantics.
audio = ROOT / "encode/AACEncodeProcessor.kt"
text = audio.read_text()
old_audio = """        mAudioTrack = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            channelConfig,
            audioFormat,
            minBufferSize,
            AUDIO_TRACK_MODE
        )"""
new_audio = """        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .setEncoding(audioFormat)
            .build()
        mAudioTrack = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBufferSize)
            .setTransferMode(AUDIO_TRACK_MODE)
            .build()"""
if old_audio in text:
    text = text.replace(old_audio, new_audio)
elif "AudioTrack.Builder()" not in text:
    raise SystemExit("AudioTrack constructor patch anchor not found")
audio.write_text(text)

# ContextCompat.getColor is safe for the module minSdk and avoids deprecated Resources.getColor.
for relative in ("widget/CaptureMediaView.kt", "widget/CircleProgressView.kt"):
    file = ROOT / relative
    text = file.read_text()
    if "import androidx.core.content.ContextCompat" not in text:
        text = text.replace("import com.jiangdg.ausbc.R", "import androidx.core.content.ContextCompat\nimport com.jiangdg.ausbc.R")
    text = text.replace("resources.getColor(", "ContextCompat.getColor(context, ")
    if "resources.getColor(" in text:
        raise SystemExit(f"Deprecated Resources.getColor remains in {file}")
    file.write_text(text)

replace_once("utils/CrashUtils.kt", "pi.versionCode", "pi.longVersionCode")
print("Applied safe AUSBC Android API updates")

# AndroidX/platform PreferenceManager is deprecated; preserve its documented
# default file name while using Context.getSharedPreferences directly.
config = ROOT / "pusher/config/AusbcConfig.kt"
config_text = config.read_text()
config_text = config_text.replace("import android.preference.PreferenceManager\n", "import android.content.SharedPreferences\n")
old_get = """    fun getServerURL(context: Context?): String? {
        return PreferenceManager.getDefaultSharedPreferences(context)
            .getString(SERVER_URL, DEFAULT_SERVER_URL)
    }"""
new_get = """    private fun defaultPreferences(context: Context?): SharedPreferences? {
        val appContext = context?.applicationContext ?: return null
        return appContext.getSharedPreferences("${appContext.packageName}_preferences", Context.MODE_PRIVATE)
    }

    fun getServerURL(context: Context?): String? {
        return defaultPreferences(context)?.getString(SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
    }"""
old_set = """    fun setServerURL(context: Context?, value: String?) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putString(SERVER_URL, if (TextUtils.isEmpty(value)) DEFAULT_SERVER_URL else value)
            .apply()
    }"""
new_set = """    fun setServerURL(context: Context?, value: String?) {
        defaultPreferences(context)?.edit()
            ?.putString(SERVER_URL, if (TextUtils.isEmpty(value)) DEFAULT_SERVER_URL else value)
            ?.apply()
    }"""
if old_get in config_text:
    config_text = config_text.replace(old_get, new_get)
elif "private fun defaultPreferences(context: Context?)" not in config_text:
    raise SystemExit("AusbcConfig PreferenceManager getter anchor not found")
if old_set in config_text:
    config_text = config_text.replace(old_set, new_set)
elif "defaultPreferences(context)?.edit()" not in config_text:
    raise SystemExit("AusbcConfig PreferenceManager setter anchor not found")
if "PreferenceManager" in config_text:
    raise SystemExit("Deprecated PreferenceManager reference remains in AusbcConfig")
config.write_text(config_text)
