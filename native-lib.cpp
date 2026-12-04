// Frontend libretro mínimo: carrega o núcleo snes9x via dlopen e expõe tudo ao Kotlin via JNI.
#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <algorithm>
#include <mutex>
#include <string>
#include <vector>

#define TAG "UMK3"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// ---- subconjunto do libretro.h ----
struct retro_system_info {
    const char* library_name;
    const char* library_version;
    const char* valid_extensions;
    bool need_fullpath;
    bool block_extract;
};
struct retro_game_geometry {
    unsigned base_width, base_height, max_width, max_height;
    float aspect_ratio;
};
struct retro_system_timing { double fps; double sample_rate; };
struct retro_system_av_info { retro_game_geometry geometry; retro_system_timing timing; };
struct retro_game_info { const char* path; const void* data; size_t size; const char* meta; };

typedef bool (*env_t)(unsigned, void*);
typedef void (*video_t)(const void*, unsigned, unsigned, size_t);
typedef void (*audio_t)(int16_t, int16_t);
typedef size_t (*audiob_t)(const int16_t*, size_t);
typedef void (*poll_t)(void);
typedef int16_t (*state_t)(unsigned, unsigned, unsigned, unsigned);

#define ENV_GET_CAN_DUPE 3
#define ENV_SET_PERFORMANCE_LEVEL 8
#define ENV_GET_SYSTEM_DIRECTORY 9
#define ENV_SET_PIXEL_FORMAT 10
#define ENV_SET_INPUT_DESCRIPTORS 11
#define ENV_GET_VARIABLE_UPDATE 17
#define ENV_GET_SAVE_DIRECTORY 31
#define ENV_SET_SYSTEM_AV_INFO 32
#define ENV_SET_GEOMETRY 37

// ---- estado global ----
static void* g_lib = nullptr;
static bool g_loaded = false;
static std::string g_sysdir, g_savedir, g_rompath;
static std::vector<uint8_t> g_rom;
static retro_system_av_info g_av = {};
static unsigned g_pixfmt = 0;  // 0 = 0RGB1555, 1 = XRGB8888, 2 = RGB565

static ANativeWindow* g_window = nullptr;   // usado só pela thread de emulação
static ANativeWindow* g_pending = nullptr;  // entregue pela thread de UI (nunca bloqueia)
static bool g_has_pending = false;
static std::mutex g_pmtx;
static int g_w = 0, g_h = 0;

static void apply_pending() {
    std::lock_guard<std::mutex> lk(g_pmtx);
    if (!g_has_pending) return;
    if (g_window) ANativeWindow_release(g_window);
    g_window = g_pending;
    g_pending = nullptr;
    g_has_pending = false;
    g_w = g_h = 0;
}
static bool g_render = true;
static std::vector<int16_t> g_audio;
static volatile uint32_t g_input[2] = {0, 0};

static void (*r_set_environment)(env_t);
static void (*r_set_video_refresh)(video_t);
static void (*r_set_audio_sample)(audio_t);
static void (*r_set_audio_sample_batch)(audiob_t);
static void (*r_set_input_poll)(poll_t);
static void (*r_set_input_state)(state_t);
static void (*r_init)(void);
static void (*r_deinit)(void);
static void (*r_get_system_av_info)(retro_system_av_info*);
static void (*r_reset)(void);
static void (*r_run)(void);
static bool (*r_load_game)(const retro_game_info*);
static void (*r_unload_game)(void);

template <typename T>
static bool sym(T& f, const char* name) {
    f = (T)dlsym(g_lib, name);
    return f != nullptr;
}

// ---- callbacks ----
static bool env_cb(unsigned cmd, void* data) {
    switch (cmd) {
        case ENV_GET_CAN_DUPE: *(bool*)data = true; return true;
        case ENV_SET_PERFORMANCE_LEVEL: return true;
        case ENV_GET_SYSTEM_DIRECTORY: *(const char**)data = g_sysdir.c_str(); return true;
        case ENV_GET_SAVE_DIRECTORY: *(const char**)data = g_savedir.c_str(); return true;
        case ENV_SET_PIXEL_FORMAT:
            g_pixfmt = *(unsigned*)data;
            return g_pixfmt <= 2;
        case ENV_SET_INPUT_DESCRIPTORS: return true;
        case ENV_GET_VARIABLE_UPDATE: *(bool*)data = false; return true;
        case ENV_SET_SYSTEM_AV_INFO: return true;
        case ENV_SET_GEOMETRY: return true;
        default: return false;
    }
}

