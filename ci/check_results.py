#!/usr/bin/env python3
"""Fails the build unless the emulator test passed its main checks."""
import json
import sys

REQUIRED = [
    "finished", "no_internet_permission", "service_foreground", "buttons_move_fine_level",
    "steps_set", "in_between_levels_used", "speaker_meter_works", "each_step_louder", "panel_shown",
    "no_crash", "no_crash_after_shizuku", "keys_reach_app", "no_press_leaks", "found_playing_app", "cut_matches_target",
    "each_step_quieter_going_down", "same_loudness_up_and_down", "no_jump_during_a_press",
    "no_jump_on_quick_presses", "keeps_level_when_phone_nudges_step", "follows_outside_change",
    "even_steps_going_up", "even_steps_going_down", "each_press_moves_chosen_steps", "report_copies",
]
r = json.load(open(sys.argv[1]))
checks = r.get("checks", {})
for k, v in sorted(checks.items()):
    print(("PASS " if v else "FAIL ") + k + ("" if k in REQUIRED else " (information only)"))
for n in r.get("notes", []):
    print("note:", n)
missing = [k for k in REQUIRED if not checks.get(k)]
if missing:
    print("Failed:", ", ".join(missing))
    sys.exit(1)
