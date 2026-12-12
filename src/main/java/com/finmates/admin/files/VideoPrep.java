package com.finmates.admin.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finmates.admin.files.FileShareStore.SharedFile;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Makes a browser-ready MP4 copy of each shared video, one at a time, with ffmpeg. The picture is copied as it is
 * (H.264, HEVC, VP9, AV1; never re-encoded, so it is quick and light on CPU); the sound becomes AAC stereo unless it
 * already is AAC. iPhones can't play MKV at all and no browser plays AC3/DTS sound, so without this many videos
 * would only download. Downloads always give the original file.
 */
@Slf4j
@Component
public class VideoPrep {

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String READY = "READY";
    public static final String UNSUPPORTED = "UNSUPPORTED";
    public static final String FAILED = "FAILED";

    private static final Set<String> COPYABLE_VIDEO = Set.of("h264", "hevc", "vp9", "av1");
    private static final long MAX_RUN_HOURS = 12;

    record Probe(String video, String videoTag, String audio, double durationSeconds) {
    }

    /** What to do with one file: keep the original (it already plays), make a copy with these ffmpeg options, or give up. */
    record Plan(String outcome, List<String> options, String note) {
        static Plan original(String note) {
            return new Plan(READY, List.of(), note);
        }

        static Plan copy(List<String> options, String note) {
            return new Plan(RUNNING, options, note);
        }

        static Plan unsupported(String note) {
            return new Plan(UNSUPPORTED, List.of(), note);
        }
    }

