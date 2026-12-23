// Bootstrap ABI: mvscottdev/steamclient-android, native/{steamhost.c,steamapi.cpp,
// steamclient_20260709.h}. Only for Valve's steam-androidarm64-20260709 build.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "bionic_steam.h"

#include <dlfcn.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <time.h>
#include <unistd.h>

static const uint32_t app_id = 2868840;

enum {
    OFF = 0, STARTING = 1, READY = 2,
    RUNTIME_FAILED = -1, LOGIN_FAILED = -2, PIPE_FAILED = -3,
    NOT_AUTHORIZED = -4, DISCONNECTED = -5, STOPPED = -6,
};

// One session per Godot process. Terminal states cannot be overwritten, even by
// a late nativeStart, a successful login or a bind in flight when nativeStop ran.
static atomic_int status = OFF;
static SteamGamePipe game;

__attribute__((visibility("default"))) int sts2_steam_status(void) {
    return atomic_load(&status);
}

static bool advance(int from, int to) {
    return atomic_compare_exchange_strong(&status, &from, to);
}

static void finish(int reason) {
    int current = sts2_steam_status();
    while (current >= OFF && !atomic_compare_exchange_weak(&status, &current, reason)) {
        // A nonterminal transition may have raced the stop request.
    }
}

// Single-use JNI transfer, owned by the worker once pthread_create succeeds.
typedef struct {
    uint64_t steam_id;
    char *account;
    char *token;
    size_t credential_bytes;
    char lib_dir[];
} Launch;

static void discard_launch(Launch *launch) {
    volatile char *bytes = launch->account;
    for (size_t i = 0; i < launch->credential_bytes; ++i) bytes[i] = 0;
    free(launch);
}

typedef struct {
    void *(*create_interface)(const char *, int *);
    int32_t (*create_pipe)(void);
    int32_t (*connect_user)(int32_t);
    int32_t pipe;
    void *user;
    void *friends;
    void *apps;
    bool connected;
} Host;

// AArch64 C++ ABI: explicit this, CSteamID passed/returned as one 64-bit word.
#define METHOD(obj, index, type) ((type)(*(void ***)(obj))[index])
typedef void *(*EngineGetter)(void *, int32_t, int32_t);
typedef void *(*SteamGetter)(void *, int32_t, int32_t, const char *);
typedef void *(*UtilsGetter)(void *, int32_t, const char *);

enum {
    // CLIENTENGINE_INTERFACE_VERSION005 and its private interfaces, 20260709 only.
    ENGINE_USER = 8, ENGINE_FRIENDS = 13, ENGINE_APPS = 17,
    USER_LOG_ON = 1, USER_LOG_OFF = 3, USER_LOGGED_ON = 4,
    USER_SET_LOGIN_INFORMATION = 54, USER_SET_LOGIN_TOKEN = 56, USER_UPDATE_TICKET = 69,
    FRIENDS_SET_PERSONA_STATE = 5, APPS_REQUEST_INFO = 7,
    // Public SDK: SteamClient017, SteamUser019, SteamUtils009 and ISteamApps008.
    CLIENT_USER = 5, CLIENT_UTILS = 9, CLIENT_APPS = 15,
    STEAM_LOGGED_ON = 1, STEAM_ID = 2, STEAM_APP_ID = 9, STEAM_SUBSCRIBED_APP = 6,
    SERVERS_CONNECTED = 101, CONNECT_FAILURE = 102, SERVERS_DISCONNECTED = 103, SHUTDOWN = 704,
};

static bool set_endpoint(const char *name, const char *address) {
    char per_process[64];
    snprintf(per_process, sizeof per_process, "%s_%d", name, getpid());
    return setenv(name, address, 1) == 0 && setenv(per_process, address, 1) == 0;
}

static bool configure_environment(void) {
    // Java supplies HOME, STEAM_SSL_CERT_FILE and Android's steam_appid.txt.
    char id[11];
    snprintf(id, sizeof id, "%u", app_id);
    return set_endpoint("Steam3Master", "127.0.0.1:57343") &&
           set_endpoint("SteamClientService", "127.0.0.1:57344") &&
           setenv("SteamAppId", id, 1) == 0 && setenv("SteamGameId", id, 1) == 0;
}

