// Opens hevc_mediacodec the way mpv does for an HEVC MPEG-TS stream whose VPS/SPS/PPS are only
// in-band: no extradata. Stock FFmpeg since 6ba0b59d8b aborts in bytestream2_init()
// ("Assertion buf && buf_size >= 0 failed at libavcodec/bytestream.h:141"); the patched build
// returns from avcodec_open2() (success, or an ordinary error the player can fall back from).
#include <stdio.h>
#include <libavcodec/avcodec.h>
#include <libavutil/opt.h>

int main(void) {
    const AVCodec *codec = avcodec_find_decoder_by_name("hevc_mediacodec");
    if (!codec) { fprintf(stderr, "FAIL: hevc_mediacodec not in this libavcodec\n"); return 2; }
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    ctx->extradata = NULL;
    ctx->extradata_size = 0;
    AVDictionary *opts = NULL;
    av_dict_set(&opts, "ndk_codec", "1", 0);   // no JavaVM in a plain executable
    int ret = avcodec_open2(ctx, codec, &opts);
    printf("PASS: avcodec_open2 returned %d without aborting\n", ret);
    av_dict_free(&opts);
    avcodec_free_context(&ctx);
    return 0;
}
