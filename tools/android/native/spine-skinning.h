// Private extension-side path. Only draw order and tint cross from the stock
// renderer. Never store a Skeleton, Bone, Attachment or page pointer here.
#pragma once

#include <algorithm>
#include <cmath>
#include <memory>

#include <godot_cpp/classes/array_mesh.hpp>
#include <godot_cpp/classes/engine.hpp>
#include <godot_cpp/classes/shader.hpp>
#include <godot_cpp/classes/shader_material.hpp>
#include <godot_cpp/variant/utility_functions.hpp>
#include <spine/Bone.h>
#include <spine/MeshAttachment.h>
#include <spine/Skeleton.h>

namespace Sts2Skinning {
using namespace godot;

// Two affine rows per bone. Each Spine influence has its own local XY, so
// multiplying a single bind point by a blended matrix would be incorrect.
constexpr int PALETTE = 12;
constexpr int MIN_VERTICES = 32;
constexpr int MAX_VERTICES = 2048;
inline Ref<Shader> shader;
inline bool logged = false;
inline void enable() {
    if (shader.is_valid() || RenderingServer::get_singleton()->get_current_rendering_method() != "gl_compatibility") return;
#ifdef __ANDROID__
    // The ordinary mesh stream is part of the paired power-saving renderer.
    if (!Engine::get_singleton()->has_method("_sts2_reduce_art_textures")) return;
#endif
    shader.instantiate();
    shader->set_code(R"SHADER(shader_type canvas_item;
uniform highp vec4 pose[24];
vec2 apply_bone(int index, highp vec2 local) {
    highp vec3 pos = vec3(local, 1.0);
    return vec2(dot(pose[index * 2].xyz, pos), dot(pose[index * 2 + 1].xyz, pos));
}
void vertex() {
    int first_two = int(CUSTOM0.w);
    highp vec2 result = apply_bone(first_two & 15, VERTEX) * CUSTOM0.z;
    result += apply_bone(first_two >> 4, CUSTOM0.xy) * CUSTOM1.z;
    highp float third = max(0.0, 1.0 - CUSTOM0.z - CUSTOM1.z);
    VERTEX = result + apply_bone(int(CUSTOM1.w), CUSTOM1.xy) * third;
}
)SHADER");
}

struct Influence {
    int bone = 0;
    float x = 0, y = 0, weight = 0;
};

struct PaletteBone {
    int index = -1;
    Rect2 bounds;
};

struct Binding {
    Ref<ArrayMesh> mesh;
    Ref<ShaderMaterial> material;
    PaletteBone palette[PALETTE];
    int count = 0;
    Color tint;
    // ShaderMaterial retains its last array. Alternate two private buffers so
    // a moving pose normally writes into unique storage instead of copying it.
    PackedVector4Array poses[2];
    int next_pose = 0;
    const StringName pose_name{"pose"};