    private final FileShareStore store;
    private final FileShareService files;
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "video-prep");
        t.setDaemon(true);
        return t;
    });
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();
    private final Map<Long, Process> running = new ConcurrentHashMap<>();
    private final Map<Long, Integer> progress = new ConcurrentHashMap<>();
    private final Set<Long> paused = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService pauser = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "video-prep-pauser");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean enabled;

    public VideoPrep(FileShareStore store, FileShareService files) {
        this.store = store;
        this.files = files;
    }

    /** Checks ffmpeg is there, then picks up videos that were never prepared or were cut off by a restart. */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        enabled = works("ffmpeg") && works("ffprobe");
        if (!enabled) {
            log.warn("ffmpeg/ffprobe not found: videos won't get a browser-ready MP4 copy");
            return;
        }
        int n = 0;
        for (SharedFile f : store.filesAwaitingVideo()) {
            if (FileShareControllers.videoType(f.fileName()) != null) {
                enqueue(f);
                n++;
            }
        }
        log.info("Video prep ready (ffmpeg found); {} video(s) queued", n);
        pauser.scheduleWithFixedDelay(this::pauseDuringUploads, 2, 2, TimeUnit.SECONDS);
    }

    /** Suspends a running conversion while files are uploading (they share the pod's CPU) and resumes it after. */
    void pauseDuringUploads() {
        boolean busy = files.uploadsBusy();
        running.forEach((id, p) -> {
            if (!p.isAlive()) return;
            if (busy && paused.add(id)) {
                if (!signal(p, "STOP")) paused.remove(id);
                else log.info("Video prep paused for file {} while uploading", id);
            } else if (!busy && paused.contains(id) && signal(p, "CONT")) {
                paused.remove(id);
                log.info("Video prep resumed for file {}", id);
            }
        });
    }

    private static boolean signal(Process p, String sig) {
        try {
            Process k = new ProcessBuilder("kill", "-" + sig, Long.toString(p.pid())).redirectErrorStream(true).start();
            return k.waitFor(5, TimeUnit.SECONDS) && k.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public void enqueue(SharedFile f) {
        if (!enabled || FileShareControllers.videoType(f.fileName()) == null) return;
        store.setVideo(f.id(), PENDING, null, null);
        progress.remove(f.id());
        if (queued.add(f.id())) worker.submit(() -> run(f.id()));
    }

    /** Stops a running or queued conversion (the file is being deleted). */
    public void cancel(long fileId) {
        queued.remove(fileId);
        Process p = running.remove(fileId);
        if (p != null) p.destroyForcibly();
    }

    /** Percent done while RUNNING, else null. */
    public Integer progress(long fileId) {
        return progress.get(fileId);
    }

    @PreDestroy
    void stop() {
        pauser.shutdownNow();
        worker.shutdownNow();
        running.values().forEach(Process::destroyForcibly);
    }

    void run(long fileId) {
        // Don't start a conversion while files are uploading: both would share the pod's CPU.
        while (files.uploadsBusy()) {
            if (!queued.contains(fileId)) return;
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (!queued.remove(fileId)) return;
        SharedFile f = store.fileById(fileId).orElse(null);
        if (f == null) return;
        Path src = files.pathOf(f);
        Path out = files.videoPathOf(f);
        Path part = out.resolveSibling(out.getFileName() + ".part");
        try {
            if (!Files.isRegularFile(src)) {
                store.setVideo(fileId, FAILED, "The original file is missing.", null);
                return;
            }
            store.setVideo(fileId, RUNNING, null, null);
            Probe probe = probe(src);
            Plan plan = plan(f.fileName(), probe);
            if (!RUNNING.equals(plan.outcome())) {
                store.setVideo(fileId, plan.outcome(), plan.note(), null);
                return;
            }
            if (Files.getFileStore(src.getParent()).getUsableSpace() - f.sizeBytes() < files.minFreeBytes()) {
                store.setVideo(fileId, FAILED, "Not enough free space on the server for the MP4 copy.", null);
                return;
            }
            String error = convert(fileId, src, part, plan.options(), probe.durationSeconds());
            if (store.fileById(fileId).isEmpty()) {
                Files.deleteIfExists(part);
                return;
            }
            if (error != null) {
                Files.deleteIfExists(part);
                store.setVideo(fileId, FAILED, error, null);
                return;
            }
            Files.move(part, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            store.setVideo(fileId, READY, plan.note(), Files.size(out));
            log.info("Video ready: file {} ({}), {} bytes", fileId, plan.note(), Files.size(out));
        } catch (Exception e) {
            log.warn("Video prep failed for file {}: {}", fileId, e.toString());
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                // left for the next attempt to overwrite
            }
            if (store.fileById(fileId).isPresent()) store.setVideo(fileId, FAILED, "Couldn't read the video.", null);
        } finally {
            progress.remove(fileId);
            running.remove(fileId);
            paused.remove(fileId);
        }
    }

    /** Returns null on success, else a short reason. */
    private String convert(long fileId, Path src, Path part, List<String> options, double duration) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("nice", "-n", "10", "ffmpeg", "-hide_banner", "-nostdin", "-y",
                "-i", src.toString()));
        cmd.addAll(options);
        cmd.addAll(List.of("-sn", "-dn", "-map_chapters", "-1", "-movflags", "+faststart", "-threads", "2",
                "-progress", "pipe:1", "-nostats", "-f", "mp4", part.toString()));
        Process p = new ProcessBuilder(cmd).start();
        running.put(fileId, p);
        progress.put(fileId, 0);
        Deque<String> tail = new ArrayDeque<>();
        Thread errors = new Thread(() -> {
            try (var r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) {
                    synchronized (tail) {
                        tail.addLast(line);
                        if (tail.size() > 20) tail.removeFirst();
                    }
                }
            } catch (IOException ignored) {
                // process ended
            }
        }, "video-prep-stderr");
        errors.setDaemon(true);
        errors.start();
        try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = r.readLine()) != null; ) {
                Integer pct = percent(line, duration);
                if (pct != null) progress.put(fileId, pct);
            }
        }
        if (!p.waitFor(MAX_RUN_HOURS, TimeUnit.HOURS)) {
            p.destroyForcibly();
            return "Took too long.";
        }
        errors.join(2000);
        if (p.exitValue() == 0) return null;
        if (!running.containsKey(fileId)) return "Stopped.";
        synchronized (tail) {
            String last = tail.isEmpty() ? "ffmpeg exited with " + p.exitValue() : tail.peekLast();
            return "ffmpeg: " + last;
        }
    }

    private Probe probe(Path src) throws Exception {
        Process p = new ProcessBuilder("ffprobe", "-v", "error", "-print_format", "json",
                "-show_entries", "stream=index,codec_type,codec_name,codec_tag_string:stream_disposition=attached_pic:format=duration",
                src.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(2, TimeUnit.MINUTES) || p.exitValue() != 0) throw new IOException("ffprobe failed: " + out.trim());
        return parseProbe(out);
    }

    /** First real video stream (not cover art), first audio stream, duration in seconds. */
    Probe parseProbe(String ffprobeJson) throws IOException {
        JsonNode root = json.readTree(ffprobeJson);
        String video = null, tag = null, audio = null;
        for (JsonNode s : root.path("streams")) {
            String type = s.path("codec_type").asText();
            if ("video".equals(type) && video == null && s.path("disposition").path("attached_pic").asInt(0) == 0) {
                video = s.path("codec_name").asText(null);
                tag = s.path("codec_tag_string").asText(null);
            } else if ("audio".equals(type) && audio == null) {
                audio = s.path("codec_name").asText(null);
            }
        }
        double duration = root.path("format").path("duration").asDouble(0);
        return new Probe(video, tag, audio, duration);
    }

    static Plan plan(String fileName, Probe p) {
        String ext = extension(fileName);
        String v = p.video() == null ? null : p.video().toLowerCase(Locale.ROOT);
        String a = p.audio() == null ? null : p.audio().toLowerCase(Locale.ROOT);
        if (v == null) return Plan.unsupported("No video track.");
        if (!COPYABLE_VIDEO.contains(v)) {
            return Plan.unsupported(label(v) + " video can't play in browsers without converting the picture. Download it to watch.");
        }
        if (ext.equals("webm")) return Plan.original("Plays as it is (WebM).");
        boolean hevcTagged = !v.equals("hevc") || "hvc1".equalsIgnoreCase(p.videoTag());
        if ((ext.equals("mp4") || ext.equals("m4v")) && (a == null || a.equals("aac") || a.equals("mp3")) && hevcTagged) {
            return Plan.original("Plays as it is (" + label(v) + (a == null ? "" : ", " + label(a)) + ").");
        }
        List<String> o = new ArrayList<>(List.of("-map", "0:V:0", "-c:v", "copy"));
        if (v.equals("hevc")) o.addAll(List.of("-tag:v", "hvc1"));
        String sound;
        if (a == null) {
            o.add("-an");
            sound = "no sound";
        } else {
            o.addAll(List.of("-map", "0:a:0"));
            if (a.equals("aac")) {
                o.addAll(List.of("-c:a", "copy"));
                sound = "AAC sound kept";
            } else {
                o.addAll(List.of("-c:a", "aac", "-b:a", "192k", "-ac", "2"));
                sound = label(a) + " sound converted to AAC";
            }
        }
        return Plan.copy(o, label(v) + " picture copied, " + sound + ".");
    }

    static Integer percent(String progressLine, double duration) {
        if (duration <= 0 || !(progressLine.startsWith("out_time_us=") || progressLine.startsWith("out_time_ms="))) return null;
        try {
            long us = Long.parseLong(progressLine.substring(progressLine.indexOf('=') + 1).trim());
            return (int) Math.max(0, Math.min(99, us / 1_000_000.0 / duration * 100));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String extension(String fileName) {
        String n = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1);
    }

    private static String label(String codec) {
        return switch (codec) {
            case "h264" -> "H.264";
            case "hevc" -> "HEVC";
            case "vp9" -> "VP9";
            case "av1" -> "AV1";
            case "aac" -> "AAC";
            case "ac3" -> "AC3";
            case "eac3" -> "E-AC3";
            case "dts" -> "DTS";
            case "truehd" -> "TrueHD";
            case "mp3" -> "MP3";
            case "opus" -> "Opus";
            case "flac" -> "FLAC";
            default -> codec.toUpperCase(Locale.ROOT);
        };
    }

    private static boolean works(String tool) {
        try {
            Process p = new ProcessBuilder(tool, "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
