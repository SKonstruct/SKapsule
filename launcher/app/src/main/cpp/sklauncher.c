// SK launcher native side.

#include <jni.h>
#include <dlfcn.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <GLES2/gl2.h>

#include "skgfx.h"

// Avoid pulling in jni.h for one define
#ifndef JNI_VERSION_1_8
#define JNI_VERSION_1_8 0x00010008
#endif

#define LOG_TAG "sklauncher"
// Warnings and errors are also kept in files/diag (see diag_write), because logcat rotates.
static void diag_logf(const char *level, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) do { __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__); \
                       diag_logf("W", __VA_ARGS__); } while (0)
#define LOGE(...) do { __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__); \
                       diag_logf("E", __VA_ARGS__); } while (0)

// --- shared state -------------------------------------------------------------

static struct {
    ANativeWindow *window;
    EGLDisplay display;
    EGLConfig  config;
    EGLContext context;
    EGLSurface surface;
    int width, height;
    bool gl4es_initialized;
    // Set when the window surface changes (first bring-up / Android resume) so SK's
    // render thread re-binds it on its next frame — only that thread can make the
    // EGL context current. Display+context outlive surface loss to keep GL resources.
    atomic_int surface_dirty;
} gfx = {
    .display = EGL_NO_DISPLAY,
    .context = EGL_NO_CONTEXT,
    .surface = EGL_NO_SURFACE,
};

// Serializes surface lifecycle (UI thread create/destroy) against the render
// thread's bind/swap, so a background teardown can't free a surface mid-eglSwapBuffers.
static pthread_mutex_t egl_lock = PTHREAD_MUTEX_INITIALIZER;

// Signaled (under egl_lock) by egl_bring_up when a window surface becomes
// available. Lets SK's render thread park in glfw_make_current_impl when it
// reaches GL bring-up while the app is backgrounded (no surface) — e.g. when a
// Steam login completes before the user tabs back — instead of starting up with
// no EGL context. See egl_bring_up() (producer) and glfw_make_current_impl (consumer).
static pthread_cond_t egl_surface_ready = PTHREAD_COND_INITIALIZER;

static struct {
    pthread_t thread;
    atomic_bool started;
    char jre_home[1024];
    char classpath[8192];
    char lib_path[2048];
    char app_files[1024];
    char cacio_dir[1024];
    char frenchpress_jar[1024];  // prepended to SK classpath (-Dfrenchpress.jar); empty = off
    char cred_file[1024];        // FRENCHPRESS_CRED_FILE (Steam refresh-token store)
    char web_user[256];         // SK_WEB_USER: saved web account, passed to the game as its login
    char web_pass[256];          // SK_WEB_PASS
    char bin_dir[1024];          // prepended to PATH so SK's Runtime.exec finds our xdg-open shim
    int initial_screen_width;
    int initial_screen_height;
    int max_heap_mb;             // -Xmx, from the launcher's RAM setting; 0 = JVM default
} jvm = { .started = ATOMIC_VAR_INIT(false) };

// --- input event ring buffer --------------------------------------------------
// Filled on the Android UI thread (NativeBridge JNI calls), drained on SK's
// main loop thread (GLFW.glfwPollEvents -> nativeDrainInput). Each event is a
// 4-int record [type, a, b, c]; the type codes mirror GLFW.java.
#define EV_CURSOR_POS   1
#define EV_MOUSE_BUTTON 2
#define EV_SCROLL       3
#define EV_KEY          4
#define EV_CHAR         5
#define EV_FRAMEBUFFER_SIZE 6   // a=width, b=height: what the game should believe its window is

#define INPUT_Q_CAP 2048   // power-of-two-ish; must exceed a frame's worth of events
static struct {
    pthread_mutex_t lock;
    int32_t buf[INPUT_Q_CAP][4];
    int head;   // next read
    int tail;   // next write
} input_q = { .lock = PTHREAD_MUTEX_INITIALIZER };

static void input_push(int32_t type, int32_t a, int32_t b, int32_t c) {
    pthread_mutex_lock(&input_q.lock);
    int next = (input_q.tail + 1) % INPUT_Q_CAP;
    if (next != input_q.head) {           // drop silently if full
        input_q.buf[input_q.tail][0] = type;
        input_q.buf[input_q.tail][1] = a;
        input_q.buf[input_q.tail][2] = b;
        input_q.buf[input_q.tail][3] = c;
        input_q.tail = next;
    }
    pthread_mutex_unlock(&input_q.lock);
}

// --- gamepad state (polled, not queued) ---------------------------------------
// SK reads this each frame via GLFW.glfwGetGamepadState. Android writes button/
// axis changes from its UI thread. Values are already normalized to the GLFW
// standard gamepad layout on the Android side (15 buttons, 6 axes; trigger axes
// rest=-1..pressed=+1), so this is a dumb mailbox.
#define GP_BUTTONS 15
#define GP_AXES    6
// Trigger axes rest at -1 (not 0) in the GLFW standard layout.
#define GP_AXIS_LTRIGGER 4
#define GP_AXIS_RTRIGGER 5
static struct {
    pthread_mutex_t lock;
    atomic_bool present;          // a physical controller is attached
    atomic_bool virtual_present;  // the on-screen touch controls are active
    int8_t buttons[GP_BUTTONS];
    float  axes[GP_AXES];
} gamepad = { .lock = PTHREAD_MUTEX_INITIALIZER };

// SK should see a gamepad whenever either a physical pad or the touch overlay is
// driving input — otherwise glfwGetGamepadState reports "no controller" and the
// touch controls' button/axis writes are silently dropped.
static inline bool gamepad_active(void) {
    return atomic_load(&gamepad.present) || atomic_load(&gamepad.virtual_present);
}

// Reset to the GLFW resting state: all buttons up, sticks centered, triggers at
// -1. Used on (dis)connect so a held input can't stick, and so a freshly enabled
// virtual pad doesn't report half-pressed triggers (memset 0 == half pressed).
static void gamepad_reset_state(void) {
    pthread_mutex_lock(&gamepad.lock);
    memset(gamepad.buttons, 0, sizeof gamepad.buttons);
    memset(gamepad.axes,    0, sizeof gamepad.axes);
    gamepad.axes[GP_AXIS_LTRIGGER] = -1.0f;
    gamepad.axes[GP_AXIS_RTRIGGER] = -1.0f;
    pthread_mutex_unlock(&gamepad.lock);
}

// --- EGL helpers --------------------------------------------------------------

static const char *egl_err_str(EGLint e) {
    switch (e) {
        case EGL_SUCCESS:             return "EGL_SUCCESS";
        case EGL_NOT_INITIALIZED:     return "EGL_NOT_INITIALIZED";
        case EGL_BAD_ACCESS:          return "EGL_BAD_ACCESS";
        case EGL_BAD_ALLOC:           return "EGL_BAD_ALLOC";
        case EGL_BAD_ATTRIBUTE:       return "EGL_BAD_ATTRIBUTE";
        case EGL_BAD_CONFIG:          return "EGL_BAD_CONFIG";
        case EGL_BAD_CONTEXT:         return "EGL_BAD_CONTEXT";
        case EGL_BAD_CURRENT_SURFACE: return "EGL_BAD_CURRENT_SURFACE";
        case EGL_BAD_DISPLAY:         return "EGL_BAD_DISPLAY";
        case EGL_BAD_MATCH:           return "EGL_BAD_MATCH";
        case EGL_BAD_NATIVE_PIXMAP:   return "EGL_BAD_NATIVE_PIXMAP";
        case EGL_BAD_NATIVE_WINDOW:   return "EGL_BAD_NATIVE_WINDOW";
        case EGL_BAD_PARAMETER:       return "EGL_BAD_PARAMETER";
        case EGL_BAD_SURFACE:         return "EGL_BAD_SURFACE";
        case EGL_CONTEXT_LOST:        return "EGL_CONTEXT_LOST";
        default:                      return "EGL_UNKNOWN";
    }
}

// Brings up the EGL surface for the current window. Display + context are created
// once and intentionally kept alive across surface loss (Android backgrounding) so
// SK's GL resources survive; only the window surface is (re)created here. Runs on
// the UI thread; SK's render thread binds the result via surface_dirty.
static bool egl_bring_up(void) {
    if (!gfx.window) { LOGE("egl_bring_up: no ANativeWindow"); return false; }

    pthread_mutex_lock(&egl_lock);
    bool ok = false;

    if (gfx.display == EGL_NO_DISPLAY) {
        gfx.display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (gfx.display == EGL_NO_DISPLAY) { LOGE("eglGetDisplay failed"); goto out; }

        EGLint major = 0, minor = 0;
        if (!eglInitialize(gfx.display, &major, &minor)) {
            LOGE("eglInitialize failed: %s", egl_err_str(eglGetError())); goto out;
        }
        LOGI("EGL %d.%d initialized (vendor=%s)",
             major, minor, eglQueryString(gfx.display, EGL_VENDOR));

        const EGLint attribs[] = {
            EGL_SURFACE_TYPE,    EGL_WINDOW_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE,        8,
            EGL_GREEN_SIZE,      8,
            EGL_BLUE_SIZE,       8,
            EGL_ALPHA_SIZE,      8,
            EGL_DEPTH_SIZE,      24,
            EGL_STENCIL_SIZE,    8,
            EGL_NONE
        };
        EGLint num_configs = 0;
        if (!eglChooseConfig(gfx.display, attribs, &gfx.config, 1, &num_configs) || num_configs < 1) {
            LOGE("eglChooseConfig failed: %s", egl_err_str(eglGetError())); goto out;
        }
    }

    if (gfx.context == EGL_NO_CONTEXT) {
        const EGLint ctx_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
        gfx.context = eglCreateContext(gfx.display, gfx.config, EGL_NO_CONTEXT, ctx_attribs);
        if (gfx.context == EGL_NO_CONTEXT) {
            LOGE("eglCreateContext failed: %s", egl_err_str(eglGetError())); goto out;
        }
    }

    if (gfx.surface == EGL_NO_SURFACE) {
        EGLint native_visual_id = 0;
        eglGetConfigAttrib(gfx.display, gfx.config, EGL_NATIVE_VISUAL_ID, &native_visual_id);
        // Size the buffer explicitly to the render size (== what SK is told via
        // glfw_get_surface_size) so the resolution slider's smaller buffer is honored
        // and the compositor upscales it to the view. Passing 0,0 would reset to the
        // window's default (full view size) and defeat the slider. Falls back to the
        // window default only if we somehow have no size yet.
        ANativeWindow_setBuffersGeometry(gfx.window, gfx.width > 0 ? gfx.width : 0,
                                         gfx.height > 0 ? gfx.height : 0, native_visual_id);

        gfx.surface = eglCreateWindowSurface(gfx.display, gfx.config, gfx.window, NULL);
        if (gfx.surface == EGL_NO_SURFACE) {
            LOGE("eglCreateWindowSurface failed: %s", egl_err_str(eglGetError())); goto out;
        }
    }

    // Hand the (new) surface to SK's render thread to make current on its next frame,
    // and wake any render thread parked in glfw_make_current_impl waiting for it.
    atomic_store(&gfx.surface_dirty, 1);
    pthread_cond_broadcast(&egl_surface_ready);
    ok = true;
out:
    pthread_mutex_unlock(&egl_lock);
    return ok;
}

