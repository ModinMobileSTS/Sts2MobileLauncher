// s=.agent/dual/spine-build-linux/spine_godot
// c++ -std=c++17 -O2 -I"$s" -I"$s/spine-cpp/include" -I.agent/dual/godot/platform/android tools/android/native/test-spine-cpu.cpp "$s"/spine-cpp/src/spine/*.os -o /tmp/test-spine-cpu
#include "spine-cpu.h"
#include "sts2_spine_slots.h"
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <memory>

using namespace spine;

// Standalone allocator hook required by the upstream Spine runtime.
SpineExtension *spine::getDefaultExtension() {
    static DefaultSpineExtension extension;
    return &extension;
}

namespace {
constexpr char atlasText[] = "page.png\nsize:64,32\nfirst\nbounds:0,0,32,32\nother\nbounds:32,0,32,32\n";
constexpr char source[] = R"json({
  "skeleton":{"spine":"4.2.0","hash":"private-slots"},
  "bones":[{"name":"root"},{"name":"aim","parent":"root","x":36,"y":6},
    {"name":"arm","parent":"root","length":24,"rotation":-12},
    {"name":"hand","parent":"arm","x":24,"rotation":19,"shearY":3},
    {"name":"badge","parent":"hand","x":5,"y":-3,"rotation":33},
    {"name":"mirror","parent":"root","x":-7}],
  "ik":[{"name":"reach","order":0,"bones":["arm"],"target":"aim","mix":0.8}],
  "transform":[{"name":"follow","order":1,"bones":["mirror"],"target":"badge",
                "mixX":0.3,"mixY":0.3,"mixRotate":0.75}],
  "slots":[{"name":"body","bone":"badge","attachment":"tile"}],
  "skins":[{"name":"default","attachments":{"body":{
    "tile":{"path":"first","width":32,"height":32},
    "clip":{"type":"clipping","end":"body","vertexCount":4,"vertices":[-9,-9,-9,9,9,9,9,-9]}}}},
    {"name":"other","attachments":{"body":{"tile":{"path":"other","width":32,"height":32}}}}],
  "events":{"strike":{}},
  "animations":{"attack":{"bones":{"aim":{"translate":[{"time":0,"x":0,"y":0},{"time":1,"x":-20,"y":36}]},
    "root":{"rotate":[{"time":0,"value":0},{"time":1,"value":65}]}},
    "events":[{"time":0.25,"name":"strike"}]}}
})json";

struct Hits : AnimationStateListenerObject {
    int tick = 0, strike = -1, hits = 0, complete = 0;
    void callback(AnimationState *, EventType event, TrackEntry *, Event *data) override {
        if (event == EventType_Event) {
            assert(data && data->getTime() == 0.25f);
            ++hits;
            strike = tick;
        } else if (event == EventType_Complete) ++complete;
    }
};

using Positions = std::array<float, 8>;
Positions corners(Slot &slot) {
    assert(Sts2SpineCpu::ordinary(slot));
    auto *region = static_cast<RegionAttachment *>(slot.getAttachment());
    Positions result;
    region->computeWorldVertices(slot, result.data(), 0);
    return result;
}

void checkSlots(SkeletonData &data) {
    Skeleton skeleton(&data);
    assert(skeleton.consumeSkinChange());
    skeleton.updateWorldTransform(Physics_Update);
    Slot &body = *skeleton.findSlot("body");
    auto uv = [&]() { return static_cast<RegionAttachment *>(body.getAttachment())->getUVs().buffer(); };
    const Positions first = corners(body);
    Positions tex;
    std::memcpy(tex.data(), uv(), sizeof(tex));
    int32_t stored[] = {0, 1, 2, 2, 3, 0};
    unsigned short order[] = {0, 1, 2, 2, 3, 0};
    Sts2SpineCpu::PoseView view;
    auto staticDraw = [&]() {
        const auto live = corners(body);
        return view.matches(live.data(), uv(), sizeof(live), order, 6, body.getColor());
    };
    assert(!staticDraw());
    view.bind(first.data(), tex.data(), stored, body.getColor());
    assert(staticDraw());
    body.getColor().a = 0;
    assert(!staticDraw());
    body.getColor().a = 1;
    std::swap(order[4], order[5]);
    assert(!staticDraw());
    std::swap(order[4], order[5]);
    skeleton.setScaleX(-1);
    skeleton.updatePrivateWorldTransform(Physics_Update);
    assert(!staticDraw());
    skeleton.setScaleX(1);
    skeleton.updatePrivateWorldTransform(Physics_Update);
    assert(staticDraw());
    skeleton.setSkin("other");
    skeleton.setSlotsToSetupPose();
    assert(skeleton.consumeSkinChange() && !skeleton.consumeSkinChange());
    assert(corners(body) == first && !staticDraw()); // only UV changed
    skeleton.setAttachment("body", "clip");
    assert(!Sts2SpineCpu::ordinary(body));
    body.setAttachment(nullptr);
    assert(Sts2SpineCpu::ordinary(body));
    skeleton.setAttachment("body", "tile");
    body.getDeform().add(1);
    assert(!Sts2SpineCpu::ordinary(body));
    body.getDeform().clear();
    assert(!staticDraw());
}

