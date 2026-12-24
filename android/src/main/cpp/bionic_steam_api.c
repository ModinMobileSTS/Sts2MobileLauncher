// Narrow Steamworks.NET multiplayer ABI, not a general desktop steam_api replacement.
// The game pipe and all callbacks below have one consumer: the Godot main thread.
#include "bionic_steam.h"
#include <stddef.h>
#include <string.h>
#include <time.h>

#ifdef __ANDROID__
#include <android/log.h>
#define INFO(...) __android_log_print(ANDROID_LOG_INFO, "Sts2Steam", __VA_ARGS__)
#else
#include <stdio.h>
#define INFO(...) fprintf(stderr, __VA_ARGS__)
#endif

// SteamClient017, SteamUser023, SteamFriends017, SteamMatchMaking009,
// SteamNetworkingSockets012 and SteamNetworkingUtils004. ARM64 CSteamID is a
// trivial uint64_t aggregate. Never use a slot against a different interface.
#define SLOT(obj, index, type, ...) ((type (*)(void *, ##__VA_ARGS__))(*(void ***)(obj))[index])

typedef struct {
    void *client, *user, *friends, *matchmaking, *sockets;
} MultiplayerInterfaces;
static MultiplayerInterfaces api;
static SteamGamePipe game;
static void *net_utils;

int sts2_bind_steam_api(const SteamGamePipe *source) {
    void *client = source->client;
    int user = source->user, pipe = source->pipe;
    typedef void *(*Lookup)(void *, int, int, const char *);
    Lookup generic = SLOT(client, 12, void *, int, int, const char *);
    MultiplayerInterfaces found = {
        client,
        SLOT(client, 5, void *, int, int, const char *)(client, user, pipe, "SteamUser023"),
        SLOT(client, 8, void *, int, int, const char *)(client, user, pipe, "SteamFriends017"),
        SLOT(client, 10, void *, int, int, const char *)(client, user, pipe, "SteamMatchMaking009"),
        generic(client, user, pipe, "SteamNetworkingSockets012")
    };
    net_utils = generic(client, user, pipe, "SteamNetworkingUtils004");
    if (!found.user || !found.friends || !found.matchmaking || !found.sockets || !net_utils) return -1;
    game = *source;
    api = found;
    return 0;
}

int sts2_steam_interfaces(MultiplayerInterfaces *out) {
    if (sts2_steam_status() != 2) return 0;
    *out = api;
    return 1;
}

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

enum {
    LOBBY_ENTER = 504,
    LOBBY_CREATED = 513,
    GAME_LOBBY_JOIN_REQUESTED = 333,
    GAME_RICH_PRESENCE_JOIN_REQUESTED = 337,
    CALL_COMPLETED = 703,
    CONNECTION_CHANGED = 1221
};
typedef struct { uint64_t handle; int id; uint32_t bytes; } Completion;
static struct {
    uint64_t handle;
    int id;
    int64_t deadline;
    bool abandoned;
} pending;
static int failure, auth, relay;
static int64_t next_check;
static int callbacks_left;

// After native login the certificate can still be pending. A relay ping is
// diagnostic: a direct authenticated connection does not require a relay.
int sts2_steam_network_status(void) {
    if (failure) return failure;
    if (pending.handle) return 2;
    return auth == 100 ? 1 : 0;
}

int SteamAPI_GetHSteamPipe(void) { return game.pipe; }

void SteamAPI_ManualDispatch_Init(void) {
    SLOT(net_utils, 7, bool, float)(net_utils, 1e10f); // InitRelayNetworkAccess
    auth = SLOT(api.sockets, 22, int)(api.sockets); // InitAuthentication
    INFO("SNS initial authentication=%d", auth);
}

