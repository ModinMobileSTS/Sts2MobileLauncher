#pragma once

#include <stdbool.h>
#include <stdint.h>

// Process-wide, published only after the game pipe is bound to the authorized user/app.
typedef struct {
    int32_t user;
    int32_t id;
    void *param;
    int32_t size;
} SteamCallback;

typedef struct {
    int32_t pipe;
    int32_t user;
    void *client;  // SteamClient017
    bool (*get_callback)(int32_t, SteamCallback *);
    void (*free_callback)(int32_t);
    bool (*get_result)(int32_t, uint64_t, void *, int, int, bool *);
} SteamGamePipe;

// Implemented by the game API bridge. Nonzero rejects missing interfaces.
int sts2_bind_steam_api(const SteamGamePipe *game);
// 0 off, 1 pending, 2 ready, negative terminal error. Nonblocking.
int sts2_steam_status(void);

// Publish/clear the app-level rich-presence status after the authorized game pipe is ready.
// These functions operate only on the verified SteamFriends interface.
int sts2_steam_publish_presence(void);
void sts2_steam_clear_presence(void);

// Steamworks.NET manual-dispatch entrypoints used by the managed callback dispatcher.
bool SteamAPI_ManualDispatch_GetNextCallback(int pipe, SteamCallback *msg);
void SteamAPI_ManualDispatch_FreeLastCallback(int pipe);
