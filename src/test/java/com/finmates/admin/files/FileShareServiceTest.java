package com.finmates.admin.files;

import com.finmates.admin.files.FileShareStore.Share;
import com.finmates.admin.files.FileShareStore.SharedFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FileShareServiceTest {

    @TempDir
    Path dir;
    FileShareStore store = mock(FileShareStore.class);
    FileShareService service;
    Share share = new Share(7, "tok", "Docs", null, false, "admin", Instant.now(), null);

    @BeforeEach
    void setUp() throws Exception {
        service = new FileShareService(store, new FileShareAccess("test-secret"), dir.toString(), 1000, 0);
        when(store.share(7)).thenReturn(Optional.of(share));
        when(store.addFile(anyLong(), anyString(), anyString(), anyString(), anyLong(), anyString()))
                .thenAnswer(a -> new SharedFile(1, a.getArgument(0), a.getArgument(1), a.getArgument(2), a.getArgument(3),
                        a.getArgument(4), a.getArgument(5), 1, 0, null, Instant.now()));
    }

    @Test
    void storesTheBytesUnderARandomNameAndKeepsTheOriginalNameForDownload() throws Exception {
        SharedFile f = service.upload(7, "  ", "C:\\Users\\me\\Q4 report.pdf", "application/pdf", 5,
                new ByteArrayInputStream("hello".getBytes()));
        assertThat(f.fileName()).isEqualTo("Q4 report.pdf");
        assertThat(f.title()).isEqualTo("Q4 report");
        assertThat(f.sizeBytes()).isEqualTo(5);
        Path stored = service.pathOf(f);
        assertThat(stored.getParent()).isEqualTo(dir.resolve("7"));
        assertThat(Files.readString(stored)).isEqualTo("hello");
        assertThat(Files.list(dir.resolve("7"))).hasSize(1); // no .part left behind
    }

    @Test
    void refusesFilesOverTheLimitEvenWithoutContentLength() {
        InputStream big = new ByteArrayInputStream(new byte[1500]);
        assertThatThrownBy(() -> service.upload(7, "x", "big.bin", null, -1, big))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
        assertThatThrownBy(() -> service.upload(7, "x", "big.bin", null, 1500, big))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
        verify(store, never()).addFile(anyLong(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void aCutOffUploadLeavesNothingBehind() throws Exception {
        assertThatThrownBy(() -> service.upload(7, "x", "a.bin", null, 10, new ByteArrayInputStream(new byte[4])))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(Files.list(dir.resolve("7"))).isEmpty();
    }

    @Test
    void closedLinksAreGoneAndUnknownOnesNotFound() {
        when(store.shareByToken("old")).thenReturn(Optional.of(
                new Share(8, "old", "Old", Instant.now().minusSeconds(60), false, null, Instant.now(), null)));
        when(store.shareByToken("off")).thenReturn(Optional.of(new Share(9, "off", "Off", null, true, null, Instant.now(), null)));
        when(store.shareByToken("tok")).thenReturn(Optional.of(share));
        assertThat(service.openShare("tok").id()).isEqualTo(7);
        assertThatThrownBy(() -> service.openShare("old"))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.GONE));
        assertThatThrownBy(() -> service.openShare("off"))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.GONE));
        assertThatThrownBy(() -> service.openShare("nope"))
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void cleansNamesAndTitles() {
        assertThat(FileShareService.cleanFileName("../../etc/passwd")).isEqualTo("passwd");
        assertThat(FileShareService.cleanFileName("a\r\nb.txt")).isEqualTo("ab.txt");
        assertThat(FileShareService.cleanFileName("..")).isEqualTo("file");
        assertThat(FileShareService.cleanTitle(null, "notes.v2.txt")).isEqualTo("notes.v2");
        assertThat(FileShareService.cleanTitle("", null)).isEqualTo("Untitled");
        assertThat(FileShareService.cleanTitle("x".repeat(300), null)).hasSize(200);
    }

    @Test
    void downloadNamesWorkInEveryBrowser() {
        assertThat(FileShareControllers.attachment("Q4 report.pdf"))
                .isEqualTo("attachment; filename=\"Q4 report.pdf\"; filename*=UTF-8''Q4%20report.pdf");
        assertThat(FileShareControllers.attachment("Отчёт \"Q4\".pdf"))
                .isEqualTo("attachment; filename=\"_____ _Q4_.pdf\"; filename*=UTF-8''%D0%9E%D1%82%D1%87%D1%91%D1%82%20%22Q4%22.pdf");
    }

    @Test
    void tokensAreLongAndUrlSafe() {
        String t = FileShareService.newToken();
        assertThat(t).hasSize(22).matches("[A-Za-z0-9_-]+");
        assertThat(FileShareService.newToken()).isNotEqualTo(t);
    }

    @Test
    void deletingAShareRemovesItsFolder() throws Exception {
        service.upload(7, "a", "a.txt", null, 1, new ByteArrayInputStream("a".getBytes()));
        service.delete(7);
        verify(store).deleteShare(7);
        assertThat(dir.resolve("7")).doesNotExist();
    }

    @Test
    void reportsUploadsAsBusyUntilShortlyAfterTheLastOneEnds() {
        assertThat(service.uploadsBusy()).isFalse();
        service.upload(7, "a", "a.mkv", null, 3, new ByteArrayInputStream("abc".getBytes()));
        assertThat(service.uploadsBusy()).isTrue(); // the next file of a batch is usually a moment away
    }

    @Test
    void copiesLargeBodiesExactly() throws Exception {
        byte[] data = new byte[3 * 1024 * 1024 + 17];
        new java.util.Random(1).nextBytes(data);
        Path to = dir.resolve("copy.bin");
        assertThat(FileShareService.copy(new ByteArrayInputStream(data), to)).isEqualTo(data.length);
        assertThat(Files.readAllBytes(to)).isEqualTo(data);
    }
}
