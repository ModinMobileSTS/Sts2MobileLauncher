// Offline ABI fixture. Only the SDK-side interfaces are synthetic. Exercise the
// production manual dispatcher and the original game's own serialization on both sides.
#include "bionic_steam.h"
#include <assert.h>
#include <stdlib.h>
#include <string.h>

static const uint64_t local = 76561198000000001ULL, peer = 76561198000000002ULL;
static const uint64_t lobby = 0x0180000100000007ULL;
static int entered, accepted, released, sent, left, holding, frames;
static struct { uint64_t handle; int id, size; } completion;
static int next_id;
static int presence_set, presence_clear;
static unsigned char status[712];
static int status_size;
static unsigned char join_data[264];
static int join_size;
static unsigned char wire[1024];
static int wire_size;
static bool incoming;

static uint64_t get_id(void *self) { return local; }
static int count(void *self, int flags) { return 1; }
static uint64_t by_index(void *self, int index, int flags) { assert(index == 0); return peer; }
static const char *friend_name(void *self, uint64_t id) { assert(id == peer); return "Peer"; }
static bool game_played(void *self, uint64_t id, uint64_t *out) {
    assert(id == peer);
    out[0] = 2868840; out[1] = 0; out[2] = lobby;
    return true;
}
static bool set_presence(void *self, const char *key, const char *value) {
    assert(!strcmp(key, "status"));
    if (value && value[0]) presence_set++; else presence_clear++;
    return true;
}
static uint64_t match(int id, int size) {
    assert(!next_id);
    next_id = 703;
    completion.id = id;
    completion.size = size;
    return ++completion.handle;
}
static uint64_t create(void *self, int type, int players) {
    assert(type == 1 && players == 4);
    return match(513, 12); // Linux pack(4) LobbyCreated_t
}
static uint64_t join(void *self, uint64_t id) { assert(id == lobby); return match(504, 20); }
static void leave(void *self, uint64_t id) { assert(id == lobby); left++; }
static uint64_t owner(void *self, uint64_t id) { assert(id == lobby); return peer; }
static int members(void *self, uint64_t id) { assert(id == lobby); return 1; }
static uint64_t member(void *self, uint64_t id, int index) { assert(!index); return owner(self, id); }
static bool result(int pipe, uint64_t handle, void *out, int bytes, int id, bool *failed) {
    assert(pipe == 7 && holding && handle == completion.handle && id == completion.id && bytes == completion.size);
    *failed = false;
    int ok = 1;
    if (id == 513) {
        memcpy(out, &ok, 4);
        memcpy((char *)out + 4, &lobby, 8);
    } else {
        memcpy(out, &lobby, 8);
        memcpy((char *)out + 16, &ok, 4);
        entered++;
    }
    return true;
}
static void frame(void *self) { frames++; }
static bool get_callback(int pipe, SteamCallback *msg) {
    assert(pipe == 7 && !holding && frames);
    if (!next_id) return false;
    if (next_id == 333 || next_id == 337)
        *msg = (SteamCallback){1, next_id, join_data, join_size};
    else {
        *msg = (SteamCallback){1, next_id, &completion, sizeof completion};
        if (next_id == 1221) { msg->param = status; msg->size = status_size; }
    }
    next_id = 0;
    holding = 1;
    return true;
}
static void free_callback(int pipe) { assert(pipe == 7 && holding); holding = 0; }
void queue_join(int id) {
    assert((id == 333 || id == 337) && !next_id && !holding);
    memset(join_data, 0, sizeof join_data);
    if (id == 333) {
        memcpy(join_data, &lobby, sizeof lobby);
        memcpy(join_data + 8, &peer, sizeof peer);
        join_size = 16;
    } else {
        memcpy(join_data, &peer, sizeof peer);
        memcpy(join_data + 8, "lobby-invite", sizeof "lobby-invite");
        join_size = 264;
    }
    next_id = id;
}

int consume_join(int expected) {
    SteamCallback msg;
    if (!SteamAPI_ManualDispatch_GetNextCallback(7, &msg)) return 0;
    int ok = msg.id == expected && msg.param == join_data && msg.size == join_size;
    SteamAPI_ManualDispatch_FreeLastCallback(7);
    return ok;
}