static bool egl_make_current_on_caller_thread(void) {
    if (!eglMakeCurrent(gfx.display, gfx.surface, gfx.surface, gfx.context)) {
        LOGE("eglMakeCurrent (caller thread) failed: %s", egl_err_str(eglGetError()));
        return false;
    }
    // SK calls glfwMakeContextCurrent several times at startup (and we bind twice per
    // call around gl4es bring-up), so log the make-current banner + invariant GL identity
    // only once. Multitask-resume re-binds are logged separately (render_thread_rebind_if_dirty).
    static bool logged_once = false;
    if (!logged_once) {
        logged_once = true;
        LOGI("EGL current on tid=%ld; ctx=%p surface=%p",
             (long)pthread_self(), gfx.context, gfx.surface);
        LOGI("native GL_VERSION:  %s", glGetString(GL_VERSION));
        LOGI("native GL_VENDOR:   %s", glGetString(GL_VENDOR));
        LOGI("native GL_RENDERER: %s", glGetString(GL_RENDERER));
    }
    return true;
}

// Releases only the window surface on backgrounding (Android destroys the native
// window). The EGLDisplay/EGLContext (and gl4es state) are intentionally KEPT so
// SK's GL resources survive; on resume egl_bring_up() makes a fresh surface against
// the same context. eglDestroySurface is deferred by EGL if the surface is still
// current on the render thread; the EGLSurface holds its own window ref, so we
// destroy it before dropping ours.
static void egl_release_surface(void) {
    pthread_mutex_lock(&egl_lock);
    if (gfx.display != EGL_NO_DISPLAY && gfx.surface != EGL_NO_SURFACE) {
        eglDestroySurface(gfx.display, gfx.surface);
    }
    gfx.surface = EGL_NO_SURFACE;
    if (gfx.window) {
        ANativeWindow_release(gfx.window);
        gfx.window = NULL;
    }
    gfx.width = gfx.height = 0;
    pthread_mutex_unlock(&egl_lock);
}

// Drops just the EGL window surface, keeping the ANativeWindow and EGLContext, so
// egl_bring_up() can rebuild a surface at the window's new buffer geometry. Used for
// the resolution slider (SurfaceHolder.setFixedSize): the buffer shrinks but the
// existing EGLSurface would keep the old size, so SK's smaller viewport renders into
// a corner of the old surface. The render thread rebinds the fresh surface via the
// same surface_dirty path as a background/resume.
static void egl_release_surface_keep_window(void) {
    pthread_mutex_lock(&egl_lock);
    if (gfx.display != EGL_NO_DISPLAY && gfx.surface != EGL_NO_SURFACE) {
        eglDestroySurface(gfx.display, gfx.surface);
    }
    gfx.surface = EGL_NO_SURFACE;
    pthread_mutex_unlock(&egl_lock);
}

// Called on SK's render thread (the only thread that may make the context current).
// When the surface changed (first bring-up or resume), bind it before rendering.
static void render_thread_rebind_if_dirty(void) {
    if (!atomic_exchange(&gfx.surface_dirty, 0)) return;
    pthread_mutex_lock(&egl_lock);
    if (gfx.surface != EGL_NO_SURFACE &&
        !eglMakeCurrent(gfx.display, gfx.surface, gfx.surface, gfx.context)) {
        LOGW("rebind eglMakeCurrent failed: %s", egl_err_str(eglGetError()));
        atomic_store(&gfx.surface_dirty, 1); // try again next frame
    } else if (gfx.surface != EGL_NO_SURFACE) {
        LOGI("EGL surface (re)bound on render tid=%ld surface=%p",
             (long)pthread_self(), gfx.surface);
    }
    pthread_mutex_unlock(&egl_lock);
}

// --- graphics pass (skgfx.c) ----------------------------------------------------

static void *g_gl4es_handle;

// The size of the surface the game really draws on (the window, not the game's idea of it).
static bool egl_surface_size(int *w, int *h) {
    EGLint sw = 0, sh = 0;
    if (gfx.display == EGL_NO_DISPLAY || gfx.surface == EGL_NO_SURFACE) return false;
    eglQuerySurface(gfx.display, gfx.surface, EGL_WIDTH, &sw);
    eglQuerySurface(gfx.display, gfx.surface, EGL_HEIGHT, &sh);
    *w = sw;
    *h = sh;
    return sw > 0 && sh > 0;
}

// What the game was last told its window size is, packed w<<32|h; 0 until it first asks.
static _Atomic uint64_t told_size;

// The native window's size as the launcher last said it. Used while the offscreen path is wanted,
// because the surface itself changes size a moment after the settings do.
static _Atomic int native_w, native_h;

static void believed_size(int *w, int *h) {
    int nw = gfx.width > 0 ? gfx.width : jvm.initial_screen_width;
    int nh = gfx.height > 0 ? gfx.height : jvm.initial_screen_height;
    if (skgfx_wanted() && atomic_load(&native_w) > 0 && atomic_load(&native_h) > 0) {
        nw = atomic_load(&native_w);
        nh = atomic_load(&native_h);
    }
    skgfx_believed_size(nw, nh, w, h);
}

// The game only learns its size when it asks (glfwCreateWindow) or is told. A later change, from the
// resolution slider, the graphics settings or a resized window, is told as a framebuffer-size event.
static void push_size_if_changed(void) {
    uint64_t old = atomic_load(&told_size);
    if (old == 0) return;  // not asked yet: its first question gets the current answer
    int w, h;
    believed_size(&w, &h);
    uint64_t now = ((uint64_t)(uint32_t)w << 32) | (uint32_t)h;
    if (now != old && atomic_compare_exchange_strong(&told_size, &old, now)) {
        input_push(EV_FRAMEBUFFER_SIZE, w, h, 0);
    }
}

// Once gl4es is up (render thread, egl_lock held, context current): set the pass up and, if the
// settings ask for it, start drawing the game offscreen before its first frame.
static void skgfx_start_once(void) {
    static bool done;
    int w, h;
    if (done || !g_gl4es_handle) return;
    done = true;
    if (skgfx_init(g_gl4es_handle) && egl_surface_size(&w, &h)) skgfx_after_swap(0, w, h);
}

// --- gl4es activation ---------------------------------------------------------

static void gl4es_bring_up_once(void) {
    if (gfx.gl4es_initialized) return;

    // GL4ES envvars
    setenv("LIBGL_NOBANNER",       "1", 0);

    void *gl4es = dlopen("libgl4es.so", RTLD_NOW | RTLD_GLOBAL);
    if (!gl4es) { LOGW("dlopen libgl4es.so failed: %s", dlerror()); return; }
    g_gl4es_handle = gl4es;

    void (*initialize_gl4es)(void) = dlsym(gl4es, "initialize_gl4es");
    const GLubyte *(*gl4es_glGetString)(GLenum) = dlsym(gl4es, "glGetString");
    if (!initialize_gl4es || !gl4es_glGetString) {
        LOGE("dlsym from libgl4es.so failed: %s", dlerror()); return;
    }

    initialize_gl4es();
    LOGI("gl4es GL_VERSION:  %s", gl4es_glGetString(GL_VERSION));
    LOGI("gl4es GL_VENDOR:   %s", gl4es_glGetString(GL_VENDOR));
    LOGI("gl4es GL_RENDERER: %s", gl4es_glGetString(GL_RENDERER));
    diag_logf("I", "gl4es GL_RENDERER: %s  GL_VERSION: %s", (const char *)gl4es_glGetString(GL_RENDERER),
              (const char *)gl4es_glGetString(GL_VERSION));
    LOGI("gl4es initialized on tid=%ld", (long)pthread_self());
    gfx.gl4es_initialized = true;
}

// --- JVM bootstrap (pthread) --------------------------------------------------

typedef jint (JNICALL *JNI_CreateJavaVM_t)(JavaVM **, void **, void *);

JNIEXPORT void JNICALL
Java_com_skarm_launcher_bootstrap_SkBootstrap_registerGlfwNatives(JNIEnv *env, jclass thiz,
                                                                  jclass glfwClass);

// Prevent stdout/err from getting sent into the abyss
typedef struct {
    int read_fd;
    int level;
    const char *tag;
} pump_arg_t;

// --- persisted diagnostics ----------------------------------------------------
// What the game prints, and every JVM exit or abort, is also appended to
// <files>/diag/game-stdio.log (rotated at 1 MB to game-stdio.old.log). Android's log ring
// buffer rotates in minutes, so a crash an hour into a session used to leave nothing to share.
static char diag_dir[1100];
static pthread_mutex_t diag_lock = PTHREAD_MUTEX_INITIALIZER;
static int diag_fd = -1;
static off_t diag_size;
#define DIAG_MAX_BYTES (1024 * 1024)

static void diag_write(const char *tag, const char *line) {
    if (!diag_dir[0]) return;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    time_t sec = ts.tv_sec;
    struct tm tm;
    localtime_r(&sec, &tm);
    char out[2200];
    int n = snprintf(out, sizeof out, "%02d-%02d %02d:%02d:%02d.%03d %s: %s\n", tm.tm_mon + 1,
                     tm.tm_mday, tm.tm_hour, tm.tm_min, tm.tm_sec, (int)(ts.tv_nsec / 1000000),
                     tag, line);
    if (n <= 0) return;
    if (n >= (int)sizeof out) n = (int)sizeof out - 1;

    pthread_mutex_lock(&diag_lock);
    char path[1200];
    if (diag_fd >= 0 && diag_size > DIAG_MAX_BYTES) {
        close(diag_fd);
        diag_fd = -1;
        char old[1200];
        snprintf(path, sizeof path, "%s/game-stdio.log", diag_dir);
        snprintf(old, sizeof old, "%s/game-stdio.old.log", diag_dir);
        rename(path, old);
    }
    if (diag_fd < 0) {
        snprintf(path, sizeof path, "%s/game-stdio.log", diag_dir);
        diag_fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        diag_size = diag_fd >= 0 ? lseek(diag_fd, 0, SEEK_END) : 0;
    }
    if (diag_fd >= 0 && write(diag_fd, out, (size_t)n) > 0) diag_size += n;
    pthread_mutex_unlock(&diag_lock);
}