void SteamAPI_ManualDispatch_RunFrame(int pipe) {
    if (pipe != game.pipe) return;
    SLOT(api.client, 19, void)(api.client); // SteamClient017::RunFrame before draining the game pipe
    callbacks_left = 128;
    int64_t now = now_ms();
    if (pending.handle && now >= pending.deadline) failure = -4;
    if (now < next_check) return;
    next_check = now + 1000;
    int current = SLOT(api.sockets, 23, int, void *)(api.sockets, NULL);
    int route = SLOT(net_utils, 1, int, void *)(net_utils, NULL);
    if (auth != current || relay != route) {
        auth = current;
        relay = route;
        INFO("SNS authentication=%d relay=%d", auth, relay);
    }
    if (auth == -101 || auth == -102) failure = -3; // Failed or CannotTry
}

static uint64_t begin_lobby_call(uint64_t handle, int id) {
    if (!handle) failure = -2;
    pending.handle = handle;
    pending.id = id;
    pending.deadline = now_ms() + 30000;
    pending.abandoned = false;
    return handle;
}

uint64_t SteamAPI_ISteamMatchmaking_CreateLobby(void *self, int type, int capacity) {
    return begin_lobby_call(SLOT(self, 13, uint64_t, int, int)(self, type, capacity), LOBBY_CREATED);
}
uint64_t SteamAPI_ISteamMatchmaking_JoinLobby(void *self, uint64_t id) {
    return begin_lobby_call(SLOT(self, 14, uint64_t, uint64_t)(self, id), LOBBY_ENTER);
}
void SteamAPI_ISteamMatchmaking_LeaveLobby(void *self, uint64_t id) {
    SLOT(self, 15, void, uint64_t)(self, id);
}
int SteamAPI_ISteamMatchmaking_GetNumLobbyMembers(void *self, uint64_t id) {
    return SLOT(self, 17, int, uint64_t)(self, id);
}
uint64_t SteamAPI_ISteamMatchmaking_GetLobbyMemberByIndex(void *self, uint64_t id, int index) {
    return SLOT(self, 18, uint64_t, uint64_t, int)(self, id, index);
}
bool SteamAPI_ISteamMatchmaking_SetLobbyType(void *self, uint64_t id, int type) {
    return SLOT(self, 33, bool, uint64_t, int)(self, id, type);
}
uint64_t SteamAPI_ISteamMatchmaking_GetLobbyOwner(void *self, uint64_t id) {
    return SLOT(self, 35, uint64_t, uint64_t)(self, id);
}

// The original join flow unregisters its call result on Back. The Steam call
// itself is not cancellable; drain its completion and leave any late lobby.
void sts2_steam_abandon_join(void) {
    if (pending.id == LOBBY_ENTER && pending.handle) pending.abandoned = true;
}

// Steamworks.NET in the Windows payload uses pack(8). The client can report
// pack(4) callbacks. Adapt the two lobby results and SNS status by exact size,
// including the allocation size advertised to the managed dispatcher.
static Completion completion;
static uint32_t result_bytes;
static _Alignas(8) unsigned char connection[712];

bool SteamAPI_ManualDispatch_GetAPICallResult(int pipe, uint64_t handle, void *out, int bytes, int id, bool *failed) {
    if (pipe != game.pipe || handle != pending.handle || id != pending.id || bytes != (int)completion.bytes) return false;
    pending.handle = 0;
    memset(out, 0, bytes);
    if (!game.get_result(pipe, handle, out, (int)result_bytes, id, failed)) {
        failure = -1;
        return false;
    }
    if (id == LOBBY_CREATED && result_bytes == 12) {
        memmove((char *)out + 8, (char *)out + 4, 8);
        memset((char *)out + 4, 0, 4);
    }
    INFO("Steam lobby result callback=%d io_error=%d", id, *failed);
    return true;
}

