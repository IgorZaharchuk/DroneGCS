#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/asset_manager.h>
#include <android/log.h>
#include <net.h>
#include <gpu.h>
#include <chrono>
#include <memory>
#include <mutex>
#include <string>
#include <vector>
#include <cstring>

namespace {
constexpr const char* TAG = "DroneGCS-NCNN";
std::mutex g_mutex;
std::unique_ptr<ncnn::Net> g_net;
std::string g_input_name;
std::string g_output_name;
std::string g_status = "NOT_INITIALIZED";
std::string g_last_run = "N/A";
int g_input_size = 0;
int g_output_elements = 0;
bool g_gpu_instance = false;

std::string javaString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

jstring toJava(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

void clearRuntime() {
    g_net.reset();
    if (g_gpu_instance) {
        ncnn::destroy_gpu_instance();
        g_gpu_instance = false;
    }
    g_input_name.clear();
    g_output_name.clear();
    g_input_size = 0;
    g_output_elements = 0;
}

long long elapsedUs(const std::chrono::steady_clock::time_point& start) {
    return std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::steady_clock::now() - start).count();
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_backend_ncnn_NcnnVulkanRuntime_nativeInitialize(
    JNIEnv* env, jobject, jobject asset_manager, jstring param_asset, jstring model_asset, jint input_size) {
    std::lock_guard<std::mutex> lock(g_mutex);
    clearRuntime();
    if (!asset_manager || input_size != 960) {
        g_status = "UNSUPPORTED | expected Android assets and the qualified 960 profile";
        return toJava(env, g_status);
    }
    AAssetManager* assets = AAssetManager_fromJava(env, asset_manager);
    if (!assets) {
        g_status = "FAIL | AAssetManager_fromJava returned null";
        return toJava(env, g_status);
    }
    const std::string param = javaString(env, param_asset);
    const std::string model = javaString(env, model_asset);
    if (param.empty() || model.empty()) {
        g_status = "FAIL | model asset names are empty";
        return toJava(env, g_status);
    }

    const int gpu_result = ncnn::create_gpu_instance();
    g_gpu_instance = gpu_result == 0;
    if (gpu_result != 0 || ncnn::get_gpu_count() < 1) {
        g_status = "UNSUPPORTED | NCNN Vulkan GPU initialization failed; result=" +
            std::to_string(gpu_result) + "; gpuCount=" + std::to_string(ncnn::get_gpu_count());
        clearRuntime();
        return toJava(env, g_status);
    }
    const int gpu_index = ncnn::get_default_gpu_index();
    const ncnn::VulkanDevice* vk_device = ncnn::get_gpu_device(gpu_index);
    if (!vk_device || !vk_device->is_valid()) {
        g_status = "FAIL | selected NCNN Vulkan device is absent or invalid";
        clearRuntime();
        return toJava(env, g_status);
    }

    const ncnn::GpuInfo& gpu = vk_device->info;
    if (gpu.type() == VK_PHYSICAL_DEVICE_TYPE_CPU) {
        g_status = "FAIL | selected NCNN Vulkan device reports CPU device type";
        clearRuntime();
        return toJava(env, g_status);
    }

    auto net = std::make_unique<ncnn::Net>();
    net->opt.use_vulkan_compute = true;
    net->opt.num_threads = 1;
    net->opt.use_fp16_packed = false;
    net->opt.use_fp16_storage = false;
    net->opt.use_fp16_arithmetic = false;
    net->opt.use_int8_inference = false;
    net->set_vulkan_device(vk_device);

    if (net->load_param(assets, param.c_str()) != 0 || net->load_model(assets, model.c_str()) != 0) {
        g_status = "FAIL | NCNN failed to load YOLO11n model assets";
        net.reset();
        clearRuntime();
        return toJava(env, g_status);
    }
    if (net->input_names().empty() || net->output_names().empty()) {
        g_status = "FAIL | NCNN model has no named input/output blobs";
        net.reset();
        clearRuntime();
        return toJava(env, g_status);
    }

    int layer_count = 0;
    std::vector<std::string> non_vulkan_details;
    for (size_t layer_index = 0; layer_index < net->layers().size(); ++layer_index) {
        const ncnn::Layer* layer = net->layers()[layer_index];
        if (!layer) continue;
        ++layer_count;
        if (!layer->support_vulkan) {
            std::string detail = "index=" + std::to_string(layer_index);
#if defined(NCNN_STRING) && NCNN_STRING
            detail += " type=" + layer->type + " name=" + layer->name;
#else
            detail += " typeIndex=" + std::to_string(layer->typeindex);
#endif
            non_vulkan_details.emplace_back(std::move(detail));
        }
    }
    if (layer_count == 0 || !non_vulkan_details.empty()) {
        std::string details;
        for (size_t i = 0; i < non_vulkan_details.size(); ++i) {
            if (i != 0) details += " ; ";
            details += non_vulkan_details[i];
        }
        g_status = "FAIL | model contains layers without Vulkan implementation; layers=" +
            std::to_string(layer_count) + "; nonVulkan=" +
            std::to_string(non_vulkan_details.size()) + "; details=[" + details + "]";
        __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", g_status.c_str());
        net.reset();
        clearRuntime();
        return toJava(env, g_status);
    }

    g_input_name = net->input_names().front();
    g_output_name = net->output_names().front();
    g_input_size = input_size;
    g_output_elements = 84 * 18900;
    g_net = std::move(net);
    g_status = std::string("READY | backend=NCNN-Vulkan | device=") + gpu.device_name() +
        " | vendorId=" + std::to_string(gpu.vendor_id()) +
        " | gpuIndex=" + std::to_string(gpu_index) +
        " | vulkanCompute=enabled | modelLayers=" + std::to_string(layer_count) +
        " | nonVulkanLayers=0 | precision=FP32 | input=" + g_input_name +
        " | output=" + g_output_name + " | inputSize=960";
    __android_log_print(ANDROID_LOG_INFO, TAG, "%s", g_status.c_str());
    return toJava(env, g_status);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_ru_dronegcs_ai_backend_ncnn_NcnnVulkanRuntime_nativeRun(
    JNIEnv* env, jobject, jfloatArray input) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_net || !input || env->GetArrayLength(input) != 3 * g_input_size * g_input_size) {
        g_last_run = "FAIL | runtime is not initialized or input tensor shape is invalid";
        return nullptr;
    }
    jboolean copied = JNI_FALSE;
    jfloat* input_data = env->GetFloatArrayElements(input, &copied);
    if (!input_data) {
        g_last_run = "FAIL | unable to access input tensor";
        return nullptr;
    }

    const auto run_start = std::chrono::steady_clock::now();
    ncnn::Mat input_mat(g_input_size, g_input_size, 3, input_data, sizeof(float));
    ncnn::Extractor extractor = g_net->create_extractor();
    int input_status = extractor.input(g_input_name.c_str(), input_mat);
    ncnn::Mat output;
    int output_status = input_status == 0 ? extractor.extract(g_output_name.c_str(), output) : input_status;
    env->ReleaseFloatArrayElements(input, input_data, JNI_ABORT);
    const long long inference_us = elapsedUs(run_start);

    if (output_status != 0 || output.empty() || output.total() != static_cast<size_t>(g_output_elements) || output.elemsize != sizeof(float)) {
        g_last_run = "FAIL | Vulkan inference/output extraction failed; status=" +
            std::to_string(output_status) + "; dims=" + std::to_string(output.dims) +
            "; w=" + std::to_string(output.w) + "; h=" + std::to_string(output.h) +
            "; c=" + std::to_string(output.c) + "; total=" + std::to_string(output.total());
        return nullptr;
    }

    std::vector<float> canonical(g_output_elements);
    const int candidates = 18900;
    const int channels = 84;
    const float* source = static_cast<const float*>(output.data);
    if (output.w == channels && output.h == candidates) {
        for (int candidate = 0; candidate < candidates; ++candidate)
            for (int channel = 0; channel < channels; ++channel)
                canonical[channel * candidates + candidate] = source[candidate * channels + channel];
    } else if (output.w == candidates && output.h == channels) {
        std::memcpy(canonical.data(), source, canonical.size() * sizeof(float));
    } else {
        g_last_run = "FAIL | unexpected YOLO11n NCNN output layout; dims=" +
            std::to_string(output.dims) + "; w=" + std::to_string(output.w) +
            "; h=" + std::to_string(output.h) + "; c=" + std::to_string(output.c);
        return nullptr;
    }

    jfloatArray result = env->NewFloatArray(g_output_elements);
    if (!result) {
        g_last_run = "FAIL | unable to allocate output array";
        return nullptr;
    }
    env->SetFloatArrayRegion(result, 0, g_output_elements, canonical.data());
    g_last_run = "PASS | inference=NCNN-Vulkan | cpuFallback=disabled-by-layer-audit" 
        " | outputLayout=channels-first | outputElements=" + std::to_string(g_output_elements) +
        " | inferenceMs=" + std::to_string(inference_us / 1000.0);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_ru_dronegcs_ai_backend_ncnn_NcnnVulkanRuntime_nativeStatus(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return toJava(env, g_status + "\n" + g_last_run);
}

extern "C" JNIEXPORT void JNICALL
Java_ru_dronegcs_ai_backend_ncnn_NcnnVulkanRuntime_nativeClose(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    clearRuntime();
    g_status = "CLOSED";
    g_last_run = "N/A";
}