static void diag_logf(const char *level, const char *fmt, ...) {
    char line[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    char tag[24];
    snprintf(tag, sizeof tag, "sklauncher/%s", level);
    diag_write(tag, line);
}

// The pipes behind the stdout/stderr pumps, so the exit hook can let them drain.
static int stdio_read_fds[2] = { -1, -1 };

// HotSpot's "exit" and "abort" hooks. exit() is expected to end the process. The libc exit()
// this replaces ran static destructors while Android's HWUI threads were still alive, which
// aborts with "pthread_mutex_lock called on a destroyed mutex" and shows up as a crash every
// time the game quit.
static void JNICALL jvm_exit_hook(jint code) {
    char m[64];
    snprintf(m, sizeof m, "JVM exit(%d)", (int)code);
    LOGW("%s", m);
    // The pumps copy the game's last words (a fatal exception's trace) to the log
    // asynchronously, and _exit would drop whatever they have not read yet.
    for (int waited = 0; waited < 200; waited += 10) {
        int pending = 0;
        for (int i = 0; i < 2; i++) {
            int n = 0;
            if (stdio_read_fds[i] >= 0 && ioctl(stdio_read_fds[i], FIONREAD, &n) == 0) pending += n;
        }
        if (pending == 0) break;
        usleep(10 * 1000);
    }
    usleep(20 * 1000);   // a pump may still be holding the last line it read
    _exit((int)code);
}

// Runs in HotSpot's fatal-error path, possibly in a signal handler: no locks, no allocation.
static void JNICALL jvm_abort_hook(void) {
    static const char msg[] = "sklauncher: JVM abort (see hs_err_pid*.log)\n";
    int fd = diag_fd;
    if (fd >= 0) (void)!write(fd, msg, sizeof msg - 1);
    __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, "JVM abort (see hs_err_pid*.log in files/diag)");
}

// Known-benign third-party noise dropped from sk-stdout/sk-stderr. We can't silence
// these at the source (closed SK jar, binary getdown-pro.jar, the LWJGL fork's Pojav
// hook), so we filter the redirect instead. Substring match; keep patterns specific so
// real errors still get through. See docs/current-status CONFIRMED BENIGN LOG NOISE.
static const char *const BENIGN_NOISE[] = {
    "no pojavexec in java.library.path",            // LWJGL fork Pojav hook; load fails, MemoryUtil fine after
    "Unable to parse VM version",                   // getdown regex rejects '25.0.3-internal', proceeds anyway
    "Found joystick! [name=null]",                  // gamepad detected w/ null name; input works
    "::staticFieldBase will be removed",            // cacio CTCPreloadAgent JDK25 deprecation warnings (4 lines)
    "terminally deprecated method in sun.misc.Unsafe",
    "CTCPreloadAgent",
    "SLF4J",                                        // slf4j-api (via frenchpress/ktor) no-provider warning, NOPs
    "s_glBindAttribLocation: bind attrib",          // Android emulator's GLES encoder traces every attrib bind
                                                    // to stderr; emulator-only, never emitted on real devices
};

static bool line_is_benign(const char *line) {
    for (size_t i = 0; i < sizeof BENIGN_NOISE / sizeof BENIGN_NOISE[0]; i++) {
        if (strstr(line, BENIGN_NOISE[i])) return true;
    }
    return false;
}

static void *stdio_pump(void *arg) {
    pump_arg_t *p = (pump_arg_t *)arg;
    char line[2048];
    int line_len = 0;
    char buf[1024];
    bool dropping_stack = false;   // swallow the pojavexec exception's trailing frames
    while (1) {
        ssize_t n = read(p->read_fd, buf, sizeof buf);
        if (n <= 0) break;
        for (ssize_t i = 0; i < n; i++) {
            char c = buf[i];
            if (c == '\n' || line_len == (int)sizeof line - 1) {
                line[line_len] = '\0';
                if (line_len > 0) {
                    if (line_is_benign(line)) {
                        // Drop it; if it's the pojavexec error, also drop the indented
                        // stack frames that follow (until the next non-frame line).
                        dropping_stack = strstr(line, "no pojavexec") != NULL;
                    } else if (dropping_stack && line[0] == '\t') {
                        // skip "\tat ..." frame belonging to the suppressed benign error
                    } else {
                        dropping_stack = false;
                        __android_log_write(p->level, p->tag, line);
                        diag_write(p->tag, line);
                    }
                }
                line_len = 0;
            } else if (c != '\r') {
                line[line_len++] = c;
            }
        }
    }
    close(p->read_fd);
    free(p);
    return NULL;
}

static void redirect_stdio_to_log(void) {
    static bool done = false;
    if (done) return;
    done = true;

    int outp[2], errp[2];
    if (pipe(outp) || pipe(errp)) { LOGE("pipe() failed for stdio redirect"); return; }
    stdio_read_fds[0] = outp[0];
    stdio_read_fds[1] = errp[0];
    dup2(outp[1], STDOUT_FILENO); close(outp[1]);
    dup2(errp[1], STDERR_FILENO); close(errp[1]);
    setvbuf(stdout, NULL, _IOLBF, 0);
    setvbuf(stderr, NULL, _IOLBF, 0);

    pump_arg_t *out_arg = malloc(sizeof *out_arg);
    *out_arg = (pump_arg_t){ .read_fd = outp[0], .level = ANDROID_LOG_INFO,  .tag = "sk-stdout" };
    pump_arg_t *err_arg = malloc(sizeof *err_arg);
    *err_arg = (pump_arg_t){ .read_fd = errp[0], .level = ANDROID_LOG_ERROR, .tag = "sk-stderr" };

    pthread_t to, te;
    pthread_create(&to, NULL, stdio_pump, out_arg); pthread_detach(to);
    pthread_create(&te, NULL, stdio_pump, err_arg); pthread_detach(te);

    LOGI("stdout/stderr redirected to sk-stdout / sk-stderr tags");
}

static void preload_dir(const char *dir, int max_passes) {
    DIR *d = opendir(dir);
    if (!d) { LOGW("preload_dir: opendir %s: %s", dir, strerror(errno)); return; }

    char files[64][128];
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d)) && n < 64) {
        size_t len = strlen(e->d_name);
        if (len < 4 || strcmp(e->d_name + len - 3, ".so") != 0) continue;
        snprintf(files[n++], sizeof files[0], "%s", e->d_name);
    }
    closedir(d);

    bool loaded[64] = { false };
    int remaining[64];
    for (int i = 0; i < n; i++) remaining[i] = i;
    int rem_count = n;

    for (int pass = 0; pass < max_passes; pass++) {
        int progress = 0;
        int next_rem_count = 0;
        for (int r = 0; r < rem_count; r++) {
            int i = remaining[r];
            char path[1500];
            snprintf(path, sizeof path, "%s/%s", dir, files[i]);
            if (dlopen(path, RTLD_NOW | RTLD_GLOBAL)) {
                loaded[i] = true;
                progress++;
            } else {
                remaining[next_rem_count++] = i;
            }
        }
        rem_count = next_rem_count;
        if (!progress) break;
    }
    int loaded_count = 0;
    for (int i = 0; i < n; i++) if (loaded[i]) loaded_count++;
    LOGI("preload %s: %d/%d", dir, loaded_count, n);
    for (int i = 0; i < n; i++) {
        if (!loaded[i]) {
            char path[1500];
            snprintf(path, sizeof path, "%s/%s", dir, files[i]);
            (void)dlopen(path, RTLD_NOW);
            LOGW("  unresolved: %s (%s)", files[i], dlerror());
        }
    }
}

static void preload_libpath(const char *lib_path) {
    char buf[2400];
    strncpy(buf, lib_path, sizeof buf - 1);
    buf[sizeof buf - 1] = '\0';
    char *saveptr = NULL;
    for (char *tok = strtok_r(buf, ":", &saveptr); tok;
         tok = strtok_r(NULL, ":", &saveptr)) {
        preload_dir(tok, 6);
    }
}

static void log_pending_exception(JNIEnv *env, const char *prefix) {
    if (!(*env)->ExceptionCheck(env)) return;
    jthrowable t = (*env)->ExceptionOccurred(env);
    (*env)->ExceptionClear(env);
    if (!t) { LOGE("%s: <unreadable exception>", prefix); return; }
    jclass thr_class = (*env)->GetObjectClass(env, t);
    jmethodID to_string = (*env)->GetMethodID(env, thr_class, "toString",
                                              "()Ljava/lang/String;");
    jstring desc = (*env)->CallObjectMethod(env, t, to_string);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); desc = NULL; }
    if (desc) {
        const char *c = (*env)->GetStringUTFChars(env, desc, NULL);
        LOGE("%s: %s", prefix, c);
        (*env)->ReleaseStringUTFChars(env, desc, c);
        (*env)->DeleteLocalRef(env, desc);
    } else {
        LOGE("%s: <toString() unavailable>", prefix);
    }
    (*env)->DeleteLocalRef(env, thr_class);
    // JNI turns a ClassNotFoundException into a NoClassDefFoundError and keeps the real
    // reason (an unreadable jar, say) only as the cause, so walk it.
    jclass throwable = (*env)->FindClass(env, "java/lang/Throwable");
    jmethodID get_cause = throwable ? (*env)->GetMethodID(env, throwable, "getCause",
                                                          "()Ljava/lang/Throwable;") : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (throwable) (*env)->DeleteLocalRef(env, throwable);
    jthrowable cur = t;
    for (int depth = 0; get_cause && depth < 4; depth++) {
        jthrowable cause = (jthrowable)(*env)->CallObjectMethod(env, cur, get_cause);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); break; }
        if (!cause) break;
        jclass cc = (*env)->GetObjectClass(env, cause);
        jmethodID ts = (*env)->GetMethodID(env, cc, "toString", "()Ljava/lang/String;");
        jstring cd = (*env)->CallObjectMethod(env, cause, ts);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); cd = NULL; }
        if (cd) {
            const char *c = (*env)->GetStringUTFChars(env, cd, NULL);
            LOGE("%s: caused by %s", prefix, c);
            (*env)->ReleaseStringUTFChars(env, cd, c);
            (*env)->DeleteLocalRef(env, cd);
        }
        (*env)->DeleteLocalRef(env, cc);
        if (cur != t) (*env)->DeleteLocalRef(env, cur);
        cur = cause;
    }
    if (cur != t) (*env)->DeleteLocalRef(env, cur);
    (*env)->DeleteLocalRef(env, t);
}