static bool forward_completion(SteamCallback *msg) {
    if (!pending.handle) return false;
    if (!msg->param || msg->size != sizeof(Completion)) {
        failure = -1;
        return false;
    }
    memcpy(&completion, msg->param, sizeof completion);
    if (completion.handle != pending.handle) return false;
    int id = pending.id;
    result_bytes = completion.bytes;
    completion.bytes = id == LOBBY_CREATED ? 16 : 24;
    if (completion.id != id || (result_bytes != completion.bytes && result_bytes + 4 != completion.bytes)) {
        failure = -1;
        return false;
    }
    if (pending.abandoned) {
        struct { uint64_t lobby; uint32_t permissions, locked, response, padding; } result;
        bool failed = false;
        if (SteamAPI_ManualDispatch_GetAPICallResult(game.pipe, completion.handle, &result, sizeof result, id, &failed)
                && !failed && result.response == 1)
            SteamAPI_ISteamMatchmaking_LeaveLobby(api.matchmaking, result.lobby);
        return false;
    }
    msg->param = &completion;
    return true;
}

static bool forward_connection(SteamCallback *msg) {
    if (!msg->param || (msg->size != 704 && msg->size != 712)) {
        failure = -1;
        return false;
    }
    if (msg->size == 704) {
        memcpy(connection, msg->param, 4);
        memcpy(connection + 8, (char *)msg->param + 4, 700);
        msg->param = connection;
        msg->size = sizeof connection;
    }
    int state, reason;
    memcpy(&state, (char *)msg->param + 184, 4);
    memcpy(&reason, (char *)msg->param + 188, 4);
    INFO("SNS connection state=%d reason=%d", state, reason);
    return true;
}

static bool forward_join_request(SteamCallback *msg) {
    // Steamworks.NET uses the same sizes for the large and small callback packs here:
    // two CSteamID values for lobby joins, or one CSteamID plus a 256-byte connect string.
    int expected = msg->id == GAME_LOBBY_JOIN_REQUESTED ? 16 : 264;
    if (!msg->param || msg->size != expected) {
        failure = -1;
        return false;
    }
    INFO("Steam join request callback=%d bytes=%d", msg->id, msg->size);
    return true;
}

bool SteamAPI_ManualDispatch_GetNextCallback(int pipe, SteamCallback *msg) {
    if (pipe != game.pipe) return false;
    while (callbacks_left > 0 && game.get_callback(pipe, msg)) {
        --callbacks_left;
        if ((msg->id == CALL_COMPLETED && forward_completion(msg)) ||
            (msg->id == CONNECTION_CHANGED && forward_connection(msg)) ||
            ((msg->id == GAME_LOBBY_JOIN_REQUESTED || msg->id == GAME_RICH_PRESENCE_JOIN_REQUESTED) &&
             forward_join_request(msg))) return true;
        game.free_callback(pipe);
    }
    return false;
}
void SteamAPI_ManualDispatch_FreeLastCallback(int pipe) {
    if (pipe == game.pipe) game.free_callback(pipe);
}

uint64_t SteamAPI_ISteamUser_GetSteamID(void *self) { return SLOT(self, 2, uint64_t)(self); }
const char *SteamAPI_ISteamFriends_GetPersonaName(void *self) { return SLOT(self, 0, const char *)(self); }
int SteamAPI_ISteamFriends_GetFriendCount(void *self, int flags) { return SLOT(self, 3, int, int)(self, flags); }
uint64_t SteamAPI_ISteamFriends_GetFriendByIndex(void *self, int index, int flags) {
    return SLOT(self, 4, uint64_t, int, int)(self, index, flags);
}
const char *SteamAPI_ISteamFriends_GetFriendPersonaName(void *self, uint64_t id) {
    return SLOT(self, 7, const char *, uint64_t)(self, id);
}
bool SteamAPI_ISteamFriends_GetFriendGamePlayed(void *self, uint64_t id, void *out) {
    return SLOT(self, 8, bool, uint64_t, void *)(self, id, out);
}
bool SteamAPI_ISteamFriends_SetRichPresence(void *self, const char *key, const char *value) {
    return SLOT(self, 43, bool, const char *, const char *)(self, key, value);
}
void SteamAPI_ISteamFriends_ClearRichPresence(void *self) { SLOT(self, 44, void)(self); }

