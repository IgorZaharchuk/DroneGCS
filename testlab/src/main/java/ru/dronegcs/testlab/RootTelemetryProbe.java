package ru.dronegcs.testlab;

import android.os.Process;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Trusted, read-only RootCore probe. Never writes to kernel or device nodes. */
public final class RootTelemetryProbe {
    public RootTelemetryProbe() {}

    public String snapshot() {
        JSONObject out = new JSONObject();
        try {
            out.put("uid", Process.myUid());
            out.put("procStat", read("/proc/stat", 4096));
            out.put("meminfo", read("/proc/meminfo", 4096));
            out.put("cpuOnline", read("/sys/devices/system/cpu/online", 256));
            out.put("cpuPolicies", cpuPolicies());
            out.put("devfreq", devfreq());
            out.put("thermalZones", thermalZones());
            out.put("kgsl", fixedFiles("/sys/class/kgsl/kgsl-3d0",
                    new String[]{"gpu_busy_percentage", "gpuclk", "max_gpuclk",
                            "min_gpuclk", "devfreq/cur_freq", "devfreq/min_freq",
                            "devfreq/max_freq"}));
        } catch (Throwable error) {
            try { out.put("probeError", error.getClass().getName() + ": " + error.getMessage()); }
            catch (Throwable ignored) {}
        }
        return out.toString();
    }

    /** Inventory only: canWrite() is advisory; no write test is attempted. */
    public String audit() {
        JSONObject out = new JSONObject();
        try {
            out.put("schema", 1);
            out.put("uid", Process.myUid());
            out.put("writeTestsPerformed", false);
            out.put("jpegHardwareInventory", jpegHardwareInventory());
            JSONArray entries = new JSONArray();
            List<String> paths = new ArrayList<>();
            String[] fixed = {
                    "/proc/stat", "/proc/meminfo", "/proc/pressure/cpu", "/proc/self/cgroup", "/proc/self/status",
                    "/sys/devices/system/cpu/online",
                    "/sys/devices/system/cpu/cpufreq",
                    "/sys/fs/cgroup", "/sys/fs/cgroup/cpu.uclamp.min", "/sys/fs/cgroup/cpu.uclamp.max",
                    "/dev/cpuset", "/dev/cpuctl",
                    "/sys/class/devfreq", "/sys/class/kgsl/kgsl-3d0",
                    "/sys/kernel/debug", "/sys/kernel/debug/kgsl", "/sys/kernel/debug/sched_features",
                    "/sys/kernel/debug/dma_buf/bufinfo", "/sys/kernel/dmabuf/buffers",
                    "/sys/class/thermal", "/sys/class/dma_heap",
                    "/dev/dma_heap", "/dev/adsprpc-smd",
                    "/dev/fastrpc-cdsp", "/dev/fastrpc-adsp",
                    "/sys/class/adsprpc", "/sys/kernel/debug/adsprpc",
                    "/sys/devices/platform/soc",
                    "/sys/class/misc"
            };
            for (String path : fixed) paths.add(path);
            addChildren(paths, "/sys/devices/system/cpu/cpufreq", "policy", 16);
            addChildren(paths, "/sys/class/devfreq", null, 64);
            // Enumerate one level of Qualcomm KGSL sysfs/debugfs nodes to discover
            // vendor-specific scheduler/LPAC diagnostics without assuming node names.
            addChildren(paths, "/sys/class/kgsl/kgsl-3d0", null, 128);
            addChildren(paths, "/sys/kernel/debug/kgsl", null, 128);
            addChildren(paths, "/sys/kernel/debug/kgsl/kgsl-3d0", null, 128);
            addChildren(paths, "/sys/class/thermal", "thermal_zone", 64);
            addChildren(paths, "/sys/class/dma_heap", null, 32);
            addChildren(paths, "/dev", "fastrpc", 32);
            addChildren(paths, "/dev", "adsprpc", 16);
            addChildren(paths, "/sys/class/misc", "fastrpc", 16);
            for (String path : paths) entries.put(inspect(path));
            out.put("entries", entries);
            out.put("summary", summarize(entries));
        } catch (Throwable error) {
            try { out.put("auditError", error.getClass().getName() + ": " + error.getMessage()); }
            catch (Throwable ignored) {}
        }
        return out.toString();
    }


