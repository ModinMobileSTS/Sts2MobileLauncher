// Compile against the pinned 2.03.06 public headers and Linux Core library.
// Use a deterministic impulse, noise and silence, never a game asset.
#include "fmod-audible.h"
#include <algorithm>
#include <cassert>
#include <cstdio>
#include <vector>

struct Input {
    FILE *source;
    int seeks = 0;
    void seek(unsigned offset) {
        ++seeks;
        assert(std::fseek(source, offset, SEEK_SET) == 0);
    }
    uint64_t get_buffer(uint8_t *dst, uint64_t count) {
        return std::fread(dst, 1, count, source);
    }
};

static void check_reads() {
    using namespace Sts2Audio;
    assert(bank_path("res://banks/desktop/Master.bank"));
    assert(!bank_path("res://banks/desktop/../other.bank"));
    assert(!bank_path("res://banks/desktop/loop.bank.tmp"));
    assert(!bank_path("user://banks/desktop/loop.bank"));
    Input file{std::tmpfile()};
    assert(file.source && std::fwrite("abcdxyz", 1, 7, file.source) == 7);
    uint64_t cursor = UINT64_MAX;
    uint8_t bytes[8];
    std::fill_n(bytes, 8, 0xff);
    FMOD_ASYNCREADINFO read{};
    read.buffer = bytes + 1;
    read.sizebytes = 3;
    assert(read_bank(file, cursor, read) == FMOD_OK && read.bytesread == 3);
    read.offset = 3;
    read.buffer = bytes + 4;
    assert(read_bank(file, cursor, read) == FMOD_OK && file.seeks == 1);
    assert(!std::memcmp(bytes + 1, "abcdxy", 6));
    read.offset = 6;
    assert(read_bank(file, cursor, read) == FMOD_ERR_FILE_EOF && read.bytesread == 1);
    assert(!std::memcmp(bytes + 4, "zxy", 3));
    read.offset = 1;
    assert(read_bank(file, cursor, read) == FMOD_OK && !std::memcmp(bytes + 4, "bcd", 3));
    read.offset = 7;
    assert(read_bank(file, cursor, read) == FMOD_ERR_FILE_EOF && read.bytesread == 0);
    assert(bytes[0] == 0xff && bytes[7] == 0xff);
    std::fclose(file.source);
}

static std::vector<float> output;
static FMOD_RESULT F_CALL capture(FMOD_DSP_STATE *, float *in, float *out, unsigned n, int ch, int *) {
    output.insert(output.end(), in, in + n * ch);
    if (in != out) std::memcpy(out, in, n * ch * sizeof(float));
    return FMOD_OK;
}

static std::vector<float> render(bool optimize, float gain) {
    FMOD::System *sys;
    assert(FMOD::System_Create(&sys) == FMOD_OK);
    assert(sys->setOutput(FMOD_OUTPUTTYPE_NOSOUND_NRT) == FMOD_OK);
    assert(sys->setDSPBufferSize(512, 4) == FMOD_OK);
    assert(sys->setSoftwareFormat(48000, FMOD_SPEAKERMODE_STEREO, 0) == FMOD_OK);
    assert(sys->init(32, FMOD_INIT_MIX_FROM_UPDATE | FMOD_INIT_STREAM_FROM_UPDATE, nullptr) == FMOD_OK);
    FMOD::ChannelGroup *master;
    assert(sys->getMasterChannelGroup(&master) == FMOD_OK);
    std::vector<float> signal(65536);
    signal[5] = .25f;
    uint32_t seed = 95125;
    for (size_t i = 256; i < signal.size(); ++i) {
        seed = seed * 1664525 + 1013904223;
        if (i < 8192 || i >= 32768) signal[i] = int32_t(seed) * 0x1p-33f;
    }
    FMOD_CREATESOUNDEXINFO format{};
    format.cbsize = sizeof(format);
    format.format = FMOD_SOUND_FORMAT_PCMFLOAT;
    format.numchannels = 2;
    format.defaultfrequency = 48000;
    format.length = signal.size() * sizeof(float);
    FMOD::Sound *sound;
    assert(sys->createSound(reinterpret_cast<char *>(signal.data()), FMOD_OPENRAW | FMOD_OPENMEMORY | FMOD_LOOP_NORMAL,
            &format, &sound) == FMOD_OK);
    FMOD::Channel *voice;
    assert(sys->playSound(sound, nullptr, false, &voice) == FMOD_OK);
    FMOD::DSP *eq;
    assert(sys->createDSPByType(FMOD_DSP_TYPE_MULTIBAND_EQ, &eq) == FMOD_OK);
    for (int i = 0; i < 5; ++i) assert(eq->setParameterInt(i * 4, FMOD_DSP_MULTIBAND_EQ_FILTER_DISABLED) == FMOD_OK);
    assert(eq->setParameterInt(FMOD_DSP_MULTIBAND_EQ_A_FILTER, FMOD_DSP_MULTIBAND_EQ_FILTER_LOWSHELF) == FMOD_OK);
    assert(eq->setParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_FREQUENCY, 200.f) == FMOD_OK);
    assert(eq->setParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_Q, .50773567f) == FMOD_OK);
    assert(eq->setParameterFloat(FMOD_DSP_MULTIBAND_EQ_A_GAIN, gain) == FMOD_OK);
    assert(eq->setParameterInt(FMOD_DSP_MULTIBAND_EQ_B_FILTER, FMOD_DSP_MULTIBAND_EQ_FILTER_HIGHPASS_24DB) == FMOD_OK);
    assert(eq->setParameterFloat(FMOD_DSP_MULTIBAND_EQ_B_FREQUENCY, 20.f) == FMOD_OK);
    assert(eq->setParameterFloat(FMOD_DSP_MULTIBAND_EQ_B_Q, .570869f) == FMOD_OK);
    assert(master->addDSP(FMOD_CHANNELCONTROL_DSP_TAIL, eq) == FMOD_OK);
    FMOD_DSP_DESCRIPTION meter{};
    std::strcpy(meter.name, "test output");
    meter.numinputbuffers = meter.numoutputbuffers = 1;
    meter.read = capture;
    FMOD::DSP *tap;
    assert(sys->createDSP(&meter, &tap) == FMOD_OK);
    assert(master->addDSP(FMOD_CHANNELCONTROL_DSP_HEAD, tap) == FMOD_OK);
    output.clear();
    output.reserve(300 * 1024);
    for (int frame = 0; frame < 300; ++frame) {
        if (frame == 33 && optimize) {
            assert(Sts2Audio::stock_shelf(eq) == (gain == 0.f));
            if (Sts2Audio::stock_shelf(eq)) {
                assert(eq->setParameterInt(FMOD_DSP_MULTIBAND_EQ_A_FILTER, FMOD_DSP_MULTIBAND_EQ_FILTER_DISABLED) == FMOD_OK);
            }
        }
        assert(sys->update() == FMOD_OK);
    }
    assert(voice->stop() == FMOD_OK);
    assert(master->removeDSP(tap) == FMOD_OK && tap->release() == FMOD_OK);
    assert(master->removeDSP(eq) == FMOD_OK && eq->release() == FMOD_OK);
    assert(sound->release() == FMOD_OK && sys->release() == FMOD_OK);
    return output;
}

int main() {
    check_reads();
    auto original = render(false, 0.f);
    assert(original.size() == 307200 && original == render(true, 0.f));
    assert(original != render(true, 6.f)); // Positive control: meter is downstream of the filter.
    std::puts("PASS: stream bytes, cursor, EOF, 307200 identical samples and nonzero gain control");
}
