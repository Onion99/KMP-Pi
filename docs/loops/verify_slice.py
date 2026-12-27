#!/usr/bin/env python3
"""
Deterministic zero-dependency verifier for the Godot 4 Horror Game Loop
(`godot-horror-tga-studio`).

Stages:
  --stage bootstrap     Verify design bible, roadmap, Godot skeleton, and parallel cwds.
  --stage narrative     Verify narrative_spec.md & puzzle_graph.json (DAG, rules, beats).
  --stage logic         Verify GDScript sources, scene files, contracts, and optional Godot check.
  --stage ui_art        Verify ui_art/manifest.json, real PNG entropy (anti-placeholder), shaders.
  --stage midi          Verify audio_midi/manifest.json, real SMF Type-1 MIDI binary structure.
  --stage integration   Verify cross-module res:// references, manifests, and Godot headless check.
  --stage gold_master   Verify all slices in CHAPTER_ROADMAP.json + full integration checks.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import wave
import zlib
from pathlib import Path
from typing import Any


ROOT = Path(__file__).resolve().parent.parent


class VerificationError(Exception):
    pass


def fail(errors: list[str], msg: str) -> None:
    errors.append(msg)


def load_json(path: Path, errors: list[str]) -> Any:
    if not path.is_file():
        fail(errors, f"Missing JSON file: {path.relative_to(ROOT)}")
        return None
    try:
        return json.loads(path.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        fail(errors, f"Invalid JSON in {path.relative_to(ROOT)}: {exc}")
        return None


def discover_active_slices(errors: list[str]) -> list[str]:
    slices_dir = ROOT / "design" / "slices"
    if not slices_dir.is_dir():
        return []
    return sorted(p.name for p in slices_dir.iterdir() if p.is_dir())


def resolve_target_slice(explicit_slice: str | None, errors: list[str]) -> str:
    if explicit_slice:
        return explicit_slice
    env_slice = os.environ.get("PI_LOOP_SLICE", "").strip()
    if env_slice:
        return env_slice
    existing = discover_active_slices(errors)
    if existing:
        return existing[-1]
    return "slice_01"


# ---------------------------------------------------------------------------
# Stage: bootstrap
# ---------------------------------------------------------------------------
def verify_bootstrap(errors: list[str]) -> None:
    required_files = [
        ROOT / "design" / "GAME_BIBLE.md",
        ROOT / "design" / "CHAPTER_ROADMAP.json",
        ROOT / "design" / "SENSORY_CURVE.md",
        ROOT / "project.godot",
        ROOT / "tools" / "verify_slice.py",
    ]
    for f in required_files:
        if not f.is_file() or f.stat().st_size == 0:
            fail(errors, f"Missing or empty bootstrap file: {f.relative_to(ROOT)}")

    required_dirs = [
        ROOT / "scenes",
        ROOT / "scripts",
        ROOT / "ui_art",
        ROOT / "audio_midi",
    ]
    for d in required_dirs:
        if not d.is_dir():
            fail(errors, f"Missing required workspace directory: {d.relative_to(ROOT)}")

    roadmap = load_json(ROOT / "design" / "CHAPTER_ROADMAP.json", errors)
    if isinstance(roadmap, dict):
        slices = roadmap.get("slices")
        if not isinstance(slices, list) or len(slices) < 1:
            fail(errors, "CHAPTER_ROADMAP.json must contain a non-empty 'slices' list.")
    elif roadmap is not None:
        fail(errors, "CHAPTER_ROADMAP.json root must be a JSON object.")

    proj = ROOT / "project.godot"
    if proj.is_file():
        text = proj.read_text(encoding="utf-8", errors="replace")
        if "config_version=5" not in text:
            fail(errors, "project.godot must declare Godot 4 config_version=5.")


# ---------------------------------------------------------------------------
# Stage: narrative
# ---------------------------------------------------------------------------
def verify_dag_acyclic(nodes: list[dict[str, Any]], errors: list[str], label: str) -> None:
    adj: dict[str, list[str]] = {}
    ids: set[str] = set()
    for n in nodes:
        nid = str(n.get("id", "")).strip()
        if not nid:
            fail(errors, f"{label}: node missing 'id'.")
            continue
        ids.add(nid)
        triggers = n.get("triggers") or n.get("next") or []
        if isinstance(triggers, str):
            triggers = [triggers]
        adj[nid] = [str(t) for t in triggers]

    state: dict[str, int] = {}  # 0=unvisited, 1=visiting, 2=done

    def dfs(u: str) -> bool:
        state[u] = 1
        for v in adj.get(u, []):
            if v not in ids:
                fail(errors, f"{label}: node '{u}' references unknown trigger target '{v}'.")
                continue
            if state.get(v, 0) == 1:
                fail(errors, f"{label}: cycle detected involving '{u}' -> '{v}'.")
                return False
            if state.get(v, 0) == 0 and not dfs(v):
                return False
        state[u] = 2
        return True

    for nid in ids:
        if state.get(nid, 0) == 0:
            dfs(nid)


def verify_narrative(slice_id: str, errors: list[str]) -> None:
    sdir = ROOT / "design" / "slices" / slice_id
    spec = sdir / "narrative_spec.md"
    if not spec.is_file() or spec.stat().st_size < 400:
        fail(errors, f"{slice_id}: narrative_spec.md is missing or too short (<400 bytes).")

    graph = load_json(sdir / "puzzle_graph.json", errors)
    if not isinstance(graph, dict):
        return

    rules = graph.get("covenant_rules")
    if not isinstance(rules, list) or len(rules) < 3:
        fail(errors, f"{slice_id}: puzzle_graph.json must define at least 3 'covenant_rules'.")

    panels = graph.get("panels")
    if not isinstance(panels, list) or len(panels) < 3:
        fail(errors, f"{slice_id}: puzzle_graph.json must define at least 3 'panels'.")

    overlaps = graph.get("layer_overlaps")
    if not isinstance(overlaps, list) or len(overlaps) < 1:
        fail(errors, f"{slice_id}: puzzle_graph.json must define at least 1 'layer_overlaps' entry.")

    rewind_sec = graph.get("rewind_timeline_sec", 0)
    if not isinstance(rewind_sec, (int, float)) or rewind_sec < 60:
        fail(errors, f"{slice_id}: 'rewind_timeline_sec' must be >= 60 (recommended 240).")

    chain = graph.get("possession_chain")
    if not isinstance(chain, list) or len(chain) < 3:
        fail(errors, f"{slice_id}: 'possession_chain' must contain at least 3 chained object events.")
    else:
        verify_dag_acyclic(chain, errors, f"{slice_id}.possession_chain")

    contradictions = graph.get("contradictions")
    if not isinstance(contradictions, list) or len(contradictions) < 1:
        fail(errors, f"{slice_id}: 'contradictions' must define at least 1 Ace-Attorney-style objection pair.")

    beats = graph.get("sensory_beats")
    if not isinstance(beats, list) or len(beats) < 5:
        fail(errors, f"{slice_id}: 'sensory_beats' must cover at least 5 escalating tension beats (stages 0..4).")
    else:
        stages = {int(b["stage"]) for b in beats if isinstance(b, dict) and "stage" in b}
        if not {0, 1, 2, 3, 4}.issubset(stages):
            fail(errors, f"{slice_id}: 'sensory_beats' must include stages 0, 1, 2, 3, and 4 (found {sorted(stages)}).")

    solvable = graph.get("solvable_path")
    if not solvable:
        fail(errors, f"{slice_id}: 'solvable_path' proof must be present and non-empty.")


# ---------------------------------------------------------------------------
# Stage: logic
# ---------------------------------------------------------------------------
def verify_logic(slice_id: str, errors: list[str]) -> None:
    gd_files = list((ROOT / "scripts").rglob("*.gd")) if (ROOT / "scripts").is_dir() else []
    if len(gd_files) < 2:
        fail(errors, "Expected at least 2 GDScript files under scripts/ (e.g. SensoryDirector + mechanics).")

    for gd in gd_files:
        text = gd.read_text(encoding="utf-8", errors="replace")
        if not text.strip():
            fail(errors, f"Empty GDScript file: {gd.relative_to(ROOT)}")

    slice_scene = ROOT / "scenes" / "slices" / f"{slice_id}.tscn"
    if not slice_scene.is_file():
        fail(errors, f"Missing slice scene: {slice_scene.relative_to(ROOT)}")

    for contract in [ROOT / "ui_art" / "_slice_contract.md", ROOT / "audio_midi" / "_slice_contract.md"]:
        if not contract.is_file() or contract.stat().st_size < 120:
            fail(errors, f"Missing or too brief handoff contract: {contract.relative_to(ROOT)}")

    run_optional_godot_check(errors)


# ---------------------------------------------------------------------------
# Stage: ui_art (runs from either ROOT or ROOT/ui_art)
# ---------------------------------------------------------------------------
def inspect_png(path: Path, errors: list[str]) -> None:
    data = path.read_bytes()
    if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n":
        fail(errors, f"Invalid PNG signature: {path.relative_to(ROOT)}")
        return
    ihdr_len = struct.unpack(">I", data[8:12])[0]
    if data[12:16] != b"IHDR" or ihdr_len != 13:
        fail(errors, f"Corrupt PNG IHDR chunk: {path.relative_to(ROOT)}")
        return
    width, height, bit_depth, color_type = struct.unpack(">IIBB", data[16:26])
    if width < 64 or height < 64:
        fail(errors, f"PNG too small ({width}x{height} < 64x64): {path.relative_to(ROOT)}")
        return

    # Decompress IDAT payload and reject flat single-color placeholder rectangles.
    pos = 8
    idat = bytearray()
    while pos + 8 <= len(data):
        length = struct.unpack(">I", data[pos : pos + 4])[0]
        ctype = data[pos + 4 : pos + 8]
        chunk_data = data[pos + 8 : pos + 8 + length]
        pos += 12 + length
        if ctype == b"IDAT":
            idat.extend(chunk_data)
        elif ctype == b"IEND":
            break
    try:
        raw = zlib.decompress(bytes(idat))
    except Exception as exc:
        fail(errors, f"Corrupt PNG IDAT stream in {path.relative_to(ROOT)}: {exc}")
        return

    # Sample bytes across scanlines to detect flat-fill placeholders.
    sample = raw[: min(len(raw), 65536)]
    if len(set(sample)) < 6:
        fail(
            errors,
            f"PNG appears to be a flat/single-color placeholder ({len(set(sample))} unique byte values): "
            f"{path.relative_to(ROOT)}",
        )


def verify_ui_art(slice_id: str, errors: list[str]) -> None:
    ui_dir = ROOT / "ui_art"
    manifest = load_json(ui_dir / "manifest.json", errors)
    if not isinstance(manifest, dict):
        return

    images = manifest.get("images")
    if not isinstance(images, list) or len(images) < 3:
        fail(errors, "ui_art/manifest.json must list at least 3 generated image assets.")
    else:
        for item in images:
            rel = item["path"] if isinstance(item, dict) else str(item)
            img_path = (ui_dir / rel).resolve()
            if not img_path.is_file():
                fail(errors, f"Missing image listed in ui_art/manifest.json: ui_art/{rel}")
            elif img_path.suffix.lower() == ".png":
                inspect_png(img_path, errors)

    shaders = manifest.get("shaders")
    if not isinstance(shaders, list) or len(shaders) < 1:
        fail(errors, "ui_art/manifest.json must list at least 1 Godot .gdshader for psychological feedback.")
    else:
        for item in shaders:
            rel = item["path"] if isinstance(item, dict) else str(item)
            sh_path = (ui_dir / rel).resolve()
            if not sh_path.is_file():
                fail(errors, f"Missing shader listed in ui_art/manifest.json: ui_art/{rel}")
            else:
                text = sh_path.read_text(encoding="utf-8", errors="replace")
                if "shader_type" not in text:
                    fail(errors, f"Invalid Godot shader (missing shader_type): ui_art/{rel}")


# ---------------------------------------------------------------------------
# Stage: midi (byte-level SMF Type-1 validator + WAV sanity)
# ---------------------------------------------------------------------------
def read_vlq(buf: bytes, pos: int) -> tuple[int, int]:
    val = 0
    for _ in range(4):
        if pos >= len(buf):
            raise VerificationError("Unexpected EOF reading MIDI VLQ")
        b = buf[pos]
        pos += 1
        val = (val << 7) | (b & 0x7F)
        if not (b & 0x80):
            return val, pos
    raise VerificationError("MIDI VLQ exceeded 4 bytes")


def inspect_smf_midi(path: Path, errors: list[str]) -> dict[str, Any]:
    info: dict[str, Any] = {
        "format": -1,
        "tracks": 0,
        "tpqn": 0,
        "notes": 0,
        "tempo_changes": 0,
        "time_sigs": [],
        "pitch_bends": 0,
        "max_gap_ticks": 0,
    }
    data = path.read_bytes()
    if len(data) < 14 or data[:4] != b"MThd":
        fail(errors, f"Invalid MIDI header (expected MThd): {path.relative_to(ROOT)}")
        return info

    hdr_len, fmt, ntracks, division = struct.unpack(">IHHH", data[4:14])
    if hdr_len != 6 or fmt != 1 or ntracks < 3 or (division & 0x8000):
        fail(
            errors,
            f"MIDI {path.relative_to(ROOT)} must be SMF Type-1 with >=3 tracks and PPQN timing "
            f"(got format={fmt}, tracks={ntracks}, division={division}).",
        )
        return info

    info["format"] = fmt
    info["tracks"] = ntracks
    info["tpqn"] = division

    pos = 14
    parsed_tracks = 0
    all_note_intervals: list[tuple[int, int]] = []

    while pos + 8 <= len(data) and parsed_tracks < ntracks:
        chunk_id = data[pos : pos + 4]
        chunk_len = struct.unpack(">I", data[pos + 4 : pos + 8])[0]
        pos += 8
        end = pos + chunk_len
        if chunk_id != b"MTrk" or end > len(data):
            fail(errors, f"Corrupt MIDI track chunk in {path.relative_to(ROOT)}")
            return info

        parsed_tracks += 1
        tpos = pos
        abs_tick = 0
        running_status = 0
        active_notes: dict[tuple[int, int], int] = {}

        try:
            while tpos < end:
                delta, tpos = read_vlq(data, tpos)
                abs_tick += delta
                if tpos >= end:
                    break
                status = data[tpos]
                if status & 0x80:
                    tpos += 1
                    if status < 0xF0:
                        running_status = status
                else:
                    if not running_status:
                        raise VerificationError("Missing MIDI running status")
                    status = running_status

                if status == 0xFF:
                    meta_type = data[tpos]
                    tpos += 1
                    mlen, tpos = read_vlq(data, tpos)
                    mdata = data[tpos : tpos + mlen]
                    tpos += mlen
                    if meta_type == 0x51 and len(mdata) == 3:
                        info["tempo_changes"] += 1
                    elif meta_type == 0x58 and len(mdata) >= 2:
                        info["time_sigs"].append((mdata[0], 1 << mdata[1]))
                elif status in (0xF0, 0xF7):
                    slen, tpos = read_vlq(data, tpos)
                    tpos += slen
                else:
                    msg_type = status & 0xF0
                    ch = status & 0x0F
                    if msg_type in (0xC0, 0xD0):
                        tpos += 1
                    else:
                        d1 = data[tpos]
                        d2 = data[tpos + 1]
                        tpos += 2
                        if msg_type == 0x90 and d2 > 0:
                            info["notes"] += 1
                            active_notes[(ch, d1)] = abs_tick
                        elif msg_type == 0x80 or (msg_type == 0x90 and d2 == 0):
                            start_t = active_notes.pop((ch, d1), None)
                            if start_t is not None and abs_tick >= start_t:
                                all_note_intervals.append((start_t, abs_tick))
                        elif msg_type == 0xE0:
                            info["pitch_bends"] += 1
        except Exception as exc:
            fail(errors, f"Failed parsing MIDI track {parsed_tracks} in {path.relative_to(ROOT)}: {exc}")
            return info
        pos = end

    if parsed_tracks != ntracks:
        fail(errors, f"MIDI {path.relative_to(ROOT)} declared {ntracks} tracks but parsed {parsed_tracks}.")
    if info["notes"] < 24:
        fail(errors, f"MIDI {path.relative_to(ROOT)} has too few note events ({info['notes']} < 24).")
    if info["tempo_changes"] < 1:
        fail(errors, f"MIDI {path.relative_to(ROOT)} missing Tempo meta event (0x51).")

    # Compute largest global silence gap between merged active note intervals.
    if all_note_intervals:
        all_note_intervals.sort()
        merged_start, merged_end = all_note_intervals[0]
        max_gap = 0
        for s, e in all_note_intervals[1:]:
            if s > merged_end:
                max_gap = max(max_gap, s - merged_end)
                merged_start, merged_end = s, e
            else:
                merged_end = max(merged_end, e)
        info["max_gap_ticks"] = max_gap

    return info


def verify_midi(slice_id: str, errors: list[str]) -> None:
    audio_dir = ROOT / "audio_midi"
    manifest = load_json(audio_dir / "manifest.json", errors)
    if not isinstance(manifest, dict):
        return

    midis = manifest.get("midi_files")
    if not isinstance(midis, list) or len(midis) < 1:
        fail(errors, "audio_midi/manifest.json must list at least 1 SMF Type-1 .mid file.")
    else:
        any_silence_drop = False
        any_tension_bend = False
        for item in midis:
            rel = item["path"] if isinstance(item, dict) else str(item)
            mpath = (audio_dir / rel).resolve()
            if not mpath.is_file():
                fail(errors, f"Missing MIDI file listed in audio_midi/manifest.json: audio_midi/{rel}")
                continue
            info = inspect_smf_midi(mpath, errors)
            if info["pitch_bends"] > 0:
                any_tension_bend = True
            if info["tpqn"] > 0 and info["max_gap_ticks"] >= int(info["tpqn"] * 0.5):
                any_silence_drop = True
        if not any_tension_bend:
            fail(errors, "MIDI suite must include PitchBend events (Shepard/microtonal horror tension).")
        if not any_silence_drop:
            fail(errors, "MIDI suite must include at least one intentional Silence Drop gap (>= 0.5 beat).")

    wavs = manifest.get("rendered_wavs", [])
    if isinstance(wavs, list):
        for item in wavs:
            rel = item["path"] if isinstance(item, dict) else str(item)
            wpath = (audio_dir / rel).resolve()
            if not wpath.is_file():
                fail(errors, f"Missing rendered WAV listed in manifest: audio_midi/{rel}")
                continue
            try:
                with wave.open(str(wpath), "rb") as wf:
                    if wf.getnframes() <= 0 or wf.getframerate() < 22050:
                        fail(errors, f"Invalid WAV audio parameters: audio_midi/{rel}")
            except Exception as exc:
                fail(errors, f"Corrupt WAV audio {wpath.relative_to(ROOT)}: {exc}")

    bridge = manifest.get("godot_bridge")
    if not bridge or not (audio_dir / str(bridge)).is_file():
        fail(errors, "audio_midi/manifest.json must reference an existing Godot bridge script ('godot_bridge').")


# ---------------------------------------------------------------------------
# Stage: integration & gold_master
# ---------------------------------------------------------------------------
RES_REF_RE = re.compile(r'res://([A-Za-z0-9_./\-]+)')


def verify_res_references(errors: list[str]) -> None:
    scan_dirs = [ROOT / "scenes", ROOT / "scripts", ROOT / "ui_art", ROOT / "audio_midi"]
    for sdir in scan_dirs:
        if not sdir.is_dir():
            continue
        for path in sdir.rglob("*"):
            if path.suffix.lower() not in {".tscn", ".tres", ".gd", ".json"}:
                continue
            text = path.read_text(encoding="utf-8", errors="replace")
            for match in RES_REF_RE.finditer(text):
                rel = match.group(1)
                if "*" in rel or "<" in rel:
                    continue
                target = ROOT / rel
                if not target.exists():
                    fail(errors, f"Broken res:// reference '{match.group(0)}' in {path.relative_to(ROOT)}")


def run_optional_godot_check(errors: list[str]) -> None:
    godot = shutil.which("godot4") or shutil.which("godot")
    if not godot:
        return
    try:
        proc = subprocess.run(
            [godot, "--headless", "--path", str(ROOT), "--quit"],
            capture_output=True,
            text=True,
            timeout=90,
        )
        if proc.returncode != 0:
            tail = (proc.stderr or proc.stdout or "").strip()[-1500:]
            fail(errors, f"Godot headless verification failed (exit={proc.returncode}): {tail}")
    except Exception as exc:
        fail(errors, f"Failed to execute Godot headless check: {exc}")


def verify_integration(slice_id: str, errors: list[str]) -> None:
    verify_bootstrap(errors)
    verify_narrative(slice_id, errors)
    verify_logic(slice_id, errors)
    verify_ui_art(slice_id, errors)
    verify_midi(slice_id, errors)
    verify_res_references(errors)


def verify_gold_master(errors: list[str]) -> None:
    verify_bootstrap(errors)
    roadmap = load_json(ROOT / "design" / "CHAPTER_ROADMAP.json", errors)
    if not isinstance(roadmap, dict):
        return
    slices = roadmap.get("slices", [])
    if not slices:
        fail(errors, "Gold Master check failed: CHAPTER_ROADMAP.json has no slices.")
        return
    for entry in slices:
        sid = entry["id"] if isinstance(entry, dict) else str(entry)
        verify_narrative(sid, errors)
        slice_scene = ROOT / "scenes" / "slices" / f"{sid}.tscn"
        if not slice_scene.is_file():
            fail(errors, f"Gold Master missing playable scene for '{sid}': {slice_scene.relative_to(ROOT)}")
    verify_ui_art("gold_master", errors)
    verify_midi("gold_master", errors)
    verify_res_references(errors)
    run_optional_godot_check(errors)


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify Godot 4 TGA Horror Loop artifacts.")
    parser.add_argument(
        "--stage",
        required=True,
        choices=["bootstrap", "narrative", "logic", "ui_art", "midi", "integration", "gold_master"],
    )
    parser.add_argument("--slice", default=None, help="Optional slice_id override.")
    args = parser.parse_args()

    errors: list[str] = []
    slice_id = resolve_target_slice(args.slice, errors)

    if args.stage == "bootstrap":
        verify_bootstrap(errors)
    elif args.stage == "narrative":
        verify_narrative(slice_id, errors)
    elif args.stage == "logic":
        verify_logic(slice_id, errors)
    elif args.stage == "ui_art":
        verify_ui_art(slice_id, errors)
    elif args.stage == "midi":
        verify_midi(slice_id, errors)
    elif args.stage == "integration":
        verify_integration(slice_id, errors)
    elif args.stage == "gold_master":
        verify_gold_master(errors)

    if errors:
        print(f"[FAIL] stage={args.stage} slice={slice_id} ({len(errors)} issue(s))", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"[PASS] stage={args.stage} slice={slice_id}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
