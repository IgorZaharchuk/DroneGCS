package ru.dronegcs.testlab;

import android.os.Process;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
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
            JSONArray entries = new JSONArray();
            List<String> paths = new ArrayList<>();
            String[] fixed = {
                    "/proc/stat", "/proc/meminfo", "/proc/pressure/cpu", "/proc/self/cgroup", "/proc/self/status",
                    "/sys/devices/system/cpu/online",
                    "/sys/devices/system/cpu/cpufreq",
                    "/sys/fs/cgroup", "/sys/fs/cgroup/cpu.uclamp.min", "/sys/fs/cgroup/cpu.uclamp.max",\n                    "/dev/cpuset", "/dev/cpuctl",
                    "/sys/class/devfreq", "/sys/class/kgsl/kgsl-3d0",
                    "/sys/kernel/debug", "/sys/kernel/debug/kgsl", "/sys/kernel/debug/sched_features",\n                    "/sys/kernel/debug/dma_buf/bufinfo", "/sys/kernel/dmabuf/buffers",
                    "/sys/class/thermal", "/sys/class/dma_heap",
                    "/dev/dma_heap", "/dev/adsprpc-smd",
                    "/dev/fastrpc-cdsp", "/dev/fastrpc-adsp",
                    "/sys/class/adsprpc", "/sys/kernel/debug/adsprpc",\n                    "/sys/devices/platform/soc",
                    "/sys/class/misc"
            };
            for (String path : fixed) paths.add(path);
            addChildren(paths, "/sys/devices/system/cpu/cpufreq", "policy", 16);
            addChildren(paths, "/sys/class/devfreq", null, 64);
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