// --- cross-VM bridge: HotSpot/native -> Android (ART) NativeBridge -----------
// The embedded JRE (HotSpot) and Android's ART are two separate JavaVMs sharing
// this process. Boot-overlay status (getdown, Steam auth) and the first-frame
// signal originate on HotSpot threads but must reach NativeBridge, an ART class.
// libsklauncher.so is loaded by ART (System.loadLibrary in NativeBridge), so
// JNI_OnLoad hands us the ART VM; we cache NativeBridge's static methods there
// (FindClass resolves against the app classloader at that point), then invoke
// them from HotSpot threads after attaching them to the ART VM.
static JavaVM   *g_art_vm;
static jclass    g_nb_cls;            // NativeBridge, global ref
static jmethodID g_nb_launch_status;  // onLaunchStatus(Ljava/lang/String;)V
static jmethodID g_nb_render_ready;   // onRenderReady()V
static jmethodID g_nb_boot_failed;    // onBootFailed(Ljava/lang/String;)V
static jmethodID g_nb_keep_alive;     // steamKeepAlive(Z)V
static jmethodID g_nb_show_sign_in;   // showSignIn(Ljava/lang/String;Ljava/lang/String;)V
static jmethodID g_nb_hide_sign_in;   // hideSignIn()V
static jmethodID g_nb_sign_in_cancelled; // signInCancelled()Z
static jmethodID g_nb_show_sign_in_form; // showSignInForm(Ljava/lang/String;Ljava/lang/String;Z)V
static jmethodID g_nb_sign_in_password_requested; // signInPasswordRequested()Z
static jmethodID g_nb_take_credentials;  // takeSignInCredentials()Ljava/lang/String;
static jmethodID g_nb_take_guard_code;   // takeSignInGuardCode()Ljava/lang/String;
static jmethodID g_nb_cursor_image;   // onCursorImage(II[BII)V
static jmethodID g_nb_combat_state;   // onCombatState(I)V

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_art_vm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_VERSION_1_6;
    }
    jclass cls = (*env)->FindClass(env, "com/skarm/launcher/NativeBridge");
    if (cls) {
        g_nb_cls = (*env)->NewGlobalRef(env, cls);
        g_nb_launch_status = (*env)->GetStaticMethodID(env, cls, "onLaunchStatus",
                                                       "(Ljava/lang/String;)V");
        g_nb_render_ready  = (*env)->GetStaticMethodID(env, cls, "onRenderReady", "()V");
        g_nb_boot_failed   = (*env)->GetStaticMethodID(env, cls, "onBootFailed",
                                                       "(Ljava/lang/String;)V");
        g_nb_keep_alive    = (*env)->GetStaticMethodID(env, cls, "steamKeepAlive", "(Z)V");
        g_nb_show_sign_in  = (*env)->GetStaticMethodID(env, cls, "showSignIn",
                                                       "(Ljava/lang/String;Ljava/lang/String;)V");
        g_nb_hide_sign_in  = (*env)->GetStaticMethodID(env, cls, "hideSignIn", "()V");
        g_nb_sign_in_cancelled = (*env)->GetStaticMethodID(env, cls, "signInCancelled", "()Z");
        g_nb_show_sign_in_form = (*env)->GetStaticMethodID(env, cls, "showSignInForm",
                                                           "(Ljava/lang/String;Ljava/lang/String;Z)V");
        g_nb_sign_in_password_requested = (*env)->GetStaticMethodID(env, cls, "signInPasswordRequested", "()Z");
        g_nb_take_credentials = (*env)->GetStaticMethodID(env, cls, "takeSignInCredentials",
                                                          "()Ljava/lang/String;");
        g_nb_take_guard_code  = (*env)->GetStaticMethodID(env, cls, "takeSignInGuardCode",
                                                          "()Ljava/lang/String;");
        g_nb_cursor_image  = (*env)->GetStaticMethodID(env, cls, "onCursorImage", "(II[BII)V");
        g_nb_combat_state  = (*env)->GetStaticMethodID(env, cls, "onCombatState", "(I)V");
        (*env)->DeleteLocalRef(env, cls);
        LOGI("JNI_OnLoad: cached NativeBridge boot-overlay + Steam sign-in callbacks");
    } else {
        (*env)->ExceptionClear(env);
        LOGW("JNI_OnLoad: NativeBridge not found; boot-overlay callbacks disabled");
    }
    return JNI_VERSION_1_6;
}

// ART aborts the process ("Native thread exited without calling DetachCurrentThread") when a
// thread it knows about exits, so every thread art_env() attaches is detached again by this
// thread-exit destructor. Short-lived HotSpot threads reach here too (the Steam callback pump
// shows the sign-in QR and is shut down afterwards).
static pthread_key_t g_art_detach_key;
static pthread_once_t g_art_detach_once = PTHREAD_ONCE_INIT;

static void art_detach_thread(void *attached) {
    (void)attached;
    if (g_art_vm) (*g_art_vm)->DetachCurrentThread(g_art_vm);
}

static void art_detach_key_init(void) {
    pthread_key_create(&g_art_detach_key, art_detach_thread);
}

// ART JNIEnv for the calling thread, attaching if needed.
static JNIEnv *art_env(void) {
    if (!g_art_vm) return NULL;
    JNIEnv *env = NULL;
    jint rc = (*g_art_vm)->GetEnv(g_art_vm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if ((*g_art_vm)->AttachCurrentThread(g_art_vm, &env, NULL) != JNI_OK) return NULL;
        pthread_once(&g_art_detach_once, art_detach_key_init);
        pthread_setspecific(g_art_detach_key, (void *)1);
    } else if (rc != JNI_OK) {
        return NULL;
    }
    return env;
}

static void art_launch_status(const char *msg) {
    JNIEnv *env = art_env();
    if (!env || !g_nb_cls || !g_nb_launch_status) return;
    jstring s = (*env)->NewStringUTF(env, msg ? msg : "");
    (*env)->CallStaticVoidMethod(env, g_nb_cls, g_nb_launch_status, s);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*env)->DeleteLocalRef(env, s);
}

// The JVM thread gave up before the game started. Without this the boot overlay just sat on
// "Starting Java runtime" forever, because nothing else tells the UI the thread has ended.
static void art_boot_failed(const char *msg) {
    JNIEnv *env = art_env();
    if (!env || !g_nb_cls || !g_nb_boot_failed) return;
    jstring s = (*env)->NewStringUTF(env, msg ? msg : "");
    (*env)->CallStaticVoidMethod(env, g_nb_cls, g_nb_boot_failed, s);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*env)->DeleteLocalRef(env, s);
}

static void art_render_ready(void) {
    JNIEnv *env = art_env();
    if (!env || !g_nb_cls || !g_nb_render_ready) return;
    (*env)->CallStaticVoidMethod(env, g_nb_cls, g_nb_render_ready);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static void art_combat_state(jint state) {
    JNIEnv *env = art_env();
    if (!env || !g_nb_cls || !g_nb_combat_state) return;
    (*env)->CallStaticVoidMethod(env, g_nb_cls, g_nb_combat_state, state);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

static void art_keep_alive(jboolean active) {
    JNIEnv *env = art_env();
    if (!env || !g_nb_cls || !g_nb_keep_alive) return;
    (*env)->CallStaticVoidMethod(env, g_nb_cls, g_nb_keep_alive, active);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

// HotSpot-registered native: SkBootstrap.nativeCombatState(int): 0 not in a level, 1 in a level, -1 hook unavailable.
static void JNICALL sk_native_combat_state(JNIEnv *env, jclass thiz, jint state) {
    (void)env; (void)thiz;
    art_combat_state(state);
}

// HotSpot-registered native: SkBootstrap.nativeSteamKeepAlive(boolean) toggles
// the ART foreground service that keeps :game alive during Steam sign-in.
static void JNICALL sk_native_steam_keep_alive(JNIEnv *env, jclass thiz, jboolean active) {
    (void)env; (void)thiz;
    art_keep_alive(active);
}

// HotSpot-registered native: SkBootstrap.nativeLaunchStatus(String) forwards
// getdown's StatusDisplay text to the ART boot overlay. Receives a HotSpot env.
static void JNICALL sk_native_launch_status(JNIEnv *env, jclass thiz, jstring msg) {
    const char *c = msg ? (*env)->GetStringUTFChars(env, msg, NULL) : NULL;
    art_launch_status(c ? c : "");
    if (c) (*env)->ReleaseStringUTFChars(env, msg, c);
}

// HotSpot-registered native: SkBootstrap.nativeBootFailed(String) tells the ART UI the game cannot
// start (getdown stalled or stopped, SK's main threw), so it shows the reason instead of the last
// getdown status.
static void JNICALL sk_native_boot_failed(JNIEnv *env, jclass thiz, jstring msg) {
    (void)thiz;
    const char *c = msg ? (*env)->GetStringUTFChars(env, msg, NULL) : NULL;
    LOGE("boot failed: %s", c ? c : "");
    art_boot_failed(c ? c : "The game could not start.");
    if (c) (*env)->ReleaseStringUTFChars(env, msg, c);
}

// Re-marshals a HotSpot String into an ART String (the two VMs cannot share jobjects).
static jstring art_string_from_hs(JNIEnv *hs_env, JNIEnv *art, jstring hs_str) {
    const char *c = hs_str ? (*hs_env)->GetStringUTFChars(hs_env, hs_str, NULL) : NULL;
    jstring out = (*art)->NewStringUTF(art, c ? c : "");
    if (c) (*hs_env)->ReleaseStringUTFChars(hs_env, hs_str, c);
    return out;
}

// HotSpot-registered natives behind SkBootstrap.nativeShowSignIn / nativeHideSignIn /
// nativeSignInCancelled. frenchpress's login thread shows the Steam sign-in QR on the ART UI,
// then polls for the user's Cancel; none of them block. The calling HotSpot thread is attached
// to ART via art_env().
static void JNICALL sk_native_show_sign_in(JNIEnv *env, jclass thiz, jstring url, jstring modules) {
    (void)thiz;
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !g_nb_show_sign_in) return;
    jstring art_url = art_string_from_hs(env, art, url);
    jstring art_modules = art_string_from_hs(env, art, modules);
    (*art)->CallStaticVoidMethod(art, g_nb_cls, g_nb_show_sign_in, art_url, art_modules);
    if ((*art)->ExceptionCheck(art)) (*art)->ExceptionClear(art);
    (*art)->DeleteLocalRef(art, art_url);
    (*art)->DeleteLocalRef(art, art_modules);
}

static void JNICALL sk_native_hide_sign_in(JNIEnv *env, jclass thiz) {
    (void)env; (void)thiz;
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !g_nb_hide_sign_in) return;
    (*art)->CallStaticVoidMethod(art, g_nb_cls, g_nb_hide_sign_in);
    if ((*art)->ExceptionCheck(art)) (*art)->ExceptionClear(art);
}

static jboolean JNICALL sk_native_sign_in_cancelled(JNIEnv *env, jclass thiz) {
    (void)env; (void)thiz;
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !g_nb_sign_in_cancelled) return JNI_FALSE;
    jboolean r = (*art)->CallStaticBooleanMethod(art, g_nb_cls, g_nb_sign_in_cancelled);
    if ((*art)->ExceptionCheck(art)) { (*art)->ExceptionClear(art); return JNI_FALSE; }
    return r;
}

// The username/password sign-in, behind SkBootstrap.nativeShowSignInForm / nativeSignInPasswordRequested /
// nativeTakeSignInCredentials / nativeTakeSignInGuardCode. Same shape as the QR natives above: none of
// them blocks, and an ART-side failure reads as "nothing" so the QR code still works.
static void JNICALL sk_native_show_sign_in_form(JNIEnv *env, jclass thiz, jstring kind, jstring detail,
                                                jboolean retry) {
    (void)thiz;
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !g_nb_show_sign_in_form) return;
    jstring art_kind = art_string_from_hs(env, art, kind);
    // A null detail arrives as "", which the Kotlin side treats the same.
    jstring art_detail = art_string_from_hs(env, art, detail);
    (*art)->CallStaticVoidMethod(art, g_nb_cls, g_nb_show_sign_in_form, art_kind, art_detail, retry);
    if ((*art)->ExceptionCheck(art)) (*art)->ExceptionClear(art);
    (*art)->DeleteLocalRef(art, art_kind);
    (*art)->DeleteLocalRef(art, art_detail);
}