void connection_event(int state, int size) {
    assert(!next_id && !holding);
    memset(status, 0, sizeof status);
    int header[] = {16, 8};
    int offset = size == 704 ? 4 : 8;
    status[0] = 42;
    memcpy(status + offset, header, sizeof header);
    memcpy(status + offset + 8, &peer, sizeof peer);
    memcpy(status + offset + 176, &state, 4);
    status_size = size;
    next_id = 1221;
}
static int listen_p2p(void *self, int port, int n, void *options) { assert(!port); return 13; }
static int accept_p2p(void *self, int conn) { assert(conn == 42); accepted++; return 1; }
static int connect_p2p(void *self, uint64_t *identity, int port, int n, void *options) {
    assert(!port && identity[1] == peer);
    return 42;
}
static bool close_conn(void *self, int conn, int reason, const char *debug, bool linger) { assert(conn == 42); return true; }
static bool close_socket(void *self, int socket) { assert(socket == 13); return true; }
static int send_packet(void *self, int conn, const void *data, unsigned size, int flags, int64_t *number) {
    assert(conn == 42 && size <= sizeof wire);
    if (flags == 8) {
        // The host writes first. Feed its actual handshake back as a matching
        // peer, then replay the same bytes to a client (including a mismatched one).
        if (!sent) {
            memcpy(wire, data, size);
            wire_size = size;
        }
        sent++;
    }
    *number = sent;
    return 1;
}
static void release(void *packet) { released++; }
static int receive(void *self, int conn, void **out, int max) {
    if (!incoming) return 0;
    assert(conn == 42 && max > 0 && wire_size);
    static struct {
        void *data; int size, conn; int type, bytes; uint64_t id;
        char padding[144]; void *free_data; void (*release)(void *);
        int channel, flags; char tail[16];
    } packet;
    _Static_assert(sizeof packet == 216, "message layout");
    packet.data = wire; packet.size = wire_size; packet.conn = conn;
    packet.type = 16; packet.bytes = 8; packet.id = peer;
    packet.flags = 8; packet.release = release;
    *out = &packet;
    incoming = false;
    return 1;
}
void deliver_handshake(void) { assert(!incoming && sent); incoming = true; }
int event_count(int which) {
    int values[] = {accepted, sent, released, entered, left, holding, presence_set, presence_clear};
    return values[which];
}
static bool ping(void *self, float age) { return age > 0; }
static int init_auth(void *self) { return 2; }
static int current(void *self, void *details) { return 100; }
static void *lookup(void *self, int user, int pipe, const char *version) {
    assert(user == 1 && pipe == 7);
    static void *user_v[] = {[2]=get_id}, **u = user_v;
    static void *friends_v[] = {[3]=count, [4]=by_index, [7]=friend_name, [8]=game_played,
        [43]=set_presence}, **f = friends_v;
    static void *match_v[] = {[13]=create, [14]=join, [15]=leave, [17]=members, [18]=member, [35]=owner}, **m = match_v;
    static void *utils_v[] = {[1]=current, [7]=ping}, **n = utils_v;
    static void *sockets_v[] = {[2]=listen_p2p, [3]=connect_p2p, [4]=accept_p2p, [5]=close_conn,
        [6]=close_socket, [11]=send_packet, [14]=receive, [22]=init_auth, [23]=current}, **s = sockets_v;
    if (!strcmp(version, "SteamUser023")) return &u;
    if (!strcmp(version, "SteamFriends017")) return &f;
    if (!strcmp(version, "SteamMatchMaking009")) return &m;
    if (!strcmp(version, "SteamNetworkingUtils004")) return &n;
    if (!strcmp(version, "SteamNetworkingSockets012")) return &s;
    return NULL;
}
static int state;
int sts2_steam_status(void) { return state; }
void sts2_steam_stop(void) { state = -6; }
void open_fixture(void) {
    static void *v[] = {[5]=lookup, [8]=lookup, [10]=lookup, [12]=lookup, [19]=frame}, **client = v;
    SteamGamePipe pipe = {7, 1, &client, get_callback, free_callback, result};
    assert(!sts2_bind_steam_api(&pipe));
    state = 2;
}
