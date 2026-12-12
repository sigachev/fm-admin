package com.finmates.admin.files;

import com.finmates.admin.files.FileShareStore.Share;
import com.finmates.admin.files.FileShareStore.SharedFile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Files an admin shares through a public link. Stored on disk under {@code fm-admin.files.dir}/{shareId}/{uuid}
 * (ZFS on k8s-node-1 in the cluster); the original name is only used for the downloaded file's name.
 */
@Slf4j
@Service
public class FileShareService {

    static final int TITLE_MAX = 200;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final FileShareStore store;
    private final FileShareAccess access;
    private final Path root;
    private final long maxFileBytes;
    private final long minFreeBytes;

    public FileShareService(FileShareStore store, FileShareAccess access,
                            @Value("${fm-admin.files.dir:./data/files}") String dir,
                            @Value("${fm-admin.files.max-file-bytes:21474836480}") long maxFileBytes,
                            @Value("${fm-admin.files.min-free-bytes:2147483648}") long minFreeBytes) throws IOException {
        this.store = store;
        this.access = access;
        this.root = Path.of(dir).toAbsolutePath().normalize();
        this.maxFileBytes = maxFileBytes;
        this.minFreeBytes = minFreeBytes;
        Files.createDirectories(root);
        log.info("File shares stored in {} (max {} bytes per file)", root, maxFileBytes);
    }

    public record Storage(long usableBytes, long totalBytes, long maxFileBytes) {
    }

    public Storage storage() {
        try {
            var fs = Files.getFileStore(root);
            return new Storage(fs.getUsableSpace(), fs.getTotalSpace(), maxFileBytes);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Can't read the storage folder");
        }
    }

    public Share create(String title, Instant expiresAt, String createdBy, String password) {
        return store.createShare(newToken(), cleanTitle(title, null), expiresAt, createdBy, access.hashOrNull(password));
    }

    /** Sets a new password, or removes it when blank. Old access keys stop working either way. */
    public void setPassword(long id, String password) {
        require(id);
        store.setPassword(id, access.hashOrNull(password));
    }

    public Share require(long id) {
        return store.share(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Share not found"));
    }

    public SharedFile requireFile(long shareId, long fileId) {
        return store.file(shareId, fileId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "File not found"));
    }

    public void update(long id, String title, Instant expiresAt, boolean disabled) {
        require(id);
        store.updateShare(id, cleanTitle(title, null), expiresAt, disabled);
    }

    public void delete(long id) {
        require(id);
        store.deleteShare(id);
        deleteTree(root.resolve(Long.toString(id)));
    }

    /** Gap after the last upload before {@link #uploadsBusy()} turns false (the admin page sends files one after another). */
    static final long UPLOAD_QUIET_MS = 20_000;
    private static final int COPY_BUFFER = 1 << 20;

    private final AtomicInteger activeUploads = new AtomicInteger();
    private volatile long lastUploadEnded;

    /** True while a file is being uploaded or one finished moments ago: video conversion waits so uploads get the CPU. */
    public boolean uploadsBusy() {
        return activeUploads.get() > 0 || System.currentTimeMillis() - lastUploadEnded < UPLOAD_QUIET_MS;
    }