static jboolean JNICALL sk_native_sign_in_password_requested(JNIEnv *env, jclass thiz) {
    (void)env; (void)thiz;
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !g_nb_sign_in_password_requested) return JNI_FALSE;
    jboolean r = (*art)->CallStaticBooleanMethod(art, g_nb_cls, g_nb_sign_in_password_requested);
    if ((*art)->ExceptionCheck(art)) { (*art)->ExceptionClear(art); return JNI_FALSE; }
    return r;
}

// Calls a no-arg ART static that returns String and hands the text to HotSpot, or NULL for none.
static jstring take_art_string(JNIEnv *hs_env, jmethodID method) {
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !method) return NULL;
    jstring art_str = (jstring)(*art)->CallStaticObjectMethod(art, g_nb_cls, method);
    if ((*art)->ExceptionCheck(art)) { (*art)->ExceptionClear(art); return NULL; }
    if (!art_str) return NULL;
    const char *c = (*art)->GetStringUTFChars(art, art_str, NULL);
    jstring out = c ? (*hs_env)->NewStringUTF(hs_env, c) : NULL;
    if (c) (*art)->ReleaseStringUTFChars(art, art_str, c);
    (*art)->DeleteLocalRef(art, art_str);
    return out;
}

static jstring JNICALL sk_native_take_sign_in_credentials(JNIEnv *env, jclass thiz) {
    (void)thiz;
    return take_art_string(env, g_nb_take_credentials);
}

static jstring JNICALL sk_native_take_sign_in_guard_code(JNIEnv *env, jclass thiz) {
    (void)thiz;
    return take_art_string(env, g_nb_take_guard_code);
}

