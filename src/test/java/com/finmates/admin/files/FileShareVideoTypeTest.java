package com.finmates.admin.files;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FileShareVideoTypeTest {

    @Test
    void videoTypesByExtension() {
        assertThat(FileShareControllers.videoType("Episode 1.MKV")).hasToString("video/x-matroska");
        assertThat(FileShareControllers.videoType("clip.mp4")).hasToString("video/mp4");
        assertThat(FileShareControllers.videoType("clip.m4v")).hasToString("video/mp4");
        assertThat(FileShareControllers.videoType("clip.webm")).hasToString("video/webm");
        assertThat(FileShareControllers.videoType("clip.mov")).hasToString("video/quicktime");
    }

    @Test
    void otherFilesAreNotStreamed() {
        assertThat(FileShareControllers.videoType("page.html")).isNull();
        assertThat(FileShareControllers.videoType("notes.txt")).isNull();
        assertThat(FileShareControllers.videoType("mkv")).isNull();
        assertThat(FileShareControllers.videoType(null)).isNull();
    }
}