static void *load_library(const char *dir, const char *name) {
    // Only absolute paths in the directory whose five files Java verified by SHA-256.
    char path[PATH_MAX];
    int length = snprintf(path, sizeof path, "%s/%s", dir, name);
    if (length < 0 || (size_t) length >= sizeof path || sts2_steam_status() != STARTING) return NULL;
    return dlopen(path, RTLD_NOW | RTLD_GLOBAL);
}

static uintptr_t pinned_base(void *symbol, uintptr_t offset) {
    Dl_info image;
    if (!symbol || !dladdr(symbol, &image)) return 0;
    uintptr_t base = (uintptr_t) image.dli_fbase;
    return (uintptr_t) symbol - base == offset ? base : 0;
}

static bool init_service_ipc(void *service) {
    // steamservice.so 20260709: the first BL in SteamService_StartThread
    // (+0x22f0a4) targets InitIPC (+0x2189fc). Never start the service itself.
    void *get_server = dlsym(service, "SteamService_GetIPCServer");
    uintptr_t base = pinned_base(get_server, 0x22f070);
    if (!base) return false;
    typedef bool (*InitIPC)(void *, const char *, bool, bool, bool);
    InitIPC init = (InitIPC) (base + 0x2189fc);
    void *server = ((void *(*)(void)) get_server)();
    return server && init(server, "SteamClientService", false, false, true);
}

static int prepare_client(Host *host, const char *dir) {
    if (sts2_steam_status() != STARTING) return STOPPED;
    if (dir[0] != '/' || !configure_environment() ||
        !load_library(dir, "libtier0_s.so") || !load_library(dir, "libvstdlib_s.so") ||
        !load_library(dir, "libsteamnetworkingsockets.so")) return RUNTIME_FAILED;
    void *service = load_library(dir, "steamservice.so");
    if (!service || !init_service_ipc(service)) return RUNTIME_FAILED;
    void *client = load_library(dir, "libsteamclient.so");
    if (!client) return RUNTIME_FAILED;
    void *create = dlsym(client, "CreateInterface");
    if (!pinned_base(create, 0x1a75648)) return RUNTIME_FAILED;
    host->create_interface = create;
    int32_t (*create_global)(int32_t *) = dlsym(client, "Steam_CreateGlobalUser");
    host->create_pipe = dlsym(client, "Steam_CreateSteamPipe");
    host->connect_user = dlsym(client, "Steam_ConnectToGlobalUser");
    game.get_callback = dlsym(client, "Steam_BGetCallback");
    game.free_callback = dlsym(client, "Steam_FreeLastCallback");
    game.get_result = dlsym(client, "Steam_GetAPICallResult");
    if (!create_global || !host->create_pipe || !host->connect_user || !game.get_callback ||
        !game.free_callback || !game.get_result) return RUNTIME_FAILED;

    if (sts2_steam_status() != STARTING) return STOPPED;
    void *engine = host->create_interface("CLIENTENGINE_INTERFACE_VERSION005", NULL);
    if (!engine) return PIPE_FAILED;
    int32_t user = create_global(&host->pipe);
    if (!user || !host->pipe) return PIPE_FAILED;
    host->user = METHOD(engine, ENGINE_USER, EngineGetter)(engine, user, host->pipe);
    host->friends = METHOD(engine, ENGINE_FRIENDS, EngineGetter)(engine, user, host->pipe);
    host->apps = METHOD(engine, ENGINE_APPS, EngineGetter)(engine, user, host->pipe);
    return host->user && host->friends ? 0 : PIPE_FAILED;
}

static int log_on(Host *host, const Launch *launch) {
    // Use only this session's token. Never ask the client to remember credentials.
    if (sts2_steam_status() != STARTING) return STOPPED;
    METHOD(host->user, USER_SET_LOGIN_INFORMATION, void (*)(void *, const char *, const char *, bool))(
            host->user, launch->account, "", false);
    if (sts2_steam_status() != STARTING) return STOPPED;
    METHOD(host->user, USER_SET_LOGIN_TOKEN, void (*)(void *, const char *, const char *))(
            host->user, launch->token, launch->account);
    if (sts2_steam_status() != STARTING) return STOPPED;
    METHOD(host->user, USER_LOG_ON, int (*)(void *, uint64_t))(host->user, launch->steam_id);
    return 0;
}

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t) t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void pause_ms(long ms) {
    struct timespec interval = {.tv_nsec = ms * 1000000};
    nanosleep(&interval, NULL);
}