    // Three strongest influences fit XY + two vec4 channels without any
    // quantization of local coordinates. Refuse rather than truncate joints
    // with more than 1% of their mass outside the selected set.
    bool build(spine::MeshAttachment &attachment, size_t skeleton_bones) {
        auto &bones = attachment.getBones();
        auto &data = attachment.getVertices();
        auto &uv = attachment.getUVs();
        auto &indices = attachment.getTriangles();
        const int n = int(attachment.getWorldVerticesLength() / 2);
        if (uv.size() != size_t(n * 2) || !indices.size() || indices.size() % 3 != 0 || indices.size() > size_t(n * 6)) return false;
        PackedVector2Array points, coords;
        PackedColorArray colors;
        PackedFloat32Array attr0, attr1;
        PackedInt32Array tris;
        points.resize(n);
        coords.resize(n);
        colors.resize(n);
        attr0.resize(n * 4);
        attr1.resize(n * 4);
        tris.resize(indices.size());
        auto *xy = points.ptrw();
        auto *tex = coords.ptrw();
        auto *color = colors.ptrw();
        auto *a = attr0.ptrw();
        auto *b = attr1.ptrw();
        auto *ix = tris.ptrw();
        size_t cursor = 0, value = 0;
        for (int i = 0; i < n; i++) {
            if (cursor >= bones.size()) return false;
            int influences = bones[cursor++];
            if (influences < 1 || influences > 32 || cursor + influences > bones.size() || value + influences * 3 > data.size()) return false;
            Influence chosen[3];
            float total = 0;
            for (int j = 0; j < influences; j++, value += 3) {
                Influence entry{bones[cursor++], data[value], data[value+1], data[value+2]};
                if (entry.bone < 0 || size_t(entry.bone) >= skeleton_bones || !std::isfinite(entry.x) || !std::isfinite(entry.y) ||
                    !std::isfinite(entry.weight) || entry.weight < 0) return false;
                total += entry.weight;
                for (auto &best : chosen) if (entry.weight > best.weight) std::swap(entry, best);
            }
            float retained = chosen[0].weight + chosen[1].weight + chosen[2].weight;
            if (std::abs(total - 1.0f) > 0.001f || retained < 0.99f * total) return false;
            int slots[3] = {};
            for (int k = 0; k < 3; k++) {
                const auto &entry = chosen[k];
                if (!entry.weight) break;
                int slot = 0;
                while (slot < count && palette[slot].index != entry.bone) slot++;
                if (slot == PALETTE) return false;
                Vector2 local(entry.x, entry.y);
                if (slot == count) {
                    palette[count++] = {entry.bone, Rect2(local, Vector2())};
                } else {
                    palette[slot].bounds.expand_to(local);
                }
                slots[k] = slot;
            }
            xy[i] = Vector2(chosen[0].x, chosen[0].y);
            tex[i] = Vector2(uv[2*i], uv[2*i+1]);
            color[i] = Color(1, 1, 1, 1);
            a[4*i] = chosen[1].x;
            a[4*i+1] = chosen[1].y;
            a[4*i+2] = chosen[0].weight / retained;
            a[4*i+3] = float(slots[0] + slots[1] * 16);
            b[4*i] = chosen[2].x;
            b[4*i+1] = chosen[2].y;
            b[4*i+2] = chosen[1].weight / retained;
            b[4*i+3] = float(slots[2]);
        }
        if (cursor != bones.size() || value != data.size() || count * 5 > n) return false;
        for (size_t i = 0; i < indices.size(); i++) {
            if (indices[i] >= n) return false;
            ix[i] = indices[i];
        }
        Array arrays;
        arrays.resize(Mesh::ARRAY_MAX);
        arrays[Mesh::ARRAY_VERTEX] = points;
        arrays[Mesh::ARRAY_COLOR] = colors;
        arrays[Mesh::ARRAY_TEX_UV] = coords;
        arrays[Mesh::ARRAY_CUSTOM0] = attr0;
        arrays[Mesh::ARRAY_CUSTOM1] = attr1;
        arrays[Mesh::ARRAY_INDEX] = tris;
        const int64_t format = (int64_t(Mesh::ARRAY_CUSTOM_RGBA_FLOAT) << Mesh::ARRAY_FORMAT_CUSTOM0_SHIFT) |
                               (int64_t(Mesh::ARRAY_CUSTOM_RGBA_FLOAT) << Mesh::ARRAY_FORMAT_CUSTOM1_SHIFT);
        mesh.instantiate();
        mesh->add_surface_from_arrays(Mesh::PRIMITIVE_TRIANGLES, arrays, Array(), Dictionary(), BitField<Mesh::ArrayFormat>(format));
        if (!mesh->get_surface_count()) return false;
        material.instantiate();
        material->set_shader(shader);
        for (auto &pose : poses) pose.resize(PALETTE * 2);
        if (!logged) {
            UtilityFunctions::print("Spine GPU skinning: first weighted attachment vertices=", n, " bones=", count);
            logged = true;
        }
        return true;
    }