static void *jvm_thread_main(void *arg) {
    (void)arg;
    snprintf(diag_dir, sizeof diag_dir, "%s/diag", jvm.app_files);
    mkdir(diag_dir, 0700);
    diag_write("sklauncher", "---- game process start ----");
    redirect_stdio_to_log();
    LOGI("JVM thread: home=%s tid=%ld", jvm.jre_home, (long)pthread_self());

    // Export the native search path so (a) jspawnhelper, exec'd as a standalone
    // binary, can resolve its NEEDED libc++_shared.so from the app's
    // nativeLibraryDir, and (b) cacio's CTCScreen.<clinit> getenv("LD_LIBRARY_PATH")
    // is non-null (else it NPEs probing for the unused libpojavexec_awt.so).
    // lib_path already carries jre25/lib:lwjgl/lib:<nativeLibraryDir> from Kotlin.
    setenv("LD_LIBRARY_PATH", jvm.lib_path, 1);

    // frenchpress (Steam-login shim) env. Must be set before JNI_CreateJavaVM so
    // System.getenv sees it. CRED_FILE points the FileCredentialStore at our user.home.
    if (jvm.cred_file[0])  setenv("FRENCHPRESS_CRED_FILE",  jvm.cred_file,  1);
    // A saved web account: SkBootstrap hands these to SK's main() as its username/password.
    if (jvm.web_user[0] && jvm.web_pass[0]) {
        setenv("SK_WEB_USER", jvm.web_user, 1);
        setenv("SK_WEB_PASS", jvm.web_pass, 1);
    }

    // Prepend bin dir to PATH so SK's Runtime.exec() calls resolve what we expect.
    if (jvm.bin_dir[0]) {
        const char *old_path = getenv("PATH");
        char new_path[2048];
        if (old_path && old_path[0]) {
            snprintf(new_path, sizeof new_path, "%s:%s", jvm.bin_dir, old_path);
        } else {
            snprintf(new_path, sizeof new_path, "%s", jvm.bin_dir);
        }
        setenv("PATH", new_path, 1);
    }

    for (int i = 0; i < 50 && gfx.surface == EGL_NO_SURFACE; i++) {
        usleep(20 * 1000);
    }
    if (gfx.surface == EGL_NO_SURFACE) {
        LOGE("JVM thread: EGL never came up; aborting");
        art_boot_failed("The graphics surface never became ready. Close the game and try again.");
        return NULL;
    }

    char libjli_path[1100];
    char libjvm_path[1100];
    snprintf(libjli_path, sizeof libjli_path, "%s/lib/libjli.so",       jvm.jre_home);
    snprintf(libjvm_path, sizeof libjvm_path, "%s/lib/server/libjvm.so", jvm.jre_home);

    void *jli = dlopen(libjli_path, RTLD_NOW | RTLD_GLOBAL);
    if (!jli) {
        LOGE("dlopen libjli.so failed: %s", dlerror());
        art_boot_failed("The Java runtime could not be loaded. Clearing the app's data reinstalls it.");
        return NULL;
    }

    void *jvm_lib = dlopen(libjvm_path, RTLD_NOW | RTLD_GLOBAL);
    if (!jvm_lib) {
        LOGE("dlopen libjvm.so failed: %s", dlerror());
        art_boot_failed("The Java runtime could not be loaded. Clearing the app's data reinstalls it.");
        return NULL;
    }

    JNI_CreateJavaVM_t JNI_CreateJavaVM_p = dlsym(jvm_lib, "JNI_CreateJavaVM");
    if (!JNI_CreateJavaVM_p) {
        LOGE("dlsym JNI_CreateJavaVM failed: %s", dlerror());
        art_boot_failed("The Java runtime could not be loaded. Clearing the app's data reinstalls it.");
        return NULL;
    }

    preload_libpath(jvm.lib_path);
    char serverdir[1300];
    snprintf(serverdir, sizeof serverdir, "%s/lib/server", jvm.jre_home);
    preload_dir(serverdir, 6);

    char opt_home[1200];
    char opt_libpath[2200];
    char opt_classpath[8400];
    char opt_appdir[1400];
    char opt_rsrcdir[1400];
    char opt_crucibledir[1400];
    char opt_tmpdir[1400];
    char opt_userhome[1400];
    char opt_prefs_user[1400];
    char opt_prefs_sys[1400];
    char opt_errfile[1300];
    char opt_gclog[1400];
    snprintf(opt_home,      sizeof opt_home,      "-Djava.home=%s",         jvm.jre_home);
    snprintf(opt_libpath,   sizeof opt_libpath,   "-Djava.library.path=%s", jvm.lib_path);
    snprintf(opt_classpath, sizeof opt_classpath, "-Djava.class.path=%s",   jvm.classpath);
    snprintf(opt_appdir,      sizeof opt_appdir,      "-Dappdir=%s/sk",                jvm.app_files);
    snprintf(opt_rsrcdir,     sizeof opt_rsrcdir,     "-Dresource_dir=%s/sk/rsrc",     jvm.app_files);
    snprintf(opt_crucibledir, sizeof opt_crucibledir, "-Dcrucible.dir=%s/sk/crucible", jvm.app_files);
    // Redirect Linux-style /tmp to writable for Android to fix font loading
    snprintf(opt_tmpdir,      sizeof opt_tmpdir,      "-Djava.io.tmpdir=%s/sk/tmp",    jvm.app_files);
    // Writable HOME (outside the getdown-managed sk/ tree so updates never wipe it).
    // Without a writable user.home + prefs roots, java.util.prefs FileSystemPreferences
    // can't create/lock its dir -> the recurring "Could not lock User prefs" warnings
    // and SK's settings (clyde ResourceUtil._prefs) never persist. user.home also backs
    // frenchpress's Steam creds path (user.home/.local/share/frenchpress/steam.creds).
    // Dirs are pre-created in Kotlin (GameActivity) to match these paths.
    snprintf(opt_userhome,   sizeof opt_userhome,   "-Duser.home=%s/home",                       jvm.app_files);
    snprintf(opt_prefs_user, sizeof opt_prefs_user, "-Djava.util.prefs.userRoot=%s/home/.userPrefs",   jvm.app_files);
    snprintf(opt_prefs_sys,  sizeof opt_prefs_sys,  "-Djava.util.prefs.systemRoot=%s/home/.systemPrefs", jvm.app_files);
    // A fatal JVM error writes its report here (it used to be suppressed, so a native crash left
    // nothing), and one line per GC lets a long session's memory behaviour be read afterwards.
    snprintf(opt_errfile, sizeof opt_errfile, "-XX:ErrorFile=%s/hs_err_pid%%p.log", diag_dir);
    snprintf(opt_gclog,   sizeof opt_gclog,   "-Xlog:gc:file=%s/gc.log:time,uptime:filecount=2,filesize=512k", diag_dir);

    // frenchpress Steam-login shim (optional): jar prepended to SK's classpath via
    // SkBootstrap (-Dfrenchpress.jar) so its froth/SteamAPI classes shadow projectx's.
    bool frenchpress = jvm.frenchpress_jar[0] != '\0';
    char opt_fp_jar[1100];
    if (frenchpress) {
        snprintf(opt_fp_jar, sizeof opt_fp_jar, "-Dfrenchpress.jar=%s", jvm.frenchpress_jar);
    }

    // caciocavallo AWT bridge (optional): non-headless toolkit so SK's cursor/
    // dialog/clipboard AWT calls work without X11. Enabled when cacio_dir is set.
    bool cacio = jvm.cacio_dir[0] != '\0';
    char opt_cacio_bootcp[2400];
    char opt_cacio_agent[1200];
    char opt_cacio_screensize[64];
    if (cacio) {
        snprintf(opt_cacio_bootcp, sizeof opt_cacio_bootcp,
                 "-Xbootclasspath/a:%s/cacio-shared.jar:%s/cacio-tta.jar",
                 jvm.cacio_dir, jvm.cacio_dir);
        snprintf(opt_cacio_agent, sizeof opt_cacio_agent,
                 "-javaagent:%s/cacio-tta.jar", jvm.cacio_dir);
        int sw = jvm.initial_screen_width  > 0 ? jvm.initial_screen_width  : 1280;
        int sh = jvm.initial_screen_height > 0 ? jvm.initial_screen_height : 720;
        snprintf(opt_cacio_screensize, sizeof opt_cacio_screensize,
                 "-Dcacio.managed.screensize=%dx%d", sw, sh);
    }

    JavaVMOption options[64];
    int nopt = 0;
    #define ADD_OPT(s) do { \
        if (nopt < (int)(sizeof options / sizeof options[0])) { \
            options[nopt].optionString = (char *)(s); \
            options[nopt].extraInfo = NULL; \
            nopt++; \
        } \
    } while (0)

    // Heap: the launcher's RAM setting. Without it the JVM sizes off total device RAM,
    // which on a phone commits far more than SK's ~300MB live set ever needs.
    char opt_xmx[32] = {0};
    if (jvm.max_heap_mb > 0) {
        snprintf(opt_xmx, sizeof opt_xmx, "-Xmx%dM", jvm.max_heap_mb);
        ADD_OPT("-Xms128M");
        ADD_OPT(opt_xmx);
    }
    // KnightLauncher's recommended game settings (its "Load recommended settings"). The collector
    // is left to the JVM, which picks G1 here: the same one KnightLauncher recommends.
    // DisableExplicitGC: SK's own System.gc() calls would each be a stop-the-world pause.
    ADD_OPT("-XX:+DisableExplicitGC");
    // SK holds textures and models behind soft references, and the default (1000 ms per MB of
    // free heap) retains them far too long for a phone. KnightLauncher passes this always.
    ADD_OPT("-XX:SoftRefLRUPolicyMSPerMB=10");

    ADD_OPT(opt_home);
    ADD_OPT(opt_libpath);
    ADD_OPT(opt_classpath);
    ADD_OPT(opt_appdir);
    ADD_OPT(opt_rsrcdir);
    ADD_OPT(opt_crucibledir);
    ADD_OPT(opt_tmpdir);
    ADD_OPT(opt_userhome);
    ADD_OPT(opt_prefs_user);
    ADD_OPT(opt_prefs_sys);
    ADD_OPT("-Dorg.lwjgl.util.NoChecks=true");
    // disable_steam_api is misleadingly named: it only stops froth-foamy from loading
    // the native libsteam_api.so (which we never ship on Android) — froth still issues
    // its Steam calls and falls back gracefully. Kept ALWAYS; frenchpress's shimmed
    // SteamAPI.init() runs regardless and drives login via JavaSteam.
    ADD_OPT("-Dcom.threerings.froth.disable_steam_api=true");
    if (frenchpress) {
        ADD_OPT(opt_fp_jar);
        // Force our native bridge prompt: the Steam sign-in QR is shown by an Android
        // dialog (NativeBridge -> GameActivity). This shadows SwingCredentialPrompt,
        // which would otherwise be chosen on the non-headless cacio AWT and render
        // into an invisible buffer.
        ADD_OPT("-Dfrenchpress.credentialPrompt=com.skarm.launcher.bootstrap.NativeBridgePrompt");
    }
    ADD_OPT("-Dno_log_redir=true");
    // Re-drives getdown's resource unpack from unpacked.dat rather than depending on the
    // one-time side effect at install; without it a wiped sk/rsrc is never repopulated.
    ADD_OPT("-Dcheck_unpacked=true");
    ADD_OPT("-Dsilent=launch");
    ADD_OPT("--add-opens=java.base/java.lang=ALL-UNNAMED");
    ADD_OPT("--add-opens=java.base/java.util=ALL-UNNAMED");
    ADD_OPT("--enable-native-access=ALL-UNNAMED");
    ADD_OPT("-XX:-CreateCoredumpOnCrash");
    ADD_OPT(opt_errfile);
    ADD_OPT(opt_gclog);

    if (cacio) {
        ADD_OPT(opt_cacio_bootcp);
        ADD_OPT(opt_cacio_agent);   // cacio-tta PreMain-Class preloads the toolkit
        ADD_OPT("-Djava.awt.headless=false");
        ADD_OPT("-Dawt.toolkit=com.github.caciocavallosilano.cacio.ctc.CTCToolkit");
        ADD_OPT("-Djava.awt.graphicsenv=com.github.caciocavallosilano.cacio.ctc.CTCGraphicsEnvironment");
        ADD_OPT(opt_cacio_screensize);
        ADD_OPT("-Dcacio.font.fontmanager=sun.awt.X11FontManager");
        ADD_OPT("-Dcacio.font.fontscaler=sun.font.FreetypeFontScaler");
        // java.desktop internals cacio reflects into (from the cacio pom argLine).
        ADD_OPT("--add-exports=java.desktop/java.awt=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/java.awt.peer=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.awt=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.awt.image=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.awt.event=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.awt.datatransfer=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.java2d=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.java2d.pipe=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/sun.font=ALL-UNNAMED");
        ADD_OPT("--add-exports=java.desktop/java.awt.dnd.peer=ALL-UNNAMED");
        ADD_OPT("--add-opens=java.desktop/java.awt=ALL-UNNAMED");
        ADD_OPT("--add-opens=java.desktop/sun.java2d=ALL-UNNAMED");
        ADD_OPT("--add-opens=java.base/java.lang.reflect=ALL-UNNAMED");
        // cacio FontManagerUtil setAccessible's sun.font.FontManagerFactory.instance:
        // needs opens (not just exports). (java.base/sun.security.action dropped: that
        // package isn't in JRE 25, so the export warned and did nothing.)
        ADD_OPT("--add-opens=java.desktop/sun.font=ALL-UNNAMED");
        LOGI("cacio AWT bridge enabled (dir=%s)", jvm.cacio_dir);
    }
    #undef ADD_OPT
    // Hooks carry their function in extraInfo, which ADD_OPT leaves NULL.
    if (nopt + 2 <= (int)(sizeof options / sizeof options[0])) {
        options[nopt].optionString = "exit";
        options[nopt].extraInfo = (void *)jvm_exit_hook;
        nopt++;
        options[nopt].optionString = "abort";
        options[nopt].extraInfo = (void *)jvm_abort_hook;
        nopt++;
    }

    JavaVMInitArgs args = {
        .version            = JNI_VERSION_1_8,
        .options            = options,
        .nOptions           = nopt,
        .ignoreUnrecognized = JNI_FALSE,
    };

    JavaVM *vm = NULL;
    JNIEnv *env = NULL;
    LOGI("JVM thread: JNI_CreateJavaVM ...");
    jint rc = JNI_CreateJavaVM_p(&vm, (void **)&env, &args);
    if (rc != JNI_OK) {
        LOGE("JNI_CreateJavaVM failed: rc=%d", rc);
        char m[160];
        snprintf(m, sizeof m, "The Java runtime failed to start (code %d). Lowering Max RAM may help.", (int)rc);
        art_boot_failed(m);
        return NULL;
    }
    LOGI("JVM thread: JNI_CreateJavaVM OK");

    // Force Java to snapshot the environment (ProcessEnvironment) before the C-level copy is
    // unset below; frenchpress reads the credentials from that snapshot. Unsetting only keeps
    // them out of anything the process starts natively. Java's snapshot, and so any Runtime.exec
    // child and any mod code, can still read them for the life of the JVM.
    {
        jclass system_class = (*env)->FindClass(env, "java/lang/System");
        if (system_class) {
            jmethodID getenv_method = (*env)->GetStaticMethodID(env, system_class, "getenv", "()Ljava/util/Map;");
            if (getenv_method) {
                (*env)->CallStaticObjectMethod(env, system_class, getenv_method);
            }
            (*env)->DeleteLocalRef(env, system_class);
        }

        // Securely unset env vars
        unsetenv("FRENCHPRESS_CRED_FILE");
        unsetenv("SK_WEB_USER");
        unsetenv("SK_WEB_PASS");

        // Scrub the global struct buffers to prevent memory snooping
        memset(jvm.cred_file, 0, sizeof(jvm.cred_file));
        memset(jvm.web_user, 0, sizeof(jvm.web_user));
        memset(jvm.web_pass, 0, sizeof(jvm.web_pass));
    }

    {
        jclass skBoot = (*env)->FindClass(env, "com/skarm/launcher/bootstrap/SkBootstrap");
        if (!skBoot) {
            log_pending_exception(env, "FindClass SkBootstrap (for native registration)");
        } else {
            JNINativeMethod m[] = {
                { "registerGlfwNatives", "(Ljava/lang/Class;)V",
                  (void *)Java_com_skarm_launcher_bootstrap_SkBootstrap_registerGlfwNatives },
                { "nativeLaunchStatus", "(Ljava/lang/String;)V",
                  (void *)sk_native_launch_status },
                { "nativeBootFailed", "(Ljava/lang/String;)V",
                  (void *)sk_native_boot_failed },
                { "nativeSteamKeepAlive", "(Z)V",
                  (void *)sk_native_steam_keep_alive },
                { "nativeShowSignIn", "(Ljava/lang/String;Ljava/lang/String;)V",
                  (void *)sk_native_show_sign_in },
                { "nativeHideSignIn", "()V",
                  (void *)sk_native_hide_sign_in },
                { "nativeSignInCancelled", "()Z",
                  (void *)sk_native_sign_in_cancelled },
                { "nativeShowSignInForm", "(Ljava/lang/String;Ljava/lang/String;Z)V",
                  (void *)sk_native_show_sign_in_form },
                { "nativeSignInPasswordRequested", "()Z",
                  (void *)sk_native_sign_in_password_requested },
                { "nativeTakeSignInCredentials", "()Ljava/lang/String;",
                  (void *)sk_native_take_sign_in_credentials },
                { "nativeTakeSignInGuardCode", "()Ljava/lang/String;",
                  (void *)sk_native_take_sign_in_guard_code },
            };
            jint rrc = (*env)->RegisterNatives(env, skBoot, m,
                                               sizeof(m) / sizeof(m[0]));
            if (rrc != 0) {
                LOGE("RegisterNatives on SkBootstrap failed: rc=%d", rrc);
                (*env)->ExceptionClear(env);
            } else {
                LOGI("RegisterNatives on SkBootstrap OK");
            }
            // Alone, because RegisterNatives stops at a method the jar lacks: a sk-bootstrap.jar without the combat
            // hook must lose only the combat buttons' signal, never the sign-in natives above.
            JNINativeMethod combat[] = {
                { "nativeCombatState", "(I)V", (void *)sk_native_combat_state },
            };
            if ((*env)->RegisterNatives(env, skBoot, combat, 1) != 0) {
                LOGW("nativeCombatState not in sk-bootstrap.jar; the combat buttons stay on");
                (*env)->ExceptionClear(env);
            }
            (*env)->DeleteLocalRef(env, skBoot);
        }
    }

    jclass system = (*env)->FindClass(env, "java/lang/System");
    if (!system) { LOGE("FindClass java/lang/System failed"); goto done; }
    jmethodID getprop = (*env)->GetStaticMethodID(env, system, "getProperty",
                                                  "(Ljava/lang/String;)Ljava/lang/String;");
    if (!getprop) { LOGE("GetStaticMethodID getProperty failed"); goto done; }

    const char *keys[] = { "java.version", "java.vm.name", "java.home", "os.arch", "java.class.path" };
    for (size_t i = 0; i < sizeof(keys) / sizeof(keys[0]); i++) {
        jstring key = (*env)->NewStringUTF(env, keys[i]);
        jstring val = (jstring)(*env)->CallStaticObjectMethod(env, system, getprop, key);
        if (val) {
            const char *c = (*env)->GetStringUTFChars(env, val, NULL);
            LOGI("JVM: %s = %s", keys[i], c);
            (*env)->ReleaseStringUTFChars(env, val, c);
            (*env)->DeleteLocalRef(env, val);
        } else {
            LOGW("JVM: %s = (null)", keys[i]);
        }
        (*env)->DeleteLocalRef(env, key);
    }

    {
        jclass version = (*env)->FindClass(env, "org/lwjgl/Version");
        if (!version) {
            log_pending_exception(env, "FindClass org/lwjgl/Version");
        } else {
            jmethodID gv = (*env)->GetStaticMethodID(env, version, "getVersion",
                                                    "()Ljava/lang/String;");
            jstring ver = (jstring)(*env)->CallStaticObjectMethod(env, version, gv);
            if (ver) {
                const char *c = (*env)->GetStringUTFChars(env, ver, NULL);
                LOGI("LWJGL: %s", c);
                (*env)->ReleaseStringUTFChars(env, ver, c);
                (*env)->DeleteLocalRef(env, ver);
            }
            (*env)->DeleteLocalRef(env, version);
        }
    }

    {
        jclass boot = (*env)->FindClass(env, "com/skarm/launcher/bootstrap/SkBootstrap");
        if (!boot) {
            log_pending_exception(env, "FindClass SkBootstrap");
            art_boot_failed("The game's files could not be loaded. Clearing the app's data repairs them; share the log if it persists.");
            goto done;
        }
        jmethodID main = (*env)->GetStaticMethodID(env, boot, "main", "([Ljava/lang/String;)V");
        if (!main) {
            log_pending_exception(env, "SkBootstrap.main lookup");
            art_boot_failed("The game's files could not be loaded. Clearing the app's data repairs them; share the log if it persists.");
            goto done;
        }

        char appdir[1300];
        snprintf(appdir, sizeof appdir, "%s/sk", jvm.app_files);
        jstring appdir_j = (*env)->NewStringUTF(env, appdir);
        jclass strcls = (*env)->FindClass(env, "java/lang/String");
        jobjectArray args = (*env)->NewObjectArray(env, 1, strcls, appdir_j);

        LOGI("invoking SkBootstrap.main(%s)", appdir);
        (*env)->CallStaticVoidMethod(env, boot, main, args);
        if ((*env)->ExceptionCheck(env)) {
            log_pending_exception(env, "SkBootstrap.main");
            art_boot_failed("The game stopped while starting. Share the log if it keeps happening.");
        } else {
            LOGI("SkBootstrap.main returned");
        }

        (*env)->DeleteLocalRef(env, args);
        (*env)->DeleteLocalRef(env, strcls);
        (*env)->DeleteLocalRef(env, appdir_j);
        (*env)->DeleteLocalRef(env, boot);
    }