static inline uint32_t pack(uint32_t r, uint32_t g, uint32_t b) {
    return 0xFF000000u | (b << 16) | (g << 8) | r;  // RGBA_8888 little-endian
}

static void video_cb(const void* data, unsigned w, unsigned h, size_t pitch) {
    apply_pending();
    if (!data || !g_render || w == 0 || h == 0) return;
    if (!g_window) return;
    if ((int)w != g_w || (int)h != g_h) {
        g_w = (int)w;
        g_h = (int)h;
        ANativeWindow_setBuffersGeometry(g_window, w, h, WINDOW_FORMAT_RGBA_8888);
    }
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(g_window, &buf, nullptr) < 0) return;
    uint32_t* dst = (uint32_t*)buf.bits;
    unsigned rows = std::min<unsigned>(h, (unsigned)buf.height);
    unsigned cols = std::min<unsigned>(w, (unsigned)buf.width);
    for (unsigned y = 0; y < rows; y++) {
        const uint8_t* srow = (const uint8_t*)data + y * pitch;
        uint32_t* drow = dst + y * buf.stride;
        if (g_pixfmt == 1) {
            const uint32_t* s = (const uint32_t*)srow;
            for (unsigned x = 0; x < cols; x++) {
                uint32_t p = s[x];
                drow[x] = pack((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF);
            }
        } else if (g_pixfmt == 2) {
            const uint16_t* s = (const uint16_t*)srow;
            for (unsigned x = 0; x < cols; x++) {
                uint32_t p = s[x];
                uint32_t r = (p >> 11) & 31, g = (p >> 5) & 63, b = p & 31;
                drow[x] = pack((r << 3) | (r >> 2), (g << 2) | (g >> 4), (b << 3) | (b >> 2));
            }
        } else {
            const uint16_t* s = (const uint16_t*)srow;
            for (unsigned x = 0; x < cols; x++) {
                uint32_t p = s[x];
                uint32_t r = (p >> 10) & 31, g = (p >> 5) & 31, b = p & 31;
                drow[x] = pack((r << 3) | (r >> 2), (g << 3) | (g >> 2), (b << 3) | (b >> 2));
            }
        }
    }
    ANativeWindow_unlockAndPost(g_window);
}

static size_t audio_batch_cb(const int16_t* d, size_t frames) {
    g_audio.insert(g_audio.end(), d, d + frames * 2);
    return frames;
}
static void audio_one_cb(int16_t l, int16_t r) {
    g_audio.push_back(l);
    g_audio.push_back(r);
}
static void input_poll_cb() {}
static int16_t input_state_cb(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port > 1 || device != 1 || index != 0) return 0;
    uint32_t m = g_input[port];
    if (id == 256) return (int16_t)(m & 0xFFFF);
    if (id > 15) return 0;
    return (int16_t)((m >> id) & 1);
}

static void do_unload() {
    if (g_loaded) {
        r_unload_game();
        g_loaded = false;
    }
    if (g_lib) {
        r_deinit();
        dlclose(g_lib);
        g_lib = nullptr;
    }
    g_rom.clear();
    g_rom.shrink_to_fit();
}

