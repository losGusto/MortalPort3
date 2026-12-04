// Ultimate Mortal Kombat 3 (SNES) - frontend para PC (Windows)
// SDL2 + núcleo libretro snes9x (snes9x_libretro.dll ao lado do .exe)
#define NOMINMAX
#include <SDL.h>
#include <windows.h>
#include <commdlg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <algorithm>
#include <string>
#include <vector>

// ---- subconjunto do libretro.h ----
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

// bits do joypad libretro
enum {
    B_B = 0, B_Y = 1, B_SELECT = 2, B_START = 3, B_UP = 4, B_DOWN = 5,
    B_LEFT = 6, B_RIGHT = 7, B_A = 8, B_X = 9, B_L = 10, B_R = 11
};
#define BIT(n) (1u << (n))

// ---- estado ----
static HMODULE g_lib = nullptr;
static bool g_loaded = false;
static std::string g_dir;
static std::vector<uint8_t> g_rom;
static std::string g_rompath;
static retro_system_av_info g_av = {};
static unsigned g_pixfmt = 0;  // 0 = 0RGB1555, 1 = XRGB8888, 2 = RGB565

static SDL_Window* g_win = nullptr;
static SDL_Renderer* g_ren = nullptr;
static SDL_Texture* g_tex = nullptr;
static int g_tw = 0, g_th = 0;
static unsigned g_texfmt = 99;
static bool g_draw = true;

static SDL_AudioDeviceID g_dev = 0;
static std::vector<int16_t> g_audio;
static uint32_t g_input[2] = {0, 0};

static SDL_GameController* g_pads[2] = {nullptr, nullptr};

static void fail(const std::string& m) {
    SDL_ShowSimpleMessageBox(SDL_MESSAGEBOX_ERROR, "Ultimate MK3", m.c_str(), g_win);
}

template <typename T>
static bool sym(T& f, const char* name) {
    f = (T)GetProcAddress(g_lib, name);
    return f != nullptr;
}

// ---- callbacks libretro ----
static bool env_cb(unsigned cmd, void* data) {
    switch (cmd) {
        case 3: *(bool*)data = true; return true;                         // GET_CAN_DUPE
        case 8: return true;                                              // SET_PERFORMANCE_LEVEL
        case 9: *(const char**)data = g_dir.c_str(); return true;         // GET_SYSTEM_DIRECTORY
        case 31: *(const char**)data = g_dir.c_str(); return true;        // GET_SAVE_DIRECTORY
        case 10: g_pixfmt = *(unsigned*)data; return g_pixfmt <= 2;       // SET_PIXEL_FORMAT
        case 11: return true;                                             // SET_INPUT_DESCRIPTORS
        case 17: *(bool*)data = false; return true;                       // GET_VARIABLE_UPDATE
        case 32: return true;                                             // SET_SYSTEM_AV_INFO
        case 37: return true;                                             // SET_GEOMETRY
        default: return false;
    }
}

