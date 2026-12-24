"""Correlate launcher selection with runtime observations, never inferred feature success."""
import json
from pathlib import Path
import re

from .build import BOT


EVENT = 'I DOTNET [STS2Mobile] [ModLoad] '
# An initializer may catch a missing API and return normally. Require an
# explicit failure tagged with the MOD ID, never a nearby untagged exception.
FEATURE_FAILURE = re.compile(
    r'^(?:E|W) godot \[(?:ERROR|WARN)\] \[([^\]]+)\] .*?'
    r'\b(?:unsupported game API|(?:was |were )?not installed|failed to (?:install|apply|initialize)\b)', re.I)
REPLAY_FAILURE = re.compile(r'^I DOTNET \[STS2Mobile\] DeferredModPatchQueue: failed to replay deferred patch .* during ([^:]+):')


def mod_load_report(directory: Path) -> dict:
    manifest = json.loads((directory / 'launcher.json').read_text())
    selected = {m['id'].casefold(): m for m in manifest['mods'] if m['enabled'] and m['id'] != BOT}
    observed, issues = {}, {}
    log = directory / 'sts2.log'
    if selected and log.is_file():
        with log.open(errors='replace') as lines:
            for number, line in enumerate(lines, 1):
                if line.startswith('I Sts2Logcat collector started '):
                    observed.clear()
                    issues.clear()
                elif line.startswith(EVENT):
                    try:
                        event = json.loads(line[len(EVENT):])
                    except json.JSONDecodeError:  # Android can truncate long log records.
                        continue
                    if not isinstance(event, dict) or not isinstance(event.get('id'), str):
                        continue
                    key = event['id'].casefold()
                    if key in selected:
                        # Do not pick a winner among duplicate registrations.
                        observed[key] = (number, event) if key not in observed else None
                elif match := FEATURE_FAILURE.match(line) or REPLAY_FAILURE.match(line):
                    key = match[1].casefold()
                    if key in selected:
                        issues.setdefault(key, {}).setdefault('feature' if match.re is FEATURE_FAILURE else 'replay', number)

    rows = []
    for key, mod in selected.items():
        evidence = observed.get(key)
        row = {'id': mod['id'], 'version': mod.get('version'), 'status': 'unobserved'}
        if evidence:
            number, event = evidence
            row.update(line=number, loader=event)
            if event.get('degraded') is True or event.get('registered') is False:
                row['status'] = 'degraded'
            elif event.get('degraded') is False and event.get('registered') is True:
                row['status'] = 'observed'
        if key in issues:
            row.update(status='degraded', error_lines=issues[key])
        rows.append(row)
    counts = {'selected': len(rows), 'observed': 0, 'degraded': 0, 'unobserved': 0}
    for row in rows:
        counts[row['status']] += 1
    return {'mods': rows, 'counts': counts}