    /** Streams the request body to disk; no multipart, so a multi-GB upload never sits in memory or a temp copy. */
    public SharedFile upload(long shareId, String title, String fileName, String contentType, long contentLength,
                             InputStream body) {
        require(shareId);
        if (contentLength > maxFileBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Files can be at most " + gb(maxFileBytes));
        }
        Storage s = storage();
        if (contentLength > 0 && s.usableBytes() - contentLength < minFreeBytes) {
            throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE,
                    "Not enough free space on the server (" + gb(s.usableBytes()) + " free)");
        }
        String name = cleanFileName(fileName);
        String storageName = UUID.randomUUID().toString();
        Path dir = root.resolve(Long.toString(shareId));
        Path part = dir.resolve(storageName + ".part");
        long written;
        activeUploads.incrementAndGet();
        try {
            Files.createDirectories(dir);
            try (InputStream in = new LimitedInputStream(body, maxFileBytes)) {
                written = copy(in, part);
            }
            if (contentLength >= 0 && written != contentLength) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The upload was cut off; try again");
            }
            if (written == 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The file is empty");
            }
            Files.move(part, dir.resolve(storageName), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
            }
            if (e instanceof ResponseStatusException rse) throw rse;
            if (e instanceof TooLargeException) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Files can be at most " + gb(maxFileBytes));
            }
            log.warn("Upload to share {} failed: {}", shareId, e.toString());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The upload didn't finish; try again");
        } finally {
            lastUploadEnded = System.currentTimeMillis();
            activeUploads.decrementAndGet();
        }
        String type = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType.trim();
        if (type.length() > 150) type = "application/octet-stream";
        return store.addFile(shareId, cleanTitle(title, name), name, type, written, storageName);
    }

    public void renameFile(long shareId, long fileId, String title) {
        SharedFile f = requireFile(shareId, fileId);
        store.renameFile(shareId, fileId, cleanTitle(title, f.fileName()));
    }

    public void moveFile(long shareId, long fileId, int direction) {
        requireFile(shareId, fileId);
        store.moveFile(shareId, fileId, direction < 0 ? -1 : 1);
    }

    public void deleteFile(long shareId, long fileId) {
        SharedFile f = requireFile(shareId, fileId);
        store.deleteFile(shareId, fileId);
        for (Path p : List.of(pathOf(f), videoPathOf(f), videoPathOf(f).resolveSibling(f.storageName() + ".mp4.part"))) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException e) {
                log.warn("Could not delete {}: {}", p, e.toString());
            }
        }
    }

    /** The share behind a public link, or 404/410 when there is none or it is closed. */
    public Share openShare(String token) {
        Share s = store.shareByToken(token == null ? "" : token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "This link doesn't exist."));
        if (!s.openAt(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.GONE, "This link has expired.");
        }
        return s;
    }

    public List<SharedFile> files(long shareId) {
        return store.files(shareId);
    }

    public Path pathOf(SharedFile f) {
        return root.resolve(Long.toString(f.shareId())).resolve(f.storageName());
    }

    /** The browser-ready MP4 copy made by {@link VideoPrep}, next to the original. */
    public Path videoPathOf(SharedFile f) {
        return root.resolve(Long.toString(f.shareId())).resolve(f.storageName() + ".mp4");
    }

    long minFreeBytes() {
        return minFreeBytes;
    }

    public void countDownload(long fileId) {
        store.countDownload(fileId);
    }

    static String newToken() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Last path segment, no control characters, at most 255 characters. */
    static String cleanFileName(String raw) {
        String s = raw == null ? "" : raw;
        s = s.substring(Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\')) + 1);
        s = s.replaceAll("[\\p{Cntrl}]", "").strip();
        if (s.isEmpty() || s.equals(".") || s.equals("..")) s = "file";
        return s.length() > 255 ? s.substring(s.length() - 255) : s;
    }

    /** Blank title = the file name without its extension (or "Untitled" for a share). */
    static String cleanTitle(String raw, String fileName) {
        String s = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}]", " ").strip();
        if (s.isEmpty() && fileName != null) {
            int dot = fileName.lastIndexOf('.');
            s = dot > 0 ? fileName.substring(0, dot) : fileName;
        }
        if (s.isEmpty()) s = "Untitled";
        return s.length() > TITLE_MAX ? s.substring(0, TITLE_MAX) : s;
    }

    static String gb(long bytes) {
        return String.format("%.1f GB", bytes / 1_073_741_824.0);
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("Could not delete {}: {}", p, e.toString());
                }
            });
        } catch (IOException e) {
            log.warn("Could not delete {}: {}", dir, e.toString());
        }
    }

    static final class TooLargeException extends IOException {
    }

    /** Copies with a 1 MB buffer (Files.copy uses 16 KB): fewer reads/writes per GB on a small CPU allowance. */
    static long copy(InputStream in, Path to) throws IOException {
        byte[] buf = new byte[COPY_BUFFER];
        long n = 0;
        try (OutputStream out = Files.newOutputStream(to)) {
            for (int r; (r = in.read(buf)) != -1; ) {
                out.write(buf, 0, r);
                n += r;
            }
        }
        return n;
    }

    /** Fails the copy once more than {@code max} bytes arrive, even when the client sent no Content-Length. */
    static final class LimitedInputStream extends FilterInputStream {
        private final long max;
        private long count;

        LimitedInputStream(InputStream in, long max) {
            super(in);
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0 && ++count > max) throw new TooLargeException();
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = super.read(buf, off, len);
            if (n > 0 && (count += n) > max) throw new TooLargeException();
            return n;
        }
    }
}