done:
    // Leave the VM running for possible multitasking
    return NULL;
}

static void copy_arg(char *dst, size_t dst_sz, const char *src) {
    strncpy(dst, src, dst_sz - 1);
    dst[dst_sz - 1] = '\0';
}

static void start_jvm_thread_once(const char *jre_home, const char *classpath,
                                  const char *lib_path, const char *app_files,
                                  const char *cacio_dir, const char *frenchpress_jar,
                                  const char *cred_file, const char *bin_dir,
                                  int screen_width, int screen_height, int max_heap_mb) {
    bool expected = false;
    if (!atomic_compare_exchange_strong(&jvm.started, &expected, true)) {
        LOGW("JVM thread already started");
        return;
    }
    copy_arg(jvm.jre_home,  sizeof(jvm.jre_home),  jre_home);
    copy_arg(jvm.classpath, sizeof(jvm.classpath), classpath);
    copy_arg(jvm.lib_path,  sizeof(jvm.lib_path),  lib_path);
    copy_arg(jvm.app_files, sizeof(jvm.app_files), app_files);
    copy_arg(jvm.cacio_dir, sizeof(jvm.cacio_dir), cacio_dir);
    copy_arg(jvm.frenchpress_jar, sizeof(jvm.frenchpress_jar), frenchpress_jar);
    copy_arg(jvm.cred_file,  sizeof(jvm.cred_file),  cred_file);
    copy_arg(jvm.bin_dir,    sizeof(jvm.bin_dir),    bin_dir);
    jvm.initial_screen_width = screen_width;
    jvm.initial_screen_height = screen_height;
    jvm.max_heap_mb = max_heap_mb;

    int rc = pthread_create(&jvm.thread, NULL, jvm_thread_main, NULL);
    if (rc != 0) {
        LOGE("pthread_create failed: %d", rc);
        atomic_store(&jvm.started, false);
    }
}

static void JNICALL glfw_make_current_impl(JNIEnv *env, jclass thiz, jlong window) {
    static bool logged_once = false;
    if (!logged_once) {
        logged_once = true;
        LOGI("glfwMakeContextCurrent on tid=%ld (window=0x%llx)",
             (long)pthread_self(), (long long)(unsigned long long)window);
    }
    pthread_mutex_lock(&egl_lock);
    // Surface gate: if SK reached GL bring-up while the app is backgrounded (e.g.
    // a Steam login finished before the user tabbed back), park here until
    // egl_bring_up signals egl_surface_ready, rather than starting up context-less.
    // pthread_cond_wait atomically drops egl_lock while parked, so the UI thread's
    // onSurfaceCreated/Changed -> egl_bring_up can run and wake us.
    while (gfx.surface == EGL_NO_SURFACE) {
        pthread_cond_wait(&egl_surface_ready, &egl_lock);
    }
    if (egl_make_current_on_caller_thread()) {
        gl4es_bring_up_once();
        // gl4es does a validity test, then tears the EGL context down... so like,
        // make sure we actually still have an EGL context to prevent render errors.
        egl_make_current_on_caller_thread();
        atomic_store(&gfx.surface_dirty, 0); // we just bound the current surface
        skgfx_start_once();
    }
    pthread_mutex_unlock(&egl_lock);
}

static jintArray JNICALL glfw_get_surface_size_impl(JNIEnv *env, jclass thiz) {
    jintArray arr = (*env)->NewIntArray(env, 2);
    if (!arr) return NULL;
    int w, h;
    believed_size(&w, &h);
    atomic_store(&told_size, ((uint64_t)(uint32_t)w << 32) | (uint32_t)h);
    jint dims[2] = { w, h };
    (*env)->SetIntArrayRegion(env, arr, 0, 2, dims);
    return arr;
}

static void JNICALL glfw_swap_buffers_impl(JNIEnv *env, jclass thiz, jlong window) {
    // Pick up a surface that changed while we were backgrounded (Android resume).
    render_thread_rebind_if_dirty();
    bool swapped = false;
    pthread_mutex_lock(&egl_lock);
    while (gfx.surface == EGL_NO_SURFACE) {
        pthread_cond_wait(&egl_surface_ready, &egl_lock);
        pthread_mutex_unlock(&egl_lock);
        render_thread_rebind_if_dirty();
        pthread_mutex_lock(&egl_lock);
    }
    if (gfx.display != EGL_NO_DISPLAY && gfx.surface != EGL_NO_SURFACE) {
        int sw = 0, sh = 0;
        bool sized = egl_surface_size(&sw, &sh);
        if (sized) skgfx_present(0, sw, sh);
        if (!eglSwapBuffers(gfx.display, gfx.surface)) {
            EGLint err = eglGetError();
            if (err != EGL_BAD_SURFACE) {
                LOGW("eglSwapBuffers: %s", egl_err_str(err));
            }
        } else {
            swapped = true;
        }
        if (sized) skgfx_after_swap(0, sw, sh);
    }
    pthread_mutex_unlock(&egl_lock);
    push_size_if_changed();

    // First successful frame: tell the ART boot overlay to dismiss. One-shot; the
    // overlay's own idempotency guard tolerates a stray repeat, but we gate here
    // anyway so we don't attach/call ART every frame for the rest of the session.
    static atomic_bool first_frame_signaled = ATOMIC_VAR_INIT(false);
    if (swapped && !atomic_exchange(&first_frame_signaled, true)) {
        LOGI("first frame swapped; signaling boot-overlay dismissal");
        art_render_ready();
    }
}

// Drain up to (out.length/4) event records into the caller's int[]. Returns the
// number of records written. Called from GLFW.glfwPollEvents on SK's main thread.
static jint JNICALL glfw_drain_input_impl(JNIEnv *env, jclass thiz, jintArray out) {
    if (!out) return 0;
    jsize cap = (*env)->GetArrayLength(env, out) / 4;
    if (cap <= 0) return 0;

    jint *elems = (*env)->GetIntArrayElements(env, out, NULL);
    if (!elems) return 0;

    int n = 0;
    pthread_mutex_lock(&input_q.lock);
    while (n < cap && input_q.head != input_q.tail) {
        int32_t *rec = input_q.buf[input_q.head];
        elems[n * 4 + 0] = rec[0];
        elems[n * 4 + 1] = rec[1];
        elems[n * 4 + 2] = rec[2];
        elems[n * 4 + 3] = rec[3];
        input_q.head = (input_q.head + 1) % INPUT_Q_CAP;
        n++;
    }
    pthread_mutex_unlock(&input_q.lock);

    (*env)->ReleaseIntArrayElements(env, out, elems, 0);
    return n;
}

static jboolean JNICALL glfw_gamepad_present_impl(JNIEnv *env, jclass thiz) {
    return gamepad_active() ? JNI_TRUE : JNI_FALSE;
}

// Copy current gamepad state into the caller's byte[15] / float[6]. Returns
// false (and touches nothing) if no gamepad is connected.
static jboolean JNICALL glfw_get_gamepad_state_impl(JNIEnv *env, jclass thiz,
                                                    jbyteArray outButtons, jfloatArray outAxes) {
    if (!gamepad_active() || !outButtons || !outAxes) return JNI_FALSE;
    int8_t btns[GP_BUTTONS];
    float  axes[GP_AXES];
    pthread_mutex_lock(&gamepad.lock);
    memcpy(btns, gamepad.buttons, sizeof btns);
    memcpy(axes, gamepad.axes,    sizeof axes);
    pthread_mutex_unlock(&gamepad.lock);
    (*env)->SetByteArrayRegion(env, outButtons, 0, GP_BUTTONS, (const jbyte *)btns);
    (*env)->SetFloatArrayRegion(env, outAxes,   0, GP_AXES,    axes);
    return JNI_TRUE;
}