    bool update(spine::Skeleton &skeleton) {
        auto &bones = skeleton.getBones();
        auto &rows = poses[next_pose];
        auto *out = rows.ptrw();
        Rect2 bounds;
        for (int k = 0; k < count; k++) {
            if (size_t(palette[k].index) >= bones.size()) return false;
            auto &bone = *bones[palette[k].index];
            float a = bone.getA(), b = bone.getB(), c = bone.getC(), d = bone.getD();
            float x = bone.getWorldX(), y = bone.getWorldY();
            out[2*k] = Vector4(a, b, x, 0);
            out[2*k+1] = Vector4(c, d, y, 0);
            // Positive normalized blends stay inside the union's AABB, even
            // through mirrored poses. No per-vertex CPU transform for culling.
            Transform2D transform(Vector2(a, c), Vector2(b, d), Vector2(x, y));
            Rect2 current = transform.xform(palette[k].bounds);
            bounds = k ? bounds.merge(current) : current;
        }
        material->set_shader_parameter(pose_name, rows);
        next_pose ^= 1;
        bounds = bounds.grow(1);
        mesh->set_custom_aabb(AABB(Vector3(bounds.position.x, bounds.position.y, -1), Vector3(bounds.size.x, bounds.size.y, 2)));
        return true;
    }
};

struct Slot {
    std::unique_ptr<Binding> binding;
    int attachment_id = -1;
    int gain = 0;
    bool active = false;

    // Relative work, not timings: the CPU packs one XY per vertex and applies
    // every influence. The GPU path pays a fixed 24-vec4 uniform submission,
    // two affine rows and a transformed AABB per bone, plus a material break
    // for each CPU stream edge lost. Count the source palette conservatively;
    // build() independently checks the actual three-influence representation.
    static constexpr int SUBMIT = 128, BONE = 8, EDGE = 56;
    static int estimate(spine::MeshAttachment &attachment) {
        const auto length = attachment.getWorldVerticesLength();
        if (length < MIN_VERTICES * 2 || length > MAX_VERTICES * 2 || length % 2) return 0;
        auto &bones = attachment.getBones();
        // Spine encodes one count followed by that vertex's bone indices.
        if (bones.size() > length / 2 * 33) return 0;
        int work = int(bones.size()) - SUBMIT;
        if (work <= BONE) return 0;
        if (work > PALETTE * BONE + 2 * EDGE) return work - PALETTE * BONE;
        int seen[PALETTE], count = 0;
        for (size_t cursor = 0; cursor < bones.size();) {
            int influences = bones[cursor++];
            if (influences < 1 || influences > 32 || cursor + influences > bones.size()) return 0;
            for (int j = 0; j < influences; j++) {
                int bone = bones[cursor++];
                if (std::find(seen, seen + count, bone) != seen + count) continue;
                seen[count++] = bone;
                work -= BONE;
                if (work <= 0 || count == PALETTE) return work;
            }
        }
        return work;
    }

    template <typename Adjacent>
    bool worthwhile(spine::MeshAttachment &attachment, Adjacent adjacent) {
        if (attachment_id != attachment.getId()) {
            attachment_id = attachment.getId();
            binding.reset();
            gain = estimate(attachment);
        }
        if (gain <= 0) return false;
        // Re-price only marginal meshes against this pose's draw order. A
        // temporary CPU choice must not destroy a reusable GPU binding.
        if (gain <= 2 * EDGE) {
            const int remaining = gain - (adjacent(-1) ? EDGE : 0);
            if (remaining <= 0 || (remaining <= EDGE && adjacent(1))) return false;
        }
        return true;
    }

    bool prepare(spine::MeshAttachment &attachment, spine::Skeleton &skeleton) {
        if (!binding) {
            binding = std::make_unique<Binding>();
            if (!binding->build(attachment, skeleton.getBones().size())) {
                binding.reset();
                gain = 0;
                return false;
            }
        }
        active = binding->update(skeleton);
        return active;
    }
};
} // namespace Sts2Skinning
