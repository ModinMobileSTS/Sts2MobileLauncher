// g=$STS2_NATIVE_ROOT/godot
// c++ -std=c++17 -O2 -I"$g" -isystem "$g/thirdparty/minimp3" test-mp3-batch.cpp
#define MINIMP3_FLOAT_OUTPUT
#define MINIMP3_IMPLEMENTATION
#define MINIMP3_NO_STDIO
#define MINIMP3_ONLY_MP3
#include "modules/minimp3/sts2_mp3_batch.h"

#include <array>
#include <cassert>
#include <utility>

using Frame = std::pair<float, float>;
using Block = std::array<Frame, 130>;

// The stock loop takes the first and last sample of each minimp3 read.
static Frame scalar(mp3dec_ex_t &decoder, int channels) {
    mp3dec_frame_info_t info{};
    mp3d_sample_t *pcm = nullptr;
    const auto count = mp3dec_ex_read_frame(&decoder, &pcm, &info, channels);
    assert(count == size_t(channels));
    return {pcm[0], pcm[count - 1]};
}

static void compare(mp3dec_ex_t &decoder, int channels, uint32_t position, int length) {
    // Non-silent synthetic PCM at the actual decoder cursor; distinct left/right
    // samples also catch taking the endpoints of a whole stereo block.
    for (int i = 0; i < decoder.buffer_samples; ++i) {
        decoder.buffer[i] = (i - 1024) / 2048.f;
    }
    auto reference = decoder; // Only read already buffered samples; the index is shared.
    Block output{};
    output.front() = output.back() = {42, -42};
    const int mixed = Sts2Mp3Batch::mix(decoder, output.data() + 1, length, channels,
                                        position, true, int(position) + length + 1, false);
    assert(mixed == length);
    for (int i = 0; i < length; ++i) {
        assert(output[i + 1] == scalar(reference, channels));
    }
    assert(output.front() == Frame(42, -42) && output.back() == Frame(42, -42));
    assert(decoder.cur_sample == reference.cur_sample && decoder.buffer_consumed == reference.buffer_consumed);
    assert(decoder.offset == reference.offset);
    assert(scalar(decoder, channels) == scalar(reference, channels));
}

static void stream(int channels) {
    // Six silent MPEG-1 Layer III packets (128 kbps, 44.1 kHz, no padding).
    // Use minimp3's real index, seek, bit-reservoir reset and packet refill.
    constexpr int bytes = 417;
    constexpr int packet = 1152;
    std::array<uint8_t, bytes * 6> input{};
    for (size_t offset = 0; offset < input.size(); offset += bytes) {
        input[offset] = 0xff;
        input[offset + 1] = 0xfb;
        input[offset + 2] = 0x90;
        input[offset + 3] = channels == 1 ? 0xc0 : 0;
    }
    mp3dec_ex_t decoder{};
    assert(mp3dec_ex_open_buf(&decoder, input.data(), input.size(), MP3D_SEEK_TO_SAMPLE) == 0);
    assert(decoder.samples == uint64_t(6 * packet * channels));
    Block output{};
    const auto fallback = [&](int length, int beat = -1, bool fade = false) {
        const auto cursor = decoder.cur_sample;
        const int consumed = decoder.buffer_consumed;
        const auto offset = decoder.offset;
        output.fill({-5, 6});
        assert(!Sts2Mp3Batch::mix(decoder, output.data(), length, channels, cursor / channels, beat >= 0, beat, fade));
        assert(decoder.cur_sample == cursor && decoder.buffer_consumed == consumed && decoder.offset == offset);
        for (auto frame : output) assert(frame == Frame(-5, 6));
    };

    assert(scalar(decoder, channels) == Frame(0, 0));
    Sts2PowerSaving::textures.store(false);
    fallback(128);
    Sts2PowerSaving::enable_textures();
    fallback(7);
    fallback(129);
    fallback(128, 129); // Beat lands exactly on the last sample.
    fallback(128, 65);
    fallback(128, -1, true);
    mp3dec_io_t io{};
    decoder.io = &io;
    fallback(128);
    decoder.io = nullptr;
    decoder.last_error = MP3D_E_DECODE;
    fallback(128);
    decoder.last_error = 0;
    decoder.detected_samples = 64 * channels; // VBR gapless cutoff before packet end.
    fallback(128);
    decoder.detected_samples = 0;
    compare(decoder, channels, 1, 128);
    compare(decoder, channels, 130, 37);

    for (int target : {3 * packet + 75, 0, packet - 10}) {
        assert(mp3dec_ex_seek(&decoder, uint64_t(target) * channels) == 0);
        fallback(128); // No stale buffered audio immediately after a seek.
        assert(scalar(decoder, channels) == Frame(0, 0));
        if (target == packet - 10) {
            fallback(128); // Only nine frames remain in this packet.
            for (int i = 0; i < 10; ++i) assert(scalar(decoder, channels) == Frame(0, 0));
            compare(decoder, channels, packet + 1, 128);
        } else {
            compare(decoder, channels, target + 1, 128);
        }
    }

    assert(mp3dec_ex_seek(&decoder, decoder.samples - 129 * channels) == 0);
    scalar(decoder, channels);
    fallback(128); // Exact EOF and looping both stay on the scalar path.
    for (int i = 0; i < 128; ++i) assert(scalar(decoder, channels) == Frame(0, 0));
    assert(decoder.cur_sample == decoder.samples);
    fallback(128);
    mp3dec_ex_close(&decoder);
}

int main() {
    stream(1);
    stream(2);
}