static void video_cb(const void* data, unsigned w, unsigned h, size_t pitch) {
    if (!data || !g_ren || !g_draw || w == 0 || h == 0) return;
    if (!g_tex || (int)w != g_tw || (int)h != g_th || g_texfmt != g_pixfmt) {
        if (g_tex) SDL_DestroyTexture(g_tex);
        Uint32 f = (g_pixfmt == 1) ? SDL_PIXELFORMAT_ARGB8888
                 : (g_pixfmt == 2) ? SDL_PIXELFORMAT_RGB565
                                   : SDL_PIXELFORMAT_RGB555;
        g_tex = SDL_CreateTexture(g_ren, f, SDL_TEXTUREACCESS_STREAMING, (int)w, (int)h);
        g_tw = (int)w;
        g_th = (int)h;
        g_texfmt = g_pixfmt;
    }
    if (g_tex) SDL_UpdateTexture(g_tex, nullptr, data, (int)pitch);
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

// ---- utilidades ----
static std::string exeDir() {
    char buf[MAX_PATH];
    DWORD n = GetModuleFileNameA(nullptr, buf, MAX_PATH);
    std::string p(buf, n);
    size_t k = p.find_last_of("\\/");
    return k == std::string::npos ? std::string(".") : p.substr(0, k);
}

static bool fileExists(const std::string& p) {
    FILE* f = fopen(p.c_str(), "rb");
    if (!f) return false;
    fclose(f);
    return true;
}

static std::string readSavedRom() {
    FILE* f = fopen((g_dir + "\\umk3-rom.txt").c_str(), "rb");
    if (!f) return "";
    char buf[1024] = {0};
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    std::string s(buf, n);
    while (!s.empty() && (s.back() == '\r' || s.back() == '\n' || s.back() == ' ')) s.pop_back();
    return s;
}

static void saveRomPath(const std::string& p) {
    FILE* f = fopen((g_dir + "\\umk3-rom.txt").c_str(), "wb");
    if (!f) return;
    fwrite(p.data(), 1, p.size(), f);
    fclose(f);
}

static std::string pickRom() {
    char file[MAX_PATH] = {0};
    OPENFILENAMEA o;
    ZeroMemory(&o, sizeof(o));
    o.lStructSize = sizeof(o);
    o.lpstrFilter = "ROM de SNES (*.sfc;*.smc)\0*.sfc;*.smc\0Todos os arquivos\0*.*\0";
    o.lpstrFile = file;
    o.nMaxFile = MAX_PATH;
    o.lpstrTitle = "Escolha a ROM do Ultimate Mortal Kombat 3 (.sfc)";
    o.Flags = OFN_PATHMUSTEXIST | OFN_FILEMUSTEXIST;
    if (GetOpenFileNameA(&o)) return std::string(file);
    return "";
}

static bool loadCore() {
    std::string path = g_dir + "\\snes9x_libretro.dll";
    g_lib = LoadLibraryA(path.c_str());
    if (!g_lib) {
        fail("Nao consegui abrir snes9x_libretro.dll.\nEle precisa estar na mesma pasta do UMK3.exe.");
        return false;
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
        fail("O nucleo snes9x_libretro.dll nao tem as funcoes esperadas.");
        return false;
    }
    r_set_environment(env_cb);
    r_init();
    r_set_video_refresh(video_cb);
    r_set_audio_sample(audio_one_cb);
    r_set_audio_sample_batch(audio_batch_cb);
    r_set_input_poll(input_poll_cb);
    r_set_input_state(input_state_cb);
    return true;
}

static bool loadRom(const std::string& path) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size <= 0) { fclose(f); return false; }
    std::vector<uint8_t> data((size_t)size);
    size_t got = fread(data.data(), 1, (size_t)size, f);
    fclose(f);
    if (got != (size_t)size) return false;

    if (g_loaded) {
        r_unload_game();
        g_loaded = false;
    }
    g_rom.swap(data);
    g_rompath = path;
    retro_game_info gi = {g_rompath.c_str(), g_rom.data(), g_rom.size(), nullptr};
    if (!r_load_game(&gi)) return false;
    r_get_system_av_info(&g_av);
    g_loaded = true;
    return true;
}

static bool openAudio() {
    SDL_AudioSpec want, have;
    SDL_zero(want);
    want.freq = (int)(g_av.timing.sample_rate > 8000 ? g_av.timing.sample_rate : 32040);
    want.format = AUDIO_S16SYS;
    want.channels = 2;
    want.samples = 1024;
    want.callback = nullptr;
    g_dev = SDL_OpenAudioDevice(nullptr, 0, &want, &have, 0);
    if (!g_dev) return false;
    SDL_PauseAudioDevice(g_dev, 0);
    return true;
}

// ---- entrada ----
static uint32_t kbPlayer1(const Uint8* k) {
    uint32_t m = 0;
    if (k[SDL_SCANCODE_UP]) m |= BIT(B_UP);
    if (k[SDL_SCANCODE_DOWN]) m |= BIT(B_DOWN);
    if (k[SDL_SCANCODE_LEFT]) m |= BIT(B_LEFT);
    if (k[SDL_SCANCODE_RIGHT]) m |= BIT(B_RIGHT);
    if (k[SDL_SCANCODE_Z]) m |= BIT(B_B);
    if (k[SDL_SCANCODE_X]) m |= BIT(B_A);
    if (k[SDL_SCANCODE_A]) m |= BIT(B_Y);
    if (k[SDL_SCANCODE_S]) m |= BIT(B_X);
    if (k[SDL_SCANCODE_Q]) m |= BIT(B_L);
    if (k[SDL_SCANCODE_W]) m |= BIT(B_R);
    if (k[SDL_SCANCODE_RETURN]) m |= BIT(B_START);
    if (k[SDL_SCANCODE_RSHIFT] || k[SDL_SCANCODE_BACKSPACE]) m |= BIT(B_SELECT);
    return m;
}

static uint32_t kbPlayer2(const Uint8* k) {
    uint32_t m = 0;
    if (k[SDL_SCANCODE_I]) m |= BIT(B_UP);
    if (k[SDL_SCANCODE_K]) m |= BIT(B_DOWN);
    if (k[SDL_SCANCODE_J]) m |= BIT(B_LEFT);
    if (k[SDL_SCANCODE_L]) m |= BIT(B_RIGHT);
    if (k[SDL_SCANCODE_N]) m |= BIT(B_B);
    if (k[SDL_SCANCODE_M]) m |= BIT(B_A);
    if (k[SDL_SCANCODE_H]) m |= BIT(B_Y);
    if (k[SDL_SCANCODE_U]) m |= BIT(B_X);
    if (k[SDL_SCANCODE_Y]) m |= BIT(B_L);
    if (k[SDL_SCANCODE_O]) m |= BIT(B_R);
    if (k[SDL_SCANCODE_SPACE]) m |= BIT(B_START);
    if (k[SDL_SCANCODE_LSHIFT]) m |= BIT(B_SELECT);
    return m;
}

