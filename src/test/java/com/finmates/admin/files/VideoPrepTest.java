package com.finmates.admin.files;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class VideoPrepTest {

    private final VideoPrep prep = new VideoPrep(mock(FileShareStore.class), mock(FileShareService.class));

    @Test
    void mkvWithAc3GetsCopiedPictureAndAacSound() {
        var plan = VideoPrep.plan("Episode 1.mkv", new VideoPrep.Probe("h264", "[0][0][0][0]", "ac3", 2400));
        assertThat(plan.outcome()).isEqualTo(VideoPrep.RUNNING);
        assertThat(plan.options()).containsSequence("-map", "0:V:0", "-c:v", "copy")
                .containsSequence("-map", "0:a:0", "-c:a", "aac", "-b:a", "192k", "-ac", "2");
        assertThat(plan.note()).isEqualTo("H.264 picture copied, AC3 sound converted to AAC.");
    }

    @Test
    void hevcIsTaggedSoIphonesPlayIt() {
        var plan = VideoPrep.plan("film.mkv", new VideoPrep.Probe("hevc", "[0][0][0][0]", "aac", 100));
        assertThat(plan.options()).containsSequence("-tag:v", "hvc1").containsSequence("-c:a", "copy");
        var mp4 = VideoPrep.plan("film.mp4", new VideoPrep.Probe("hevc", "hev1", "aac", 100));
        assertThat(mp4.outcome()).isEqualTo(VideoPrep.RUNNING);
    }

    @Test
    void browserReadyOriginalsAreNotCopied() {
        assertThat(VideoPrep.plan("clip.mp4", new VideoPrep.Probe("h264", "avc1", "aac", 10)).outcome())
                .isEqualTo(VideoPrep.READY);
        assertThat(VideoPrep.plan("clip.mp4", new VideoPrep.Probe("hevc", "hvc1", null, 10)).outcome())
                .isEqualTo(VideoPrep.READY);
        assertThat(VideoPrep.plan("clip.webm", new VideoPrep.Probe("vp9", null, "opus", 10)).outcome())
                .isEqualTo(VideoPrep.READY);
    }

    @Test
    void mp4WithDtsSoundStillGetsACopy() {
        assertThat(VideoPrep.plan("clip.mp4", new VideoPrep.Probe("h264", "avc1", "dts", 10)).outcome())
                .isEqualTo(VideoPrep.RUNNING);
    }

    @Test
    void pictureFormatsBrowsersCantPlayAreNotConverted() {
        var plan = VideoPrep.plan("old.mkv", new VideoPrep.Probe("mpeg4", "XVID", "mp3", 10));
        assertThat(plan.outcome()).isEqualTo(VideoPrep.UNSUPPORTED);
        assertThat(plan.note()).startsWith("MPEG4 video can't play");
        assertThat(VideoPrep.plan("x.mkv", new VideoPrep.Probe(null, null, "aac", 10)).outcome())
                .isEqualTo(VideoPrep.UNSUPPORTED);
    }

    @Test
    void videoWithoutSoundDropsAudio() {
        assertThat(VideoPrep.plan("x.mkv", new VideoPrep.Probe("vp9", null, null, 10)).options()).contains("-an");
    }

    @Test
    void readsFfprobeOutputSkippingCoverArt() throws Exception {
        String json = """
                {"streams":[
                  {"index":0,"codec_name":"mjpeg","codec_type":"video","codec_tag_string":"[0][0][0][0]","disposition":{"attached_pic":1}},
                  {"index":1,"codec_name":"hevc","codec_type":"video","codec_tag_string":"[0][0][0][0]","disposition":{"attached_pic":0}},
                  {"index":2,"codec_name":"eac3","codec_type":"audio","disposition":{"attached_pic":0}},
                  {"index":3,"codec_name":"dts","codec_type":"audio","disposition":{"attached_pic":0}}],
                 "format":{"duration":"2712.480000"}}
                """;
        var p = prep.parseProbe(json);
        assertThat(p.video()).isEqualTo("hevc");
        assertThat(p.audio()).isEqualTo("eac3");
        assertThat(p.durationSeconds()).isEqualTo(2712.48);
    }

    @Test
    void progressFromFfmpeg() {
        assertThat(VideoPrep.percent("out_time_us=30000000", 120)).isEqualTo(25);
        assertThat(VideoPrep.percent("out_time_ms=500000000", 120)).isEqualTo(99);
        assertThat(VideoPrep.percent("frame=20", 120)).isNull();
        assertThat(VideoPrep.percent("out_time_us=N/A", 120)).isNull();
        assertThat(VideoPrep.percent("out_time_us=100", 0)).isNull();
    }
}
