"""Ordered patch inputs checked during staging. The x86_64 builder uses this same list."""

MONO_PATCHES = ['mono.patch', 'vm-trace.patch', 'prejit.patch', 'gc-schedule.patch',
                'jit-trace.patch', 'jit-learning.patch']
SPINE_PATCHES = ['spine-skinning.patch', 'spine-pose.patch', 'spine-empty.patch', 'spine-retain.patch',
                 'spine-balance.patch', 'spine-cpu.patch', 'spine-wrapper-lifetime.patch']


def godot_patches(has_coreclr):
    patches = ['godot.patch', 'canvas.patch', 'frame-stages.patch', 'uid.patch', 'material-scan.patch',
               'noise-jobs.patch', 'particle-batches.patch', 'tree-trace.patch', 'deferred-release.patch',
               'particle-variants.patch', 'shader-trace.patch', 'shader-learning.patch']
    if has_coreclr:
        patches.append('coreclr.patch')
    patches.extend(['text-fallback.patch', 'mod-pack-scope.patch', 'canvas-primitive.patch', 'material-remap.patch', 'power-saving.patch',
                    'spine-atlas.patch', 'spine-mesh.patch', 'spine-stream-cache.patch', 'card-direct.patch',
                    'alpha-geometry.patch', 'particle-draw.patch', 'canvas-static.patch', 'canvas-replay.patch',
                    'clear-transition.patch', 'astc-bounds.patch', 'canvas-coverage.patch', 'frame-work.patch',
                    'canvas-idle.patch', 'selection-clip.patch', 'dock-mask.patch', 'particle-lifetime.patch',
                    'particle-alpha.patch', 'reduced-coverage.patch', 'card-ripple.patch', 'group-clear.patch'])
    patches.extend(['powervr-cache.patch', 'vulkan-descriptors.patch'])
    patches.extend(['stock-layers.patch', 'spine-contour.patch', 'particle-contour.patch', 'fx-buffer.patch',
                    'opaque-tiles.patch', 'direct-window.patch', 'adaptive-mips.patch'])
    patches.extend(['opensl-idle.patch', 'occlusion-budget.patch', 'shader-variants-cpu.patch', 'pck-read-batch.patch',
                    'mp3-batch.patch', 'canvas-dispatch.patch', 'tween-tail.patch', 'gles-multitex-batch.patch',
                    'power-shader-warmup.patch', 'line-reuse.patch', 'cpu-particle-display.patch', 'richtext-idle.patch',
                    'spine-slot-state.patch', 'gles-multitex-runs.patch', 'canvas-z-buckets.patch'])
    patches.extend(['refcount-unreference.patch', 'pck-directory.patch', 'startup-timing.patch'])
    patches.extend(['setup2-failure.patch', 'pck-open.patch', 'managed-binding.patch', 'window-lifecycle.patch', 'joy-lifecycle.patch'])
    return patches


def x64_recipe(component):
    common = ['native_recipes.py', 'x86_64/build-native.sh']
    if component == 'dual-godot':
        return [*godot_patches(True), 'x86_64/host.patch', 'apply-series.sh', 'PatchGodotSwap.java', *common]
    if component == 'mono':
        return [*MONO_PATCHES, 'apply-series.sh', *common]
    if component == 'spine':
        return [*SPINE_PATCHES, 'spine-profile.json', 'spine-skinning.h', *common]
    raise ValueError(f'Unknown native component: {component}')


if __name__ == '__main__':
    import sys
    print(' '.join(x64_recipe(sys.argv[1])))