static bool logged_on(const Host *host) {
    return METHOD(host->user, USER_LOGGED_ON, bool (*)(void *))(host->user);
}

// The game's callback queue belongs exclusively to the Steamworks bridge. Bound
// each batch so a busy global queue cannot starve cancellation or deadlines.
static int poll_global(Host *host) {
    SteamCallback message;
    for (int i = 0; i < 64 && sts2_steam_status() > OFF; ++i) {
        if (!game.get_callback(host->pipe, &message)) break;
        game.free_callback(host->pipe);
        switch (message.id) {
            case SERVERS_CONNECTED:
                host->connected = true;
                break;
            case CONNECT_FAILURE:
            case SERVERS_DISCONNECTED:
                return host->connected ? DISCONNECTED : LOGIN_FAILED;
            case SHUTDOWN:
                return STOPPED;
        }
    }
    return sts2_steam_status() > OFF ? 0 : STOPPED;
}

static int wait_for_login(Host *host) {
    int64_t deadline = now_ms() + 45000;
    while (now_ms() < deadline) {
        int error = poll_global(host);
        if (error) return error;
        if (host->connected && logged_on(host)) return 0;
        pause_ms(25);
    }
    return LOGIN_FAILED;
}

static int connect_game(Host *host) {
    if (host->apps) {
        METHOD(host->apps, APPS_REQUEST_INFO, bool (*)(void *, const uint32_t *, int))(
                host->apps, &app_id, 1);
    }
    game.pipe = host->create_pipe();
    if (!game.pipe || game.pipe == host->pipe) return PIPE_FAILED;

    // A freshly logged-in global user is not immediately attachable to a second pipe.
    int64_t deadline = now_ms() + 15000;
    while (now_ms() < deadline) {
        int error = poll_global(host);
        if (error) return error;
        if (!logged_on(host)) return DISCONNECTED;
        game.user = host->connect_user(game.pipe);
        if (game.user) {
            game.client = host->create_interface("SteamClient017", NULL);
            return game.client ? 0 : PIPE_FAILED;
        }
        pause_ms(100);
    }
    return PIPE_FAILED;
}

static int authorize_game(Host *host, uint64_t expected_id) {
    void *client = game.client;
    void *user = METHOD(client, CLIENT_USER, SteamGetter)(client, game.user, game.pipe, "SteamUser019");
    void *utils = METHOD(client, CLIENT_UTILS, UtilsGetter)(client, game.pipe, "SteamUtils009");
    void *apps = METHOD(client, CLIENT_APPS, SteamGetter)(
            client, game.user, game.pipe, "STEAMAPPS_INTERFACE_VERSION008");
    if (!user || !utils || !apps) return PIPE_FAILED;

    // App data and the license list can arrive after the connection callback.
    // Requesting a ticket is NOT evidence of ownership; require the public query.
    bool requested = false;
    int64_t deadline = now_ms() + 10000;
    while (now_ms() < deadline) {
        int error = poll_global(host);
        if (error) return error;
        if (!METHOD(user, STEAM_LOGGED_ON, bool (*)(void *))(user)) return DISCONNECTED;
        if (METHOD(user, STEAM_ID, uint64_t (*)(void *))(user) != expected_id ||
            METHOD(utils, STEAM_APP_ID, uint32_t (*)(void *))(utils) != app_id) return NOT_AUTHORIZED;
        if (METHOD(apps, STEAM_SUBSCRIBED_APP, bool (*)(void *, uint32_t))(apps, app_id)) return 0;
        if (!requested) {
            METHOD(host->user, USER_UPDATE_TICKET, bool (*)(void *, uint32_t, bool))(
                    host->user, app_id, false);
            requested = true;
        }
        pause_ms(100);
    }
    return NOT_AUTHORIZED;
}

