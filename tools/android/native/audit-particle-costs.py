#!/usr/bin/env python3
"""Inventory serialized GPUParticles2D initialization, not runtime instances or frame times."""

import argparse
import csv
import ctypes
import ctypes.util
import json
import math
import re
import struct
from collections import Counter
from functools import cache
from pathlib import Path


# GPUParticles2D's constructor finishes with set_fixed_fps(30), not 0.
DEFAULTS = dict(amount='8', lifetime='1', preprocess='0', fixed_fps='30', speed_scale='1',
                emitting='true', one_shot='false', explosiveness='0', randomness='0',
                trail_enabled='false', sub_emitter='NodePath("")', fract_delta='true',
                interp_to_end='0')
MATERIAL = dict(collision_mode='0', sub_emitter_mode='0', turbulence_enabled='false')
SECTION = re.compile(r'^\[(node|sub_resource|ext_resource|connection|editable) (.*)\]$', re.M)
ATTRIBUTE = re.compile(r'\b(\w+)="([^"]*)"')
PROPERTY = re.compile(r'^([a-z_]+) = (.+)$', re.M)


def check_mesh(path):
    # The only binary scene in these exports is a single Zstd block imported
    # from glTF. Refuse to silently omit any new binary particle dependency.
    data = path.read_bytes()
    magic, codec, block, size, packed = struct.unpack_from('<4sIIII', data)
    if magic != b'RSCC' or codec != 2 or size >= block or packed != len(data) - 24:
        raise ValueError(f'Unsupported binary scene: {path}')
    buf = ctypes.create_string_buffer(size)
    zstd = ctypes.CDLL(ctypes.util.find_library('zstd'))
    if zstd.ZSTD_decompress(buf, size, data[20:-4], packed) != size:
        raise ValueError(f'Invalid compressed scene: {path}')
    if b'MeshInstance3D' not in buf.raw or any(x in buf.raw for x in (b'GPUParticles2D', b'.tscn', b'.scn')):
        raise ValueError(f'Unresolved binary scene: {path}')


def parse_scene(path):
    text = path.read_text(encoding='utf-8')
    sections = list(SECTION.finditer(text))
    scenes, materials, nodes = {}, {}, []
    for index, header in enumerate(sections):
        section, line = header.groups()
        if section not in ('ext_resource', 'sub_resource', 'node'):
            continue
        attr = dict(ATTRIBUTE.findall(line))
        kind = attr.get('type')
        if section == 'ext_resource':
            if kind == 'PackedScene':
                scenes[attr['id']] = attr['path'].removeprefix('res://')
            continue
        if section == 'sub_resource' and kind != 'ParticleProcessMaterial':
            continue
        if section == 'node' and kind and kind != 'GPUParticles2D':
            continue
        stop = sections[index + 1].start() if index + 1 < len(sections) else len(text)
        props = dict(PROPERTY.findall(text, header.end(), stop))
        if section == 'sub_resource':
            materials[attr['id']] = {k: props.get(k, v) for k, v in MATERIAL.items()}
            continue
        parent = attr.get('parent')
        node = '.' if parent is None else attr['name'] if parent == '.' else f"{parent}/{attr['name']}"
        instance = re.search(r'\binstance=ExtResource\("([^"]+)"\)', line)
        if ('instance=' in line and not instance) or 'instance_placeholder=' in line:
            raise ValueError(f'Unknown instance in {path}: {node}')
        values = {k: v for k, v in props.items() if k in DEFAULTS}
        if 'process_material' in props:
            ref = re.fullmatch(r'SubResource\("([^"]+)"\)', props['process_material'])
            values.update(materials[ref[1]] if ref and ref[1] in materials else dict.fromkeys(MATERIAL, 'unknown'))
        nodes.append((node, kind, scenes[instance[1]] if instance else None, values))
    return nodes, set(scenes.values())


@cache
def engine_steps(time, fps):
    # Godot 4.5.1 update_particles uses double and an inclusive comparison.
    if time <= 0:
        return 0
    delta = 1.0 / fps
    ticks = 0
    while time >= 0:
        ticks += 1
        time -= delta
    return ticks


