package com.finmates.admin.files;

import com.finmates.admin.files.FileShareStore.Share;
import com.finmates.admin.files.FileShareStore.ShareSummary;
import com.finmates.admin.files.FileShareStore.SharedFile;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Admin › Files: shares of files with one public link each. */
public final class FileShareControllers {

    private FileShareControllers() {
    }

    public record ShareRow(long id, String token, String title, Instant expiresAt, boolean disabled, String createdBy,
                           Instant createdAt, boolean passwordProtected, int fileCount, long totalBytes, long downloads) {
        static ShareRow of(ShareSummary s) {
            Share x = s.share();
            return new ShareRow(x.id(), x.token(), x.title(), x.expiresAt(), x.disabled(), x.createdBy(), x.createdAt(),
                    x.passwordHash() != null, s.fileCount(), s.totalBytes(), s.downloads());
        }
    }

    public record FileRow(long id, String title, String fileName, String contentType, long sizeBytes, long downloads,
                          Instant lastDownloadAt, Instant createdAt) {
        static FileRow of(SharedFile f) {
            return new FileRow(f.id(), f.title(), f.fileName(), f.contentType(), f.sizeBytes(), f.downloads(),
                    f.lastDownloadAt(), f.createdAt());
        }
    }

    public record ShareDetail(long id, String token, String title, Instant expiresAt, boolean disabled, String createdBy,
                              Instant createdAt, boolean passwordProtected, List<FileRow> files) {
    }

    public record ShareRequest(String title, Instant expiresAt, Boolean disabled, String password) {
    }

    public record PasswordRequest(String password) {
    }

    public record UnlockResponse(String key) {
    }

    public record TitleRequest(String title) {
    }

    /** {@code video}: the page offers Watch online (by file extension; whether it plays depends on the codecs). */
    public record PublicFile(long id, String title, String fileName, long sizeBytes, boolean video) {
    }

    public record PublicShare(String title, Instant expiresAt, List<PublicFile> files) {
    }

    @RestController
    @RequestMapping("/api/admin/file-shares")
    @RequiredArgsConstructor
    public static class Admin {

        private final FileShareService service;
        private final FileShareStore store;

        @GetMapping
        public List<ShareRow> list() {
            return store.listShares().stream().map(ShareRow::of).toList();
        }

        @GetMapping("/storage")
        public FileShareService.Storage storage() {
            return service.storage();
        }

        @PostMapping
        public ShareDetail create(@RequestBody ShareRequest req, @AuthenticationPrincipal Jwt jwt) {
            String by = jwt == null ? null : jwt.getClaimAsString("preferred_username");
            return detail(service.create(req.title(), req.expiresAt(), by, req.password()).id());
        }

        @GetMapping("/{id}")
        public ShareDetail get(@PathVariable long id) {
            return detail(id);
        }

        /** Full update: title, expiry (null = never) and disabled. */
        @PutMapping("/{id}")
        public ShareDetail update(@PathVariable long id, @RequestBody ShareRequest req) {
            service.update(id, req.title(), req.expiresAt(), Boolean.TRUE.equals(req.disabled()));
            return detail(id);
        }

        /** Sets a new password (stored as a BCrypt hash) or removes it with an empty one. */
        @PutMapping("/{id}/password")
        public ShareDetail password(@PathVariable long id, @RequestBody PasswordRequest req) {
            service.setPassword(id, req.password());
            return detail(id);
        }

        @DeleteMapping("/{id}")
        public ResponseEntity<Void> delete(@PathVariable long id) {
            service.delete(id);
            return ResponseEntity.noContent().build();
        }

        /** Raw body upload (not multipart): PUT the file's bytes, name and title in the query. */
        @PutMapping("/{id}/files")
        public FileRow upload(@PathVariable long id, @RequestParam String fileName,
                              @RequestParam(required = false) String title, HttpServletRequest request) throws IOException {
            return FileRow.of(service.upload(id, title, fileName, request.getContentType(),
                    request.getContentLengthLong(), request.getInputStream()));
        }

        @PatchMapping("/{id}/files/{fileId}")
        public FileRow rename(@PathVariable long id, @PathVariable long fileId, @RequestBody TitleRequest req) {
            service.renameFile(id, fileId, req.title());
            return FileRow.of(service.requireFile(id, fileId));
        }

        @PostMapping("/{id}/files/{fileId}/move")
        public ResponseEntity<Void> move(@PathVariable long id, @PathVariable long fileId, @RequestParam int direction) {
            service.moveFile(id, fileId, direction);
            return ResponseEntity.noContent().build();
        }

        @DeleteMapping("/{id}/files/{fileId}")
        public ResponseEntity<Void> deleteFile(@PathVariable long id, @PathVariable long fileId) {
            service.deleteFile(id, fileId);
            return ResponseEntity.noContent().build();
        }

        private ShareDetail detail(long id) {
            Share s = service.require(id);
            return new ShareDetail(s.id(), s.token(), s.title(), s.expiresAt(), s.disabled(), s.createdBy(), s.createdAt(),
                    s.passwordHash() != null, service.files(id).stream().map(FileRow::of).toList());
        }
    }

    /** No sign-in: the token in the link is the permission. */
    @RestController
    @RequestMapping("/public/file-shares")
    @RequiredArgsConstructor
    public static class Public {

        private final FileShareService service;
        private final FileShareAccess access;