static uint32_t padBits(SDL_GameController* c) {
    if (!c) return 0;
    uint32_t m = 0;
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_DPAD_UP)) m |= BIT(B_UP);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_DPAD_DOWN)) m |= BIT(B_DOWN);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_DPAD_LEFT)) m |= BIT(B_LEFT);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_DPAD_RIGHT)) m |= BIT(B_RIGHT);
    // posições físicas: botão de baixo = B, direita = A, esquerda = Y, cima = X
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_A)) m |= BIT(B_B);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_B)) m |= BIT(B_A);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_X)) m |= BIT(B_Y);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_Y)) m |= BIT(B_X);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_LEFTSHOULDER)) m |= BIT(B_L);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_RIGHTSHOULDER)) m |= BIT(B_R);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_BACK)) m |= BIT(B_SELECT);
    if (SDL_GameControllerGetButton(c, SDL_CONTROLLER_BUTTON_START)) m |= BIT(B_START);
    int lx = SDL_GameControllerGetAxis(c, SDL_CONTROLLER_AXIS_LEFTX);
    int ly = SDL_GameControllerGetAxis(c, SDL_CONTROLLER_AXIS_LEFTY);
    if (lx < -12000) m |= BIT(B_LEFT);
    if (lx > 12000) m |= BIT(B_RIGHT);
    if (ly < -12000) m |= BIT(B_UP);
    if (ly > 12000) m |= BIT(B_DOWN);
    if (SDL_GameControllerGetAxis(c, SDL_CONTROLLER_AXIS_TRIGGERLEFT) > 12000) m |= BIT(B_L);
    if (SDL_GameControllerGetAxis(c, SDL_CONTROLLER_AXIS_TRIGGERRIGHT) > 12000) m |= BIT(B_R);
    return m;
}

static void padAdded(int deviceIndex) {
    if (!SDL_IsGameController(deviceIndex)) return;
    SDL_GameController* c = SDL_GameControllerOpen(deviceIndex);
    if (!c) return;
    for (int i = 0; i < 2; i++) {
        if (!g_pads[i]) { g_pads[i] = c; return; }
    }
    SDL_GameControllerClose(c);
}

static void padRemoved(SDL_JoystickID id) {
    for (int i = 0; i < 2; i++) {
        if (g_pads[i] && SDL_JoystickInstanceID(SDL_GameControllerGetJoystick(g_pads[i])) == id) {
            SDL_GameControllerClose(g_pads[i]);
            g_pads[i] = nullptr;
        }
    }
}

// ---- tela ----
static void present() {
    int ow = 0, oh = 0;
    SDL_GetRendererOutputSize(g_ren, &ow, &oh);
    SDL_SetRenderDrawColor(g_ren, 0, 0, 0, 255);
    SDL_RenderClear(g_ren);
    if (g_tex && ow > 0 && oh > 0) {
        int dw = ow, dh = oh;
        if (dw * 3 > dh * 4) dw = dh * 4 / 3; else dh = dw * 3 / 4;
        SDL_Rect r = {(ow - dw) / 2, (oh - dh) / 2, dw, dh};
        SDL_RenderCopy(g_ren, g_tex, nullptr, &r);
    }
    SDL_RenderPresent(g_ren);
}

static void toggleFullscreen() {
    Uint32 fl = SDL_GetWindowFlags(g_win);
    SDL_SetWindowFullscreen(g_win, (fl & SDL_WINDOW_FULLSCREEN_DESKTOP) ? 0 : SDL_WINDOW_FULLSCREEN_DESKTOP);
}