def cost(values):
    v = DEFAULTS | values
    time, lifetime = float(v['preprocess']), float(v['lifetime'])
    fixed = int(v['fixed_fps'])
    fps = fixed or 30
    ticks = engine_steps(time, fps)
    if ticks and v.get('collision_mode', 'unknown') == 'unknown':
        raise ValueError(f"Unresolved process material: {v['source_scene']}:{v['source_node']}")
    common = [k for k, condition in (
        ('not_emitting', v['emitting'] == 'false'), ('one_shot', v['one_shot'] == 'true'),
        ('explosiveness', float(v['explosiveness']) > 0), ('trail', v['trail_enabled'] == 'true'),
        ('sub_emitter', v['sub_emitter'] != 'NodePath("")'), ('collision', v.get('collision_mode', '0') != '0'),
    ) if condition]
    old = common.copy()
    if fixed:
        old.append('fixed_fps')
    if time <= 2:
        old.append('preprocess<=2')
    new = common.copy()
    if time * fps < 60:
        new.append('below_60_ticks')
    if v['fract_delta'] == 'false':
        new.append('no_fractional_delta')
    if float(v['interp_to_end']) > 0:
        new.append('interp_to_end')
    original_duration = lifetime + math.fmod(time, lifetime) if time / lifetime >= 2 else time
    before = ticks if old else 60 if original_duration > lifetime else 40
    newly_eligible = fixed > 0 or time <= 2
    if newly_eligible and lifetime <= 1 / fps:
        new.append('lifetime<=tick')
    duration = ticks / fps if newly_eligible else time
    ratio = duration / lifetime
    if ratio >= 2:
        duration = (1 + (ratio - math.floor(ratio))) * lifetime
    planned = 60 if duration > lifetime else 40
    if newly_eligible and duration < lifetime:
        planned = max(20, math.ceil(40 * (duration / lifetime)))
    if not new and newly_eligible and planned >= ticks:
        new.append('no_step_saving')
    return dict(fps_default='fixed_fps' not in values, **{k: v[k] for k in DEFAULTS},
                **{k: v.get(k, '') for k in MATERIAL}, nominal_ticks=time * fps,
                engine_steps=ticks, before_steps=before, after_steps=ticks if new else planned,
                before_bypass='|'.join(old) if ticks else 'zero', after_bypass='|'.join(new) if ticks else 'zero')


def summarize(rows):
    positive = [r for r in rows if r['engine_steps']]
    result = dict(emitters=len(rows), positive=len(positive), scenes=len({r['scene'] for r in positive}),
                  fps=Counter('default_30' if r['fps_default'] else r['fixed_fps'] for r in positive))
    for phase in ('engine', 'before', 'after'):
        result[phase + '_steps'] = sum(r[phase + '_steps'] for r in positive)
        result[phase + '_vertices'] = sum(r[phase + '_steps'] * int(r['amount']) for r in positive)
        if phase != 'engine':
            reasons = [r[phase + '_bypass'] for r in positive]
            result[phase + '_batched'] = reasons.count('')
            result[phase + '_bypass_overlapping'] = Counter(k for s in reasons if s for k in s.split('|'))
    return result


def scan(root, version):
    binary = list(root.rglob('*.scn'))
    for path in binary:
        check_mesh(path)
    catalog = {p.relative_to(root).as_posix(): parse_scene(p) for p in sorted(root.rglob('*.tscn'))}
    refs = []
    for name, (nodes, targets) in catalog.items():
        counts = Counter(target for _, _, target, _ in nodes if target)
        for target in sorted(targets):
            if target not in catalog:
                raise ValueError(f'Unknown PackedScene: {name} -> {target}')
            refs.append(dict(scene=name, target=target, instances=counts[target]))

    @cache
    def expand(name):
        particles = {}
        for node, kind, target, props in catalog[name][0]:
            if target:
                for child, values in expand(target).items():
                    key = child if node == '.' else node if child == '.' else node + '/' + child
                    particles[key] = values
            if kind == 'GPUParticles2D':
                particles[node] = dict(source_scene=name, source_node=node)
            if node in particles and props:
                particles[node] = particles[node] | props
        return particles

    rows = []
    for name in catalog:
        for node, props in expand(name).items():
            rows.append(dict(version=version, scene=name, node=node, source_scene=props['source_scene'],
                             source_node=props['source_node'], direct=name == props['source_scene'], **cost(props)))
    direct = [r for r in rows if r['direct']]
    summary = dict(tscn=len(catalog), binary_mesh_scenes=len(binary), instances=sum(r['instances'] for r in refs),
                   inherited_roots=sum(n == '.' and bool(t) for nodes, _ in catalog.values() for n, _, t, _ in nodes),
                   references_only=[r for r in refs if not r['instances']], direct=summarize(direct),
                   expanded=summarize(rows), thought_bubble=summarize([r for r in rows if r['scene'].endswith('/vfx_thought_bubble.tscn')]))
    return rows, summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--old-source', type=Path, required=True)
    parser.add_argument('--new-source', type=Path, required=True)
    parser.add_argument('--out', type=Path, default=Path('.agent/reports/particle-costs-111-115'))
    args = parser.parse_args()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    report = {'scope': 'All serialized GPUParticles2D; expanded totals count each TSCN as a separate root, including nested instances and overrides. PackedScene references without an instance are not extra nodes.',
              'steps': 'GLES3 initial transform feedback passes per clear, assuming a valid stock process material and no dynamic overrides or runtime collision bindings. Engine = inclusive double loop; before = frame-stages; after = particle-batches. Not measured GPU time.',
              'sub_emitter': 'The GLES3 gate uses attached sub_emitter paths. Material mode alone is inert without an attached emitter on this backend.'}
    with args.out.with_suffix('.csv').open('w', encoding='utf-8', newline='') as output:
        writer = None
        for version, root in [('0.111.0', args.old_source), ('0.115.0', args.new_source)]:
            rows, report[version] = scan(root, version)
            if not writer:
                writer = csv.DictWriter(output, fieldnames=list(rows[0]))
                writer.writeheader()
            writer.writerows(rows)
            print(version, json.dumps({k: v for k, v in report[version].items() if k != 'references_only'}, indent=2))
    args.out.with_suffix('.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