    /**
     * Read-only inventory of vendor JPEG/image codec libraries, HAL modules,
     * media configuration files and related service executables. Presence is
     * only a lead: it does not prove that an app-callable hardware JPEG API exists.
     */
    private static JSONObject jpegHardwareInventory() {
        JSONObject out = new JSONObject();
        JSONArray libraries = new JSONArray();
        JSONArray services = new JSONArray();
        JSONArray configs = new JSONArray();
        String[] libraryDirs = {
                "/vendor/lib64", "/vendor/lib64/hw", "/odm/lib64", "/odm/lib64/hw",
                "/system/lib64", "/system_ext/lib64"
        };
        String[] serviceDirs = {"/vendor/bin/hw", "/odm/bin/hw", "/system/bin"};
        String[] configFiles = {
                "/vendor/etc/media_codecs.xml", "/vendor/etc/media_codecs_performance.xml",
                "/odm/etc/media_codecs.xml", "/odm/etc/media_codecs_performance.xml",
                "/system/etc/media_codecs.xml", "/system/etc/media_codecs_performance.xml",
                "/vendor/etc/vintf/manifest.xml", "/odm/etc/vintf/manifest.xml"
        };
        String[] tokens = {
                "jpeg", "jpg", "jpe", "imagecodec", "image_codec", "mmjpeg",
                "mmcamera", "camx", "qcodec", "codec2", "omx"
        };
        try {
            for (String dirPath : libraryDirs) {
                File dir = new File(dirPath);
                File[] children = dir.listFiles();
                if (children == null) continue;
                for (File child : children) {
                    String name = child.getName().toLowerCase(java.util.Locale.ROOT);
                    if (containsAny(name, tokens)) {
                        libraries.put(dirPath + "/" + child.getName());
                    }
                }
            }
            for (String dirPath : serviceDirs) {
                File dir = new File(dirPath);
                File[] children = dir.listFiles();
                if (children == null) continue;
                for (File child : children) {
                    String name = child.getName().toLowerCase(java.util.Locale.ROOT);
                    if (containsAny(name, new String[]{"jpeg", "image", "camera", "codec", "mm"}) &&
                            child.isFile()) {
                        services.put(dirPath + "/" + child.getName());
                    }
                }
            }
            for (String path : configFiles) {
                File file = new File(path);
                if (!file.isFile() || !file.canRead()) continue;
                String content = read(path, 256 * 1024);
                String lower = content.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("jpeg") || lower.contains("image/") ||
                        lower.contains("mjpeg") || lower.contains("mjpg")) {
                    JSONObject item = new JSONObject();
                    item.put("path", path);
                    item.put("mentionsJpegOrImage", true);
                    item.put("sample", content.length() > 8192 ? content.substring(0, 8192) : content);
                    configs.put(item);
                }
            }
            out.put("libraryCandidates", libraries);
            out.put("serviceCandidates", services);
            out.put("mediaConfigCandidates", configs);
            out.put("searchedLibraryDirectories", new JSONArray(libraryDirs));
            out.put("searchedServiceDirectories", new JSONArray(serviceDirs));
            out.put("note", "candidate presence is not proof of hardware decode or an app-callable API; empty results do not prove hardware absence");
        } catch (Throwable error) {
            try { out.put("inventoryError", error.getClass().getSimpleName() + ":" + error.getMessage()); }
            catch (Throwable ignored) {}
        }
        return out;
    }

    /** One read-only sample for staged GPU load tests; no sysfs writes are performed. */
    /** Read-only SurfaceFlinger dump executed under the RootCore privileged identity. */
    public String surfaceFlingerDump() {
        File output = null;
        java.lang.Process process = null;
        JSONObject result = new JSONObject();
        try {
            if (Process.myUid() != 0) {
                result.put("status", "ROOT_REQUIRED");
                result.put("uid", Process.myUid());
                return result.toString();
            }
            output = new File("/data/local/tmp/dronegcs-surfaceflinger-" +
                    Process.myPid() + "-" + System.nanoTime() + ".txt");
            process = new ProcessBuilder("/system/bin/dumpsys", "SurfaceFlinger")
                    .redirectErrorStream(true)
                    .redirectOutput(output)
                    .start();
            boolean completed = process.waitFor(18, java.util.concurrent.TimeUnit.SECONDS);
            if (!completed) {
                process.destroyForcibly();
                result.put("status", "TIMEOUT");
                result.put("timeoutMs", 18000);
                return result.toString();
            }
            long length = output.isFile() ? output.length() : 0L;
            // Do not return the full dumpsys payload through RootCore Binder.
            // Keep only a bounded excerpt around the unique Test Lab probe layer.
            final int maxReturnedChars = 12 * 1024;
            final int contextLines = 64;
            StringBuilder excerpt = new StringBuilder();
            boolean layerFound = false;
            boolean excerptTruncated = false;
            int remainingLines = 0;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new java.io.FileInputStream(output), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!layerFound && line.contains("DroneGCS-HWC-Probe-")) {
                        layerFound = true;
                        remainingLines = contextLines;
                    }
                    if (!layerFound || remainingLines <= 0) continue;
                    String safeLine = line.length() > 2048 ? line.substring(0, 2048) : line;
                    int required = safeLine.length() + 1;
                    if (excerpt.length() + required > maxReturnedChars) {
                        excerptTruncated = true;
                        break;
                    }
                    excerpt.append(safeLine).append('\n');
                    remainingLines--;
                }
            }
            result.put("status", "CAPTURED");
            result.put("uid", Process.myUid());
            result.put("exitCode", process.exitValue());
            result.put("outputBytes", length);
            result.put("returnedBytes", excerpt.toString().getBytes(StandardCharsets.UTF_8).length);
            result.put("filtered", true);
            result.put("layerFound", layerFound);
            result.put("truncated", excerptTruncated);
            result.put("text", excerpt.toString());
        } catch (Throwable error) {
            try {
                result.put("status", "ERROR");
                result.put("error", error.getClass().getSimpleName() + ":" + error.getMessage());
                result.put("uid", Process.myUid());
            } catch (Throwable ignored) {}
        } finally {
            if (process != null) process.destroy();
            if (output != null) try { Files.deleteIfExists(output.toPath()); } catch (Throwable ignored) {}
        }
        return result.toString();
    }
    public String gpuLoadSample() {
        JSONObject out = new JSONObject();
        try {
            out.put("elapsedRealtimeNs", System.nanoTime());
            out.put("gpuclk", read("/sys/class/kgsl/kgsl-3d0/gpuclk", 128));
            out.put("gpuBusyPercentage", read("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage", 128));
            out.put("gpubusy", read("/sys/class/kgsl/kgsl-3d0/gpubusy", 128));
            out.put("gpuClockStats", read("/sys/class/kgsl/kgsl-3d0/gpu_clock_stats", 4096));
            out.put("pagefaultStat", read("/proc/" + Process.myPid() + "/stat", 2048));
            out.put("readOnly", true);
        } catch (Throwable error) {
            try { out.put("sampleError", error.getClass().getSimpleName() + ":" + error.getMessage()); }
            catch (Throwable ignored) {}
        }
        return out.toString();
    }

    private static boolean containsAny(String value, String[] tokens) {
        for (String token : tokens) if (value.contains(token)) return true;
        return false;
    }

    private static void addChildren(List<String> paths, String parent, String prefix, int limit) {
        File dir = new File(parent);
        File[] children = dir.listFiles();
        if (children == null) return;
        int count = 0;
        for (File child : children) {
            if (prefix == null || child.getName().startsWith(prefix)) {
                paths.add(child.getPath());
                if (++count >= limit) break;
            }
        }
    }

    private static JSONObject inspect(String path) {
        JSONObject item = new JSONObject();
        File file = new File(path);
        try {
            item.put("path", path);
            item.put("exists", file.exists());
            item.put("directory", file.isDirectory());
            item.put("file", file.isFile());
            item.put("readable", file.canRead());
            item.put("writableHint", file.canWrite());
            item.put("writeProbe", "NOT_PERFORMED_READ_ONLY");
            if (file.isFile() && file.canRead()) item.put("sample", read(path, 256));
            if (file.isDirectory()) {
                File[] children = file.listFiles();
                item.put("childrenCount", children == null ? JSONObject.NULL : children.length);
            }
        } catch (Throwable error) {
            try { item.put("error", error.getClass().getSimpleName() + ":" + error.getMessage()); }
            catch (Throwable ignored) {}
        }
        return item;
    }

    private static JSONObject summarize(JSONArray entries) {
        int exists = 0, readable = 0, writableHint = 0;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;
            if (item.optBoolean("exists")) exists++;
            if (item.optBoolean("readable")) readable++;
            if (item.optBoolean("writableHint")) writableHint++;
        }
        JSONObject summary = new JSONObject();
        try {
            summary.put("checked", entries.length());
            summary.put("exists", exists);
            summary.put("readable", readable);
            summary.put("writableHint", writableHint);
            summary.put("note", "writableHint is advisory; no writes were attempted");
        } catch (Throwable ignored) {}
        return summary;
    }

    private static JSONArray cpuPolicies() {
        JSONArray result = new JSONArray();
        File[] dirs = new File("/sys/devices/system/cpu/cpufreq").listFiles();
        if (dirs == null) return result;
        for (File dir : dirs) {
            if (!dir.getName().startsWith("policy")) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("policy", dir.getName());
                item.put("relatedCpus", read(new File(dir, "related_cpus").getPath(), 256));
                item.put("scalingCurFreq", read(new File(dir, "scaling_cur_freq").getPath(), 128));
                item.put("scalingMinFreq", read(new File(dir, "scaling_min_freq").getPath(), 128));
                item.put("scalingMaxFreq", read(new File(dir, "scaling_max_freq").getPath(), 128));
                item.put("scalingGovernor", read(new File(dir, "scaling_governor").getPath(), 128));
                item.put("cpuinfoMinFreq", read(new File(dir, "cpuinfo_min_freq").getPath(), 128));
                item.put("cpuinfoMaxFreq", read(new File(dir, "cpuinfo_max_freq").getPath(), 128));
            } catch (Throwable error) {
                try { item.put("error", error.toString()); } catch (Throwable ignored) {}
            }
            result.put(item);
        }
        return result;
    }

    private static JSONArray devfreq() {
        JSONArray result = new JSONArray();
        File[] dirs = new File("/sys/class/devfreq").listFiles();
        if (dirs == null) return result;
        for (File dir : dirs) {
            JSONObject item = new JSONObject();
            try {
                item.put("name", dir.getName());
                item.put("curFreq", read(new File(dir, "cur_freq").getPath(), 128));
                item.put("minFreq", read(new File(dir, "min_freq").getPath(), 128));
                item.put("maxFreq", read(new File(dir, "max_freq").getPath(), 128));
                item.put("governor", read(new File(dir, "governor").getPath(), 128));
                item.put("busyTime", read(new File(dir, "busy_time").getPath(), 128));
                item.put("totalTime", read(new File(dir, "total_time").getPath(), 128));
            } catch (Throwable error) {
                try { item.put("error", error.toString()); } catch (Throwable ignored) {}
            }
            result.put(item);
        }
        return result;
    }

    private static JSONArray thermalZones() {
        JSONArray result = new JSONArray();
        File[] dirs = new File("/sys/class/thermal").listFiles();
        if (dirs == null) return result;
        for (File dir : dirs) {
            if (!dir.getName().startsWith("thermal_zone")) continue;
            JSONObject item = new JSONObject();
            try {
                item.put("zone", dir.getName());
                item.put("type", read(new File(dir, "type").getPath(), 128));
                item.put("temp", read(new File(dir, "temp").getPath(), 128));
            } catch (Throwable error) {
                try { item.put("error", error.toString()); } catch (Throwable ignored) {}
            }
            result.put(item);
        }
        return result;
    }

    private static JSONObject fixedFiles(String base, String[] names) {
        JSONObject result = new JSONObject();
        for (String name : names) {
            try { result.put(name, read(new File(base, name).getPath(), 128)); }
            catch (Throwable error) {
                try { result.put(name, JSONObject.NULL); } catch (Throwable ignored) {}
            }
        }
        return result;
    }

    private static String read(String path, int maxBytes) {
        File file = new File(path);
        if (!file.isFile()) return "UNAVAILABLE";
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            return new String(bytes, 0, Math.min(bytes.length, maxBytes), StandardCharsets.UTF_8).trim();
        } catch (Throwable error) {
            return "ERROR:" + error.getClass().getSimpleName() + ":" + error.getMessage();
        }
    }
}