        @GetMapping("/{token}")
        public ResponseEntity<PublicShare> share(@PathVariable String token, @RequestParam(required = false) String key) {
            Share s = service.openShare(token);
            if (!access.open(s, key)) throw new PasswordRequired();
            List<PublicFile> files = service.files(s.id()).stream()
                    .map(f -> new PublicFile(f.id(), f.title(), f.fileName(), f.sizeBytes(), videoType(f.fileName()) != null))
                    .toList();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new PublicShare(s.title(), s.expiresAt(), files));
        }

        /**
         * Spring answers Range requests for a Resource body (206). The strong ETag and Last-Modified let browsers
         * resume an interrupted download (stored files never change). Counted once per full or from-zero request.
         */
        @GetMapping("/{token}/files/{fileId}")
        public ResponseEntity<Resource> download(@PathVariable String token, @PathVariable long fileId,
                                                 @RequestParam(required = false) String key,
                                                 @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) {
            SharedFile f = openFile(token, fileId, key);
            if (range == null || range.replace(" ", "").startsWith("bytes=0-")) service.countDownload(f.id());
            return fileResponse(f, attachment(f.fileName()), MediaType.APPLICATION_OCTET_STREAM);
        }

        /** The same bytes shown inline for the video player. Video types only, never counted as a download. */
        @GetMapping("/{token}/files/{fileId}/stream")
        public ResponseEntity<Resource> stream(@PathVariable String token, @PathVariable long fileId,
                                               @RequestParam(required = false) String key) {
            SharedFile f = openFile(token, fileId, key);
            MediaType type = videoType(f.fileName());
            if (type == null) {
                throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "This file can't be watched online.");
            }
            return fileResponse(f, "inline; " + attachment(f.fileName()).substring("attachment; ".length()), type);
        }

        private SharedFile openFile(String token, long fileId, String key) {
            Share s = service.openShare(token);
            if (!access.open(s, key)) throw new PasswordRequired();
            SharedFile f = service.requireFile(s.id(), fileId);
            if (!Files.isRegularFile(service.pathOf(f))) {
                throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "This file is no longer available.");
            }
            return f;
        }

        private ResponseEntity<Resource> fileResponse(SharedFile f, String disposition, MediaType type) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header("X-Content-Type-Options", "nosniff")
                    .header("X-Robots-Tag", "noindex, nofollow")
                    .eTag("\"" + f.storageName() + "-" + f.sizeBytes() + "\"")
                    .lastModified(f.createdAt())
                    .cacheControl(CacheControl.noCache().cachePrivate())
                    .contentType(type)
                    .body(new FileSystemResource(service.pathOf(f)));
        }

        /** Checks the share's password and returns an access key for ?key= (12 hours). */
        @PostMapping("/{token}/unlock")
        public UnlockResponse unlock(@PathVariable String token, @RequestBody PasswordRequest req, HttpServletRequest request) {
            Share s = service.openShare(token);
            return new UnlockResponse(access.unlock(s, req.password(), clientIp(request)));
        }
    }

    /** Content type for the player, or null when the file isn't a video browsers might play. */
    static MediaType videoType(String fileName) {
        String n = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ROOT);
        int dot = n.lastIndexOf('.');
        return switch (dot < 0 ? "" : n.substring(dot + 1)) {
            case "mp4", "m4v" -> MediaType.parseMediaType("video/mp4");
            case "webm" -> MediaType.parseMediaType("video/webm");
            case "mkv" -> MediaType.parseMediaType("video/x-matroska");
            case "mov" -> MediaType.parseMediaType("video/quicktime");
            case "ogv" -> MediaType.parseMediaType("video/ogg");
            default -> null;
        };
    }

    /** ingress-nginx sets X-Real-IP; X-Forwarded-For's first hop otherwise; the socket last. */
    static String clientIp(HttpServletRequest request) {
        String real = request.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) return real.trim();
        String fwd = request.getHeader("X-Forwarded-For");
        if (fwd != null && !fwd.isBlank()) return fwd.split(",")[0].trim();
        return request.getRemoteAddr();
    }

    /** 401 with {"message", "passwordRequired": true}, so the page shows the password box. */
    static final class PasswordRequired extends RuntimeException {
    }

    /**
     * {@code attachment; filename="ascii fallback"; filename*=UTF-8''percent-encoded} (RFC 6266). Spring's builder
     * puts RFC 2047 text ({@code =?UTF-8?Q?...?=}) in {@code filename=}, which some clients show literally.
     */
    static String attachment(String name) {
        StringBuilder ascii = new StringBuilder();
        for (char c : name.toCharArray()) ascii.append(c < 0x20 || c > 0x7e || c == '"' || c == '\\' ? '_' : c);
        StringBuilder enc = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "!#$&+-.^_`|~".indexOf(c) >= 0) {
                enc.append(c);
            } else {
                enc.append('%').append(String.format("%02X", b & 0xff));
            }
        }
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + enc;
    }

    /** Errors from these controllers come back as {"message": "..."} (Spring's default body drops the reason). */
    @RestControllerAdvice(assignableTypes = {Admin.class, Public.class})
    public static class Errors {
        @ExceptionHandler(PasswordRequired.class)
        public ResponseEntity<Map<String, Object>> password() {
            return ResponseEntity.status(401).body(Map.of("message", "This link needs a password.", "passwordRequired", true));
        }

        @ExceptionHandler(ResponseStatusException.class)
        public ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("message", e.getReason() == null ? "Request failed" : e.getReason()));
        }
    }
}