// ---- JNI ----
extern "C" {

JNIEXPORT jstring JNICALL Java_com_gustavo_umk3_Native_loadCore(JNIEnv* env, jobject, jstring jpath, jstring jsys, jstring jsave) {
    if (g_lib) do_unload();  // garante recarga limpa se a tela foi recriada
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    const char* sys = env->GetStringUTFChars(jsys, nullptr);
    const char* save = env->GetStringUTFChars(jsave, nullptr);
    g_sysdir = sys;
    g_savedir = save;
    std::string p = path;
    env->ReleaseStringUTFChars(jpath, path);
    env->ReleaseStringUTFChars(jsys, sys);
    env->ReleaseStringUTFChars(jsave, save);

    g_lib = dlopen(p.c_str(), RTLD_NOW);
    if (!g_lib) g_lib = dlopen("libsnes9x_libretro_android.so", RTLD_NOW);
    if (!g_lib) {
        const char* e = dlerror();
        return env->NewStringUTF(e ? e : "dlopen falhou");
    }
    bool ok = sym(r_set_environment, "retro_set_environment") &&
              sym(r_set_video_refresh, "retro_set_video_refresh") &&
              sym(r_set_audio_sample, "retro_set_audio_sample") &&
              sym(r_set_audio_sample_batch, "retro_set_audio_sample_batch") &&
              sym(r_set_input_poll, "retro_set_input_poll") &&
              sym(r_set_input_state, "retro_set_input_state") &&
              sym(r_init, "retro_init") && sym(r_deinit, "retro_deinit") &&
              sym(r_get_system_av_info, "retro_get_system_av_info") &&
              sym(r_reset, "retro_reset") && sym(r_run, "retro_run") &&
              sym(r_load_game, "retro_load_game") && sym(r_unload_game, "retro_unload_game");
    if (!ok) {
        dlclose(g_lib);
        g_lib = nullptr;
        return env->NewStringUTF("Núcleo sem as funções libretro esperadas");
    }
    r_set_environment(env_cb);
    r_init();
    r_set_video_refresh(video_cb);
    r_set_audio_sample(audio_one_cb);
    r_set_audio_sample_batch(audio_batch_cb);
    r_set_input_poll(input_poll_cb);
    r_set_input_state(input_state_cb);
    return env->NewStringUTF("");
}

JNIEXPORT jboolean JNICALL Java_com_gustavo_umk3_Native_loadGame(JNIEnv* env, jobject, jstring jrom) {
    if (!g_lib) return JNI_FALSE;
    const char* path = env->GetStringUTFChars(jrom, nullptr);
    g_rompath = path;
    env->ReleaseStringUTFChars(jrom, path);

    FILE* f = fopen(g_rompath.c_str(), "rb");
    if (!f) return JNI_FALSE;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size <= 0) { fclose(f); return JNI_FALSE; }
    g_rom.resize((size_t)size);
    size_t got = fread(g_rom.data(), 1, (size_t)size, f);
    fclose(f);
    if (got != (size_t)size) return JNI_FALSE;

    retro_game_info gi = {g_rompath.c_str(), g_rom.data(), g_rom.size(), nullptr};
    if (!r_load_game(&gi)) return JNI_FALSE;
    r_get_system_av_info(&g_av);
    g_loaded = true;
    LOGI("ROM ok: fps=%.4f sr=%.1f", g_av.timing.fps, g_av.timing.sample_rate);
    return JNI_TRUE;
}

JNIEXPORT jdouble JNICALL Java_com_gustavo_umk3_Native_fps(JNIEnv*, jobject) { return g_av.timing.fps; }
JNIEXPORT jdouble JNICALL Java_com_gustavo_umk3_Native_sampleRate(JNIEnv*, jobject) { return g_av.timing.sample_rate; }

JNIEXPORT void JNICALL Java_com_gustavo_umk3_Native_setSurface(JNIEnv* env, jobject, jobject surface) {
    std::lock_guard<std::mutex> lk(g_pmtx);
    if (g_has_pending && g_pending) ANativeWindow_release(g_pending);
    g_pending = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    g_has_pending = true;
}

JNIEXPORT void JNICALL Java_com_gustavo_umk3_Native_setInput(JNIEnv*, jobject, jint port, jint mask) {
    if (port >= 0 && port < 2) g_input[port] = (uint32_t)mask;
}

JNIEXPORT jint JNICALL Java_com_gustavo_umk3_Native_run(JNIEnv* env, jobject, jint frames, jshortArray arr) {
    if (!g_loaded) return 0;
    apply_pending();
    for (int i = 0; i < frames; i++) {
        g_audio.clear();
        g_render = (i == frames - 1);
        r_run();
    }
    jsize cap = env->GetArrayLength(arr);
    jsize n = (jsize)std::min<size_t>(g_audio.size(), (size_t)cap);
    if (n > 0) env->SetShortArrayRegion(arr, 0, n, (const jshort*)g_audio.data());
    return n;
}

JNIEXPORT void JNICALL Java_com_gustavo_umk3_Native_reset(JNIEnv*, jobject) {
    if (g_loaded) r_reset();
}

JNIEXPORT void JNICALL Java_com_gustavo_umk3_Native_unload(JNIEnv*, jobject) {
    do_unload();
    apply_pending();
    if (g_window) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
}

}  // extern "C"
