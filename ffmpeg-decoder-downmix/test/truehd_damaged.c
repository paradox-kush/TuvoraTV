/* TUVORA-ANDROID-TV-24: decodes a raw TrueHD file, damaged with a seeded byte flipper, through the static
 * libavcodec that goes into libffmpegJNI.so. usage: truehd_damaged <file.thd> <seeds>
 * Prints a hash of the undamaged decode, then survives <seeds> damaged decodes (or dies with SIGSEGV). */
#include <libavcodec/avcodec.h>
#include <libavutil/log.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* qemu-user on an arm64 kernel refuses personality(PER_LINUX32), which static bionic insists on at start-up. */
int personality(unsigned int persona) { (void)persona; return 0; }

static uint32_t rnd(uint32_t *s) { *s ^= *s << 13; *s ^= *s >> 17; *s ^= *s << 5; return *s; }

static uint64_t decode(const uint8_t *in, int size, uint32_t seed, long *samples) {
    uint8_t *data = calloc(1, size + AV_INPUT_BUFFER_PADDING_SIZE);
    memcpy(data, in, size);
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_TRUEHD);
    AVCodecContext *c = avcodec_alloc_context3(codec);
    AVPacket *pkt = av_packet_alloc();
    AVFrame *f = av_frame_alloc();
    uint64_t h = 1469598103934665603ULL;
    if (!codec || avcodec_open2(c, codec, NULL) < 0) { puts("setup failed"); exit(2); }
    uint8_t *at = data; int left = size;
    while (left > 4) {
        /* An access unit starts with its own length, in 16-bit words. */
        int n = ((at[0] << 8 | at[1]) & 0xfff) * 2;
        if (n < 4 || n > left) break;
        const uint8_t *out = at;
        at += n; left -= n;
        if (av_new_packet(pkt, n) < 0) exit(2);
        memcpy(pkt->data, out, n);
        /* Damage the payload, not the sync words, so the packet still reaches the block decoder. */
        if (seed && n > 40 && rnd(&seed) % 4 == 0) pkt->data[32 + rnd(&seed) % (n - 32)] ^= 1 << (rnd(&seed) % 8);
        if (avcodec_send_packet(c, pkt) >= 0)
            while (avcodec_receive_frame(c, f) >= 0) {
                int bytes = f->nb_samples * f->ch_layout.nb_channels * av_get_bytes_per_sample(f->format);
                for (int i = 0; i < bytes; i++) h = (h ^ f->data[0][i]) * 1099511628211ULL;
                *samples += f->nb_samples;
            }
        av_packet_unref(pkt);
    }
    av_frame_free(&f); av_packet_free(&pkt); avcodec_free_context(&c); free(data);
    return h;
}

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    FILE *fp = fopen(argv[1], "rb"); if (!fp) return 2;
    fseek(fp, 0, SEEK_END); int size = ftell(fp); rewind(fp);
    uint8_t *in = malloc(size); if (fread(in, 1, size, fp) != (size_t)size) return 2;
    av_log_set_level(AV_LOG_QUIET);
    long samples = 0;
    uint64_t h = decode(in, size, 0, &samples);
    if (!samples) { puts("decoded nothing"); return 2; }
    printf("undamaged: %ld samples, hash %016llx\n", samples, (unsigned long long)h);
    for (uint32_t seed = 1; seed <= (uint32_t)atoi(argv[2]); seed++) {
        printf("seed %u\n", seed); fflush(stdout);
        samples = 0; decode(in, size, seed, &samples);
    }
    puts("survived");
    return 0;
}