int main(int argc, char** argv) {
    g_dir = exeDir();
    SDL_SetHint(SDL_HINT_RENDER_SCALE_QUALITY, "linear");
    if (SDL_Init(SDL_INIT_VIDEO | SDL_INIT_AUDIO | SDL_INIT_GAMECONTROLLER | SDL_INIT_EVENTS) != 0) {
        fail(std::string("Falha ao iniciar o SDL: ") + SDL_GetError());
        return 1;
    }

    // escolher a ROM: argumento > rom.sfc ao lado do exe > última usada > janela de arquivo
    std::string rom;
    if (argc > 1) rom = argv[1];
    if (rom.empty() && fileExists(g_dir + "\\rom.sfc")) rom = g_dir + "\\rom.sfc";
    if (rom.empty()) {
        std::string saved = readSavedRom();
        if (!saved.empty() && fileExists(saved)) rom = saved;
    }
    if (rom.empty()) rom = pickRom();
    if (rom.empty()) return 0;

    g_win = SDL_CreateWindow("Ultimate Mortal Kombat 3 - SNES", SDL_WINDOWPOS_CENTERED, SDL_WINDOWPOS_CENTERED,
                             960, 720, SDL_WINDOW_RESIZABLE);
    if (!g_win) { fail(std::string("Falha ao criar a janela: ") + SDL_GetError()); return 1; }
    g_ren = SDL_CreateRenderer(g_win, -1, SDL_RENDERER_ACCELERATED);
    if (!g_ren) g_ren = SDL_CreateRenderer(g_win, -1, SDL_RENDERER_SOFTWARE);
    if (!g_ren) { fail(std::string("Falha ao criar o renderizador: ") + SDL_GetError()); return 1; }

    if (!loadCore()) return 1;
    if (!loadRom(rom)) {
        fail("Nao consegui abrir essa ROM:\n" + rom);
        return 1;
    }
    saveRomPath(rom);
    bool hasAudio = openAudio();

    double fps = g_av.timing.fps > 10.0 ? g_av.timing.fps : 60.0;
    double sr = g_av.timing.sample_rate > 8000 ? g_av.timing.sample_rate : 32040.0;
    Uint32 targetBytes = (Uint32)((sr / fps) * 4.0) * 3;
    Uint64 freq = SDL_GetPerformanceFrequency();
    Uint64 next = SDL_GetPerformanceCounter();
    bool wasFast = false;
    bool quit = false;

    while (!quit) {
        SDL_Event e;
        while (SDL_PollEvent(&e)) {
            switch (e.type) {
                case SDL_QUIT: quit = true; break;
                case SDL_CONTROLLERDEVICEADDED: padAdded(e.cdevice.which); break;
                case SDL_CONTROLLERDEVICEREMOVED: padRemoved(e.cdevice.which); break;
                case SDL_DROPFILE: {
                    std::string dropped = e.drop.file;
                    SDL_free(e.drop.file);
                    if (loadRom(dropped)) saveRomPath(dropped);
                    break;
                }
                case SDL_KEYDOWN:
                    if (e.key.repeat) break;
                    if (e.key.keysym.sym == SDLK_F11 ||
                        (e.key.keysym.sym == SDLK_RETURN && (e.key.keysym.mod & KMOD_ALT))) {
                        toggleFullscreen();
                    } else if (e.key.keysym.sym == SDLK_ESCAPE) {
                        if (SDL_GetWindowFlags(g_win) & SDL_WINDOW_FULLSCREEN_DESKTOP) toggleFullscreen();
                        else quit = true;
                    } else if (e.key.keysym.sym == SDLK_F1) {
                        if (g_loaded) r_reset();
                    }
                    break;
                default: break;
            }
        }
        if (!g_loaded) { SDL_Delay(10); continue; }

        const Uint8* k = SDL_GetKeyboardState(nullptr);
        bool fast = k[SDL_SCANCODE_TAB] != 0;
        g_input[0] = kbPlayer1(k) | padBits(g_pads[0]);
        g_input[1] = kbPlayer2(k) | padBits(g_pads[1]);

        int frames = fast ? 4 : 1;
        for (int i = 0; i < frames; i++) {
            g_audio.clear();
            g_draw = (i == frames - 1);
            r_run();
        }
        if (!fast && hasAudio && !g_audio.empty()) {
            SDL_QueueAudio(g_dev, g_audio.data(), (Uint32)(g_audio.size() * sizeof(int16_t)));
        }
        present();

        if (fast != wasFast) {
            if (hasAudio) SDL_ClearQueuedAudio(g_dev);
            next = SDL_GetPerformanceCounter();
            wasFast = fast;
        }
        if (!fast && hasAudio) {
            // o áudio dita o ritmo: espera o buffer esvaziar
            while (SDL_GetQueuedAudioSize(g_dev) > targetBytes) SDL_Delay(1);
            next = SDL_GetPerformanceCounter();
        } else {
            next += (Uint64)((double)freq / fps);
            Uint64 now = SDL_GetPerformanceCounter();
            if (next > now) {
                Uint32 ms = (Uint32)((next - now) * 1000 / freq);
                if (ms > 0) SDL_Delay(ms);
            } else if (now - next > freq / 10) {
                next = now;
            }
        }
    }

    if (g_loaded) r_unload_game();
    if (g_lib) { r_deinit(); FreeLibrary(g_lib); }
    for (int i = 0; i < 2; i++) if (g_pads[i]) SDL_GameControllerClose(g_pads[i]);
    if (g_dev) SDL_CloseAudioDevice(g_dev);
    if (g_tex) SDL_DestroyTexture(g_tex);
    SDL_DestroyRenderer(g_ren);
    SDL_DestroyWindow(g_win);
    SDL_Quit();
    return 0;
}