static int serve_game(Host *host) {
    if (sts2_steam_status() != STARTING) return STOPPED;
    if (sts2_bind_steam_api(&game) != 0) return PIPE_FAILED;
    int error = poll_global(host);
    if (error) return error;
    if (!logged_on(host)) return DISCONNECTED;
    // A headless login has no desktop friends UI to go online and receive lobby presence.
    METHOD(host->friends, FRIENDS_SET_PERSONA_STATE, void (*)(void *, int))(host->friends, 1);
    if (!advance(STARTING, READY)) return STOPPED;
    (void)sts2_steam_publish_presence();

    int64_t next_check = now_ms() + 1000;
    while (sts2_steam_status() == READY) {
        pause_ms(50);
        error = poll_global(host);
        if (error) return error;
        int64_t now = now_ms();
        if (now >= next_check) {
            if (!logged_on(host)) return DISCONNECTED;
            next_check = now + 1000;
        }
    }
    return STOPPED;
}

static void *login_worker(void *arg) {
    Launch *launch = arg;
    uint64_t steam_id = launch->steam_id;
    Host host = {0};
    int result = prepare_client(&host, launch->lib_dir);
    if (!result) result = log_on(&host, launch);
    discard_launch(launch);
    if (!result) result = wait_for_login(&host);
    if (!result) result = connect_game(&host);
    if (!result) result = authorize_game(&host, steam_id);
    if (!result) result = serve_game(&host);
    sts2_steam_clear_presence();
    finish(result);
    // LogOff also cancels an outstanding LogOn. Never unload the client or
    // release pipes/interfaces underneath a game thread still returning from it.
    if (host.user) METHOD(host.user, USER_LOG_OFF, void (*)(void *))(host.user);
    return NULL;
}

static bool copy_string(JNIEnv *env, jstring source, char *dest, jsize bytes) {
    (*env)->GetStringUTFRegion(env, source, 0, (*env)->GetStringLength(env, source), dest);
    dest[bytes] = '\0';
    return !(*env)->ExceptionCheck(env);
}

static bool start_worker(Launch *launch) {
    pthread_t thread;
    pthread_attr_t attr;
    if (pthread_attr_init(&attr) != 0) return false;
    bool started = pthread_attr_setstacksize(&attr, 4 * 1024 * 1024) == 0 &&
                   pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED) == 0 &&
                   pthread_create(&thread, &attr, login_worker, launch) == 0;
    pthread_attr_destroy(&attr);
    return started;
}

JNIEXPORT void JNICALL Java_com_godot_game_BionicSteam_nativeStart(
        JNIEnv *env, jclass clazz, jstring lib_dir, jstring account, jstring refresh_token, jlong steam_id) {
    (void) clazz;
    if (!advance(OFF, STARTING)) return;
    jsize dir_len = lib_dir ? (*env)->GetStringUTFLength(env, lib_dir) : 0;
    if (dir_len <= 0 || dir_len >= PATH_MAX) {
        finish(RUNTIME_FAILED);
        return;
    }
    jsize name_len = account ? (*env)->GetStringUTFLength(env, account) : 0;
    jsize token_len = refresh_token ? (*env)->GetStringUTFLength(env, refresh_token) : 0;
    if (steam_id <= 0 || name_len <= 0 || token_len <= 0) {
        finish(NOT_AUTHORIZED);
        return;
    }
    size_t credentials = (size_t) name_len + (size_t) token_len + 2;
    Launch *launch = malloc(sizeof *launch + (size_t) dir_len + 1 + credentials);
    if (!launch) {
        finish(RUNTIME_FAILED);
        return;
    }
    launch->steam_id = (uint64_t) steam_id;
    launch->account = launch->lib_dir + dir_len + 1;
    launch->token = launch->account + name_len + 1;
    launch->credential_bytes = credentials;
    if (!copy_string(env, lib_dir, launch->lib_dir, dir_len) ||
        !copy_string(env, account, launch->account, name_len) ||
        !copy_string(env, refresh_token, launch->token, token_len) ||
        sts2_steam_status() != STARTING || !start_worker(launch)) {
        discard_launch(launch);
        finish(RUNTIME_FAILED);
    }
}

JNIEXPORT jint JNICALL Java_com_godot_game_BionicSteam_nativeStatus(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return sts2_steam_status();
}

void sts2_steam_stop(void) {
    finish(STOPPED);
}

JNIEXPORT void JNICALL Java_com_godot_game_BionicSteam_nativeStop(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    sts2_steam_stop();
}