void checkPose(SkeletonData &data) {
    AnimationStateData animations(&data);
    Skeleton original(&data), optimized(&data);
    Hits reference, observed;
    AnimationState a(&animations), b(&animations);
    a.setListener(&reference);
    b.setListener(&observed);
    a.setAnimation(0, "attack", false);
    b.setAnimation(0, "attack", false);
    float armStart = 0;
    for (int tick = 0; tick <= 122; ++tick) {
        float dt = tick ? 1.f / 120 : 0;
        reference.tick = observed.tick = tick;
        a.update(dt);
        b.update(dt);
        a.apply(original);
        b.apply(optimized);
        for (Skeleton *s : {&original, &optimized}) {
            s->update(dt);
            s->setScaleX(tick >= 64 && tick < 96 ? -1.f : 1.f);
            Bone *hand = s->findBone("hand");
            hand->setScaleY(tick >= 42 ? -1.5f : 0.5f);
            hand->setShearX(tick >= 85 ? -18.f : 0.f);
            hand->setShearY(tick >= 17 ? 4.5f : 3.f);
            hand->setRotation(tick >= 104 ? std::nextafter(19.f, 20.f) : 19.f);
            if (tick == 51) s->setSkin("other");
        }
        original.updateWorldTransform(Physics_Update);
        if (optimized.consumeSkinChange() || tick == 77) optimized.updateWorldTransform(Physics_Update);
        else optimized.updatePrivateWorldTransform(Physics_Update);
        for (size_t i = 0; i < original.getBones().size(); ++i) {
            auto pose = [](Bone *bone) {
                return std::array<float, 6>{bone->getA(), bone->getB(), bone->getC(), bone->getD(),
                                            bone->getWorldX(), bone->getWorldY()};
            };
            auto expected = pose(original.getBones()[i]);
            auto actual = pose(optimized.getBones()[i]);
            assert(!std::memcmp(expected.data(), actual.data(), sizeof(expected)));
        }
        assert(corners(*original.findSlot("body")) == corners(*optimized.findSlot("body")));
        assert(observed.hits == reference.hits && observed.complete == reference.complete);
        if (tick == 0) armStart = optimized.findBone("arm")->getAppliedRotation();
    }
    assert(std::abs(optimized.findBone("arm")->getAppliedRotation() - armStart) > 10);
    assert(observed.hits == 1 && observed.strike == reference.strike && observed.complete == 1);
}

void checkDispatch() {
    Sts2Spine::SlotProcess process;
    bool listener = false;
    auto maySleep = [&](bool visible = true, bool pending = false, bool enabled = true) {
        return process.can_sleep(enabled, visible, pending, [&]() { return listener; });
    };
    assert(!maySleep()); // no draw yet
    process.retained = true;
    assert(maySleep());
    listener = true; // installed after the last parent pose
    assert(!maySleep());
    listener = false;
    assert(!maySleep()); // listener's ink must be cleared first
    process.retained = true;
    assert(!maySleep(false) && !maySleep());
    process.retained = true;
    assert(!maySleep(true, true) && !maySleep());
    process.retained = true;
    assert(!maySleep(true, false, false) && !maySleep());
}
} // namespace

int main() {
    Atlas atlas(atlasText, sizeof(atlasText) - 1, "", nullptr, false);
    SkeletonJson parser(&atlas);
    std::unique_ptr<SkeletonData> data(parser.readSkeletonData(source));
    if (!data) {
        std::fprintf(stderr, "%s\n", parser.getError().buffer());
        return 1;
    }
    checkDispatch();
    for (bool yDown : {false, true}) {
        Bone::setYDown(yDown);
        checkSlots(*data);
        checkPose(*data);
    }
    std::puts("PASS: Spine static geometry, live dispatch, skin, mirror, respawn, 120 Hz IK, constraints and events");
}
