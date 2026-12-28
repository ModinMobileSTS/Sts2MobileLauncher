#pragma once

#include <fmod_studio.hpp>
#include <atomic>
#include <cstdint>
#include <cstring>

namespace Sts2Audio {
// Written on the Godot thread, read by the FMOD file worker. Never publish
// a Godot object, DSP handle or a sample buffer to the other thread.
inline std::atomic<bool> direct_reads{false};
inline std::atomic<bool> bank_read{false};

inline bool bank_path(const char *path) {
    constexpr char prefix[] = "res://banks/desktop/";
    if (std::strncmp(path, prefix, sizeof(prefix) - 1)) return false;
    const char *file = path + sizeof(prefix) - 1;
    const size_t len = std::strlen(file);
    return len > 5 && !std::strcmp(file + len - 5, ".bank") && !std::strpbrk(file, "/\\");
}

// Only the FMOD worker can move this FileAccess cursor. The decoder owns
// the destination until done(); never retain or write past that span.
template <typename File>
FMOD_RESULT read_bank(File &file, uint64_t &cursor, FMOD_ASYNCREADINFO &read) {
    read.bytesread = 0;
    if (!read.sizebytes) return FMOD_OK;
    if (cursor != read.offset) file.seek(read.offset);
    const uint64_t got = file.get_buffer(static_cast<uint8_t *>(read.buffer), read.sizebytes);
    cursor = UINT64_MAX;
    if (got > read.sizebytes) return FMOD_ERR_FILE_BAD;
    read.bytesread = static_cast<unsigned int>(got);
    if (got != read.sizebytes) return FMOD_ERR_FILE_EOF;
    cursor = read.offset + got;
    if (!bank_read.load(std::memory_order_relaxed)) bank_read.store(true, std::memory_order_relaxed);
    return FMOD_OK;
}

// Only the audited music bus: the first shelf at exactly 0 dB is unity.
// The following high-pass is NOT unity even though its gain reads 0 dB.
inline bool stock_shelf(FMOD::DSP *eq) {
    int filter, highpass;
    float gain, frequency, q;
    return eq->getParameterInt(FMOD_DSP_MULTIBAND_EQ_A_FILTER, &filter, nullptr, 0) == FMOD_OK &&
           filter == FMOD_DSP_MULTIBAND_EQ_FILTER_LOWSHELF &&
           eq->getParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_GAIN, &gain, nullptr, 0) == FMOD_OK && gain == 0.0f &&
           eq->getParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_FREQUENCY, &frequency, nullptr, 0) == FMOD_OK && frequency == 200.0f &&
           eq->getParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_Q, &q, nullptr, 0) == FMOD_OK && q > 0.50773f && q < 0.50774f &&
           eq->getParameterInt(FMOD_DSP_MULTIBAND_EQ_B_FILTER, &highpass, nullptr, 0) == FMOD_OK &&
           highpass == FMOD_DSP_MULTIBAND_EQ_FILTER_HIGHPASS_24DB;
}

inline FMOD::DSP *music_eq(FMOD::Studio::System *studio) {
    FMOD::Studio::Bus *bus;
    FMOD::ChannelGroup *group;
    FMOD::DSP *eq;
    FMOD_DSP_TYPE type;
    int count;
    if (studio->getBus("bus:/master/music", &bus) != FMOD_OK || bus->getChannelGroup(&group) != FMOD_OK ||
        group->getNumDSPs(&count) != FMOD_OK || count != 3 || group->getDSP(0, &eq) != FMOD_OK ||
        eq->getType(&type) != FMOD_OK || type != FMOD_DSP_TYPE_MULTIBAND_EQ) return nullptr;
    return eq;
}

class MusicShelf {
    // Identity only. Studio may replace the group when a bank goes idle.
    // Always resolve the current group again before accessing a DSP.
    FMOD::DSP *owner = nullptr;

public:
    bool refresh(FMOD::Studio::System *studio, bool enabled) {
        if (!enabled && !owner) return false;
        FMOD::DSP *eq = music_eq(studio);
        if (owner != eq) owner = nullptr;
        if (!eq) return false;
        if (owner) {
            int filter;
            float gain;
            if (eq->getParameterInt(FMOD_DSP_MULTIBAND_EQ_A_FILTER, &filter, nullptr, 0) != FMOD_OK) return false;
            if (filter == FMOD_DSP_MULTIBAND_EQ_FILTER_DISABLED) {
                if (enabled && eq->getParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_GAIN, &gain, nullptr, 0) == FMOD_OK &&
                    gain == 0.0f) return false;
                eq->setParameterInt(FMOD_DSP_MULTIBAND_EQ_A_FILTER, FMOD_DSP_MULTIBAND_EQ_FILTER_LOWSHELF);
            }
            owner = nullptr;
        } else if (enabled && stock_shelf(eq) &&
                   eq->setParameterInt(FMOD_DSP_MULTIBAND_EQ_A_FILTER, FMOD_DSP_MULTIBAND_EQ_FILTER_DISABLED) == FMOD_OK) {
            owner = eq;
            return true;
        }
        return false;
    }
};
} // namespace Sts2Audio