// The game's cursor art (GLFW.glfwSetCursor in the shim), RGBA with a hotspot, on its way to NativeBridge in ART,
// which draws it. No pixels (width 0) means there is no cursor to draw. Runs on a HotSpot thread.
static void glfw_set_cursor_impl(JNIEnv *env, jclass clazz, jint w, jint h, jbyteArray rgba, jint hx, jint hy) {
    JNIEnv *art = art_env();
    if (!art || !g_nb_cls || !g_nb_cursor_image) return;
    jbyteArray out = NULL;
    if (w > 0 && h > 0 && rgba != NULL && (jlong)w * h <= 128 * 128) {
        jsize n = (*env)->GetArrayLength(env, rgba);
        if (n == w * h * 4) {
            jbyte *buf = (jbyte *)malloc((size_t)n);
            if (!buf) return;
            (*env)->GetByteArrayRegion(env, rgba, 0, n, buf);
            out = (*art)->NewByteArray(art, n);
            if (out) (*art)->SetByteArrayRegion(art, out, 0, n, buf);
            free(buf);
            if (!out) return;
        } else {
            w = h = 0;
        }
    } else {
        w = h = 0;
    }
    (*art)->CallStaticVoidMethod(art, g_nb_cls, g_nb_cursor_image, w, h, out, hx, hy);
    if ((*art)->ExceptionCheck(art)) (*art)->ExceptionClear(art);
    if (out) (*art)->DeleteLocalRef(art, out);
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_bootstrap_SkBootstrap_registerGlfwNatives(JNIEnv *env, jclass thiz,
                                                                  jclass glfwClass) {
    JNINativeMethod m[] = {
        { "nativeMakeContextCurrent", "(J)V",   (void *)glfw_make_current_impl },
        { "nativeSwapBuffers",        "(J)V",   (void *)glfw_swap_buffers_impl },
        { "nativeGetSurfaceSize",     "()[I",   (void *)glfw_get_surface_size_impl },
        { "nativeDrainInput",         "([I)I",  (void *)glfw_drain_input_impl },
        { "nativeGamepadPresent",     "()Z",    (void *)glfw_gamepad_present_impl },
        { "nativeGetGamepadState",    "([B[F)Z",(void *)glfw_get_gamepad_state_impl },
        { "nativeSetCursor",          "(II[BII)V", (void *)glfw_set_cursor_impl },
    };
    jint rc = (*env)->RegisterNatives(env, glfwClass, m, sizeof(m) / sizeof(m[0]));
    if (rc != 0) {
        LOGE("RegisterNatives on SK GLFW failed: rc=%d", rc);
    } else {
        LOGI("RegisterNatives on SK GLFW OK (%zu methods)", sizeof(m)/sizeof(m[0]));
    }
}

// --- JNI entries --------------------------------------------------------------

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onSurfaceCreated(JNIEnv *env, jobject thiz, jobject surface) {
    if (gfx.window) {
        ANativeWindow_release(gfx.window);
        gfx.window = NULL;
    }
    gfx.window = ANativeWindow_fromSurface(env, surface);
    if (!gfx.window) { LOGE("ANativeWindow_fromSurface returned NULL"); return; }
    LOGI("onSurfaceCreated (window stashed)");
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onSurfaceChanged(JNIEnv *env, jobject thiz,
                                                     jint width, jint height) {
    LOGI("onSurfaceChanged %dx%d", width, height);
    bool size_changed = (width != gfx.width || height != gfx.height);
    gfx.width = width;
    gfx.height = height;
    push_size_if_changed();

    // A live buffer-size change (resolution slider -> setFixedSize) must rebuild the
    // EGL surface so it matches the new geometry; otherwise SK renders its resized
    // viewport into the stale, larger surface and the frame lands in a corner.
    if (size_changed && gfx.surface != EGL_NO_SURFACE) {
        egl_release_surface_keep_window();
    }

    if (!egl_bring_up()) return;
}

// The graphics settings (render scale, sharpening, Sharp HUD). Takes effect at the next frame; the
// game is told its new size if that changes.
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_setGfxConfig(JNIEnv *env, jobject thiz, jboolean enabled,
                                                  jfloat scale, jfloat sharpen, jboolean hud,
                                                  jint native_width, jint native_height) {
    atomic_store(&native_w, native_width);
    atomic_store(&native_h, native_height);
    skgfx_set_config(enabled, scale, sharpen, hud);
    push_size_if_changed();
}

// The shader effects of the graphics pass: on or off. Set before setGfxConfig, which pushes the game's size.
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_setGfxFx(JNIEnv *env, jobject thiz, jboolean on) {
    skgfx_set_fx(on);
}

// Frames the game has presented, for the FPS counter.
JNIEXPORT jlong JNICALL
Java_com_skarm_launcher_NativeBridge_frameCount(JNIEnv *env, jobject thiz) {
    return (jlong)skgfx_frames();
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onSurfaceDestroyed(JNIEnv *env, jobject thiz) {
    LOGI("onSurfaceDestroyed");
    egl_release_surface();
}

// The saved web account, set before startJvm. Both or neither: a half login would only
// prefill the game's dialog with something wrong.
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_setWebLogin(JNIEnv *env, jobject thiz,
                                                 jstring user, jstring pass) {
    const char *u = (*env)->GetStringUTFChars(env, user, NULL);
    const char *p = (*env)->GetStringUTFChars(env, pass, NULL);
    if (u && p && u[0] && p[0] && strlen(u) < sizeof(jvm.web_user) && strlen(p) < sizeof(jvm.web_pass)) {
        snprintf(jvm.web_user, sizeof(jvm.web_user), "%s", u);
        snprintf(jvm.web_pass, sizeof(jvm.web_pass), "%s", p);
        LOGI("web login supplied");
    } else {
        LOGW("web login ignored (empty or too long)");
    }
    if (u) (*env)->ReleaseStringUTFChars(env, user, u);
    if (p) (*env)->ReleaseStringUTFChars(env, pass, p);
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_startJvm(JNIEnv *env, jobject thiz,
                                              jstring jreHome, jstring classpath,
                                              jstring libPath, jstring appFiles,
                                              jstring cacioDir, jstring frenchpressJar,
                                              jstring credFile, jstring binDir,
                                              jint screenWidth, jint screenHeight,
                                              jint maxHeapMb) {
    const char *home = (*env)->GetStringUTFChars(env, jreHome,   NULL);
    const char *cp   = (*env)->GetStringUTFChars(env, classpath, NULL);
    const char *lp   = (*env)->GetStringUTFChars(env, libPath,   NULL);
    const char *af   = (*env)->GetStringUTFChars(env, appFiles,  NULL);
    const char *cd   = (*env)->GetStringUTFChars(env, cacioDir,  NULL);
    const char *fj   = (*env)->GetStringUTFChars(env, frenchpressJar, NULL);
    const char *cf   = (*env)->GetStringUTFChars(env, credFile,  NULL);
    const char *bd   = (*env)->GetStringUTFChars(env, binDir,    NULL);
    LOGI("startJvm requested");
    LOGI("  jreHome     = %s", home);
    LOGI("  classpath   = %s", cp);
    LOGI("  libPath     = %s", lp);
    LOGI("  appFiles    = %s", af);
    LOGI("  cacioDir    = %s", cd);
    LOGI("  frenchpress = %s", fj);
    LOGI("  credFile    = %s", cf);
    LOGI("  binDir      = %s", bd);
    LOGI("  maxHeapMb   = %d", maxHeapMb);
    start_jvm_thread_once(home, cp, lp, af, cd, fj, cf, bd, screenWidth, screenHeight, maxHeapMb);
    (*env)->ReleaseStringUTFChars(env, jreHome,   home);
    (*env)->ReleaseStringUTFChars(env, classpath, cp);
    (*env)->ReleaseStringUTFChars(env, libPath,   lp);
    (*env)->ReleaseStringUTFChars(env, appFiles,  af);
    (*env)->ReleaseStringUTFChars(env, cacioDir,  cd);
    (*env)->ReleaseStringUTFChars(env, frenchpressJar, fj);
    (*env)->ReleaseStringUTFChars(env, credFile,  cf);
    (*env)->ReleaseStringUTFChars(env, binDir,    bd);
}

// Touch -> mouse. action: 0=down, 1=move, 2=up. x,y in framebuffer pixels
// (y-down, top-left origin), matching the EGL surface that SK renders into.
// We always emit a cursor move so the button callback (which reads
// glfwGetCursorPos) lands at the touch point, then the button on down/up.
#define TOUCH_DOWN 0
#define TOUCH_MOVE 1
#define TOUCH_UP   2
#define GLFW_MOUSE_BUTTON_LEFT 0
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onTouchEvent(JNIEnv *env, jobject thiz,
                                                  jint action, jint x, jint y, jint button) {
    input_push(EV_CURSOR_POS, x, y, 0);
    if (action == TOUCH_DOWN) {
        input_push(EV_MOUSE_BUTTON, button, 1 /*press*/, 0);
    } else if (action == TOUCH_UP) {
        input_push(EV_MOUSE_BUTTON, button, 0 /*release*/, 0);
    }
}

/// One notch of the wheel. SK reads discrete ticks, not pixels.
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onScroll(JNIEnv *env, jobject thiz, jint ticks) {
    if (ticks != 0) input_push(EV_SCROLL, ticks, 0, 0);
}

// --- gamepad: Android UI thread writes, SK main thread reads ------------------
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onGamepadConnected(JNIEnv *env, jobject thiz,
                                                        jboolean connected) {
    bool was_active = gamepad_active();
    atomic_store(&gamepad.present, connected ? true : false);
    if (connected && !was_active) {
        // Establish a clean resting state for the fresh pad. Without this the zero-init
        // axes leave both triggers reading 50% pressed (they rest at -1, not 0) until the
        // player physically pulls and releases each one.
        gamepad_reset_state();
    } else if (!gamepad_active()) {
        // Reset only once no source is left driving the pad, so toggling one source
        // doesn't wipe the other's held state.
        gamepad_reset_state();
    }
    LOGI("gamepad %s", connected ? "connected" : "disconnected");
}

// The on-screen touch controls act as a virtual controller: SK must treat the
// pad as connected while they're enabled, even with no physical pad attached.
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onVirtualGamepadConnected(JNIEnv *env, jobject thiz,
                                                               jboolean connected) {
    bool was_active = gamepad_active();
    atomic_store(&gamepad.virtual_present, connected ? true : false);
    if (connected && !was_active) {
        // Establish a clean resting state (triggers at -1) for the fresh pad.
        gamepad_reset_state();
    } else if (!gamepad_active()) {
        gamepad_reset_state();
    }
    LOGI("virtual gamepad %s", connected ? "enabled" : "disabled");
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onGamepadButton(JNIEnv *env, jobject thiz,
                                                     jint index, jboolean pressed) {
    if (index < 0 || index >= GP_BUTTONS) return;
    pthread_mutex_lock(&gamepad.lock);
    gamepad.buttons[index] = pressed ? 1 : 0;
    pthread_mutex_unlock(&gamepad.lock);
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onGamepadAxis(JNIEnv *env, jobject thiz,
                                                   jint index, jfloat value) {
    if (index < 0 || index >= GP_AXES) return;
    pthread_mutex_lock(&gamepad.lock);
    gamepad.axes[index] = value;
    pthread_mutex_unlock(&gamepad.lock);
}

// --- keyboard: GLFW key transitions + typed characters -----------------------
JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onKeyEvent(JNIEnv *env, jobject thiz,
                                                jint key, jint action, jint mods) {
    input_push(EV_KEY, key, action, mods);
}

JNIEXPORT void JNICALL
Java_com_skarm_launcher_NativeBridge_onCharInput(JNIEnv *env, jobject thiz, jint codepoint) {
    input_push(EV_CHAR, codepoint, 0, 0);
}