int sts2_steam_publish_presence(void) {
    if (sts2_steam_status() != 2 || !api.friends) return 0;
    return SteamAPI_ISteamFriends_SetRichPresence(
            api.friends, "status", "Playing Slay the Spire 2 on Android") ? 1 : 0;
}

void sts2_steam_clear_presence(void) {
    if (!api.friends) return;
    SteamAPI_ISteamFriends_SetRichPresence(api.friends, "status", "");
}

typedef struct { int type, size; uint64_t id; uint8_t reserved[120]; } Identity;
_Static_assert(sizeof(Identity) == 136, "SteamNetworkingIdentity ABI");
void SteamAPI_SteamNetworkingIdentity_SetSteamID64(Identity *net, uint64_t id) {
    *net = (Identity){ .type = 16, .size = 8, .id = id };
}
uint64_t SteamAPI_SteamNetworkingIdentity_GetSteamID64(const Identity *net) {
    return net->type == 16 && net->size == 8 ? net->id : 0;
}
void SteamAPI_SteamNetworkingIdentity_SetSteamID(Identity *net, uint64_t id) {
    SteamAPI_SteamNetworkingIdentity_SetSteamID64(net, id);
}
uint64_t SteamAPI_SteamNetworkingIdentity_GetSteamID(const Identity *net) {
    return SteamAPI_SteamNetworkingIdentity_GetSteamID64(net);
}

uint32_t SteamAPI_ISteamNetworkingSockets_CreateListenSocketP2P(void *self, int port, int count, const void *options) {
    uint32_t handle = SLOT(self, 2, uint32_t, int, int, const void *)(self, port, count, options);
    if (!handle) failure = -2;
    return handle;
}
uint32_t SteamAPI_ISteamNetworkingSockets_ConnectP2P(void *self, const Identity *id, int port, int count, const void *options) {
    uint32_t handle = SLOT(self, 3, uint32_t, const Identity *, int, int, const void *)(self, id, port, count, options);
    if (!handle) failure = -2;
    return handle;
}
int SteamAPI_ISteamNetworkingSockets_AcceptConnection(void *self, uint32_t conn) {
    return SLOT(self, 4, int, uint32_t)(self, conn);
}
bool SteamAPI_ISteamNetworkingSockets_CloseConnection(void *self, uint32_t conn, int reason, const char *debug, bool linger) {
    return SLOT(self, 5, bool, uint32_t, int, const char *, bool)(self, conn, reason, debug, linger);
}
bool SteamAPI_ISteamNetworkingSockets_CloseListenSocket(void *self, uint32_t socket) {
    return SLOT(self, 6, bool, uint32_t)(self, socket);
}
int SteamAPI_ISteamNetworkingSockets_SendMessageToConnection(void *self, uint32_t conn, const void *data,
        uint32_t bytes, int flags, int64_t *number) {
    return SLOT(self, 11, int, uint32_t, const void *, uint32_t, int, int64_t *)(self, conn, data, bytes, flags, number);
}
int SteamAPI_ISteamNetworkingSockets_ReceiveMessagesOnConnection(void *self, uint32_t conn, void **out, int max) {
    return SLOT(self, 14, int, uint32_t, void **, int)(self, conn, out, max);
}

typedef struct Message {
    void *data;
    int size;
    uint32_t connection;
    Identity peer;
    int64_t user_data, timestamp, number;
    void (*free_data)(struct Message *);
    void (*release)(struct Message *);
} Message;
_Static_assert(offsetof(Message, release) == 184, "SteamNetworkingMessage_t release ABI");
void SteamAPI_SteamNetworkingMessage_t_Release(Message *message) { message->release(message); }
