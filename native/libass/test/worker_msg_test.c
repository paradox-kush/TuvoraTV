// Regression test for TUVORA-ANDROID-TV-Z: SIGABRT in ass_msg_buffer_begin.
// Worker lanes buffer log lines during an events job; if the owner then renders a
// "dominant" heavy-blur event that slices its blur across the same workers before
// draining, a worker starts the blur job with a non-empty buffer and asserts.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <ass/ass.h>

static int verbose;
static void msg_cb(int level, const char *fmt, va_list va, void *data) {
    (void) data;
    if (!verbose || level > 4) return;
    vfprintf(stderr, fmt, va); fputc('\n', stderr);
}

int main(void) {
    verbose = getenv("TEST_VERBOSE") != NULL;
    setenv("LIBASS_RENDER_THREADS", "4", 1);
    int heavy_fs = getenv("HEAVY_FS") ? atoi(getenv("HEAVY_FS")) : 1400;
    int heavy_blur = getenv("HEAVY_BLUR") ? atoi(getenv("HEAVY_BLUR")) : 100;
    int side_blur = getenv("SIDE_BLUR") ? atoi(getenv("SIDE_BLUR")) : 40;
    ASS_Library *lib = ass_library_init();
    ass_set_message_cb(lib, msg_cb, NULL);
    ASS_Renderer *r = ass_renderer_init(lib);
    ass_set_frame_size(r, 3840, 2160);
    ass_set_storage_size(r, 3840, 2160);
    // ASS_DEFAULT_FONT=<file>: no system font provider (Android has no fontconfig setup).
    const char *font_file = getenv("ASS_DEFAULT_FONT");
    if (font_file)
        ass_set_fonts(r, font_file, "sans-serif", ASS_FONTPROVIDER_NONE, NULL, 0);
    else
        ass_set_fonts(r, NULL, "sans-serif", ASS_FONTPROVIDER_AUTODETECT, NULL, 1);

    static char script[1 << 16];
    int n = snprintf(script, sizeof(script),
        "[Script Info]\nScriptType: v4.00+\nPlayResX: 1920\nPlayResY: 1080\n\n"
        "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
        "Style: Default,sans-serif,60,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1\n\n"
        "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
        // One heavy, animated, huge blur: re-rendered every frame (no cache hits).
        "Dialogue: 0,0:00:00.00,0:01:00.00,Default,,0,0,0,,{\\an5\\fs%d\\bord%d\\blur%d\\t(0,60000,\\frz360)}HEAVY HEAVY\\NBLUR BLUR\n", heavy_fs, heavy_fs/10, heavy_blur);
    // Medium side events with line breaks: each worker render logs (DBG2 "line break at").
    for (int i = 0; i < 12; i++)
        n += snprintf(script + n, sizeof(script) - n,
            "Dialogue: 0,0:00:00.00,0:01:00.00,Default,,0,0,0,,{\\an7\\pos(%d,%d)\\blur%d\\t(0,60000,\\frz30)}side %d line one\\Nline two\\Nline three\n",
            20 + (i % 4) * 470, 20 + (i / 4) * 340, side_blur, i);
    ASS_Track *t = ass_read_memory(lib, script, n, NULL);
    if (!t) { fprintf(stderr, "parse failed\n"); return 2; }

    int frames = 0;
    for (long long ms = 0; ms < 6000; ms += 40, frames++) {
        int change;
        struct timespec a, b; clock_gettime(CLOCK_MONOTONIC, &a);
        ass_render_frame(r, t, ms, &change);
        clock_gettime(CLOCK_MONOTONIC, &b);
        if (verbose && frames < 8) fprintf(stderr, "frame %d: %.2f ms\n", frames, (b.tv_sec-a.tv_sec)*1e3+(b.tv_nsec-a.tv_nsec)/1e6);
    }
    printf("rendered %d frames without abort\n", frames);
    ass_free_track(t);
    ass_renderer_done(r);
    ass_library_done(lib);
    return 0;
}
