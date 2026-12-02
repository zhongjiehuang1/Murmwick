#!/usr/bin/env python3
"""Time the final voice QA turn and replay saved events and PCM without a network."""

import argparse
import json
import math
import re
import wave
from array import array
from pathlib import Path
from sys import byteorder


SAMPLE_RATE = 24_000
DEFAULT_LIMIT = 90.0
PLAYBACK_QUIET = 8.0
NUMERALS = "0-9零〇一二两三四五六七八九十百千万"
NUMBER = rf"[{NUMERALS}]+"
ANSWER_END = r"(?:个?人|(?=[。！？!?.,，；;]|$))"
ANSWER = re.compile(rf"{NUMBER}个?人|(?:^|等于|总共|一共){NUMBER}{ANSWER_END}")
EXPECTED_ANSWER = re.compile(rf"(?<![{NUMERALS}])(?:40|四十){ANSWER_END}")
ACKNOWLEDGMENT = re.compile(r"(?:我|让我)?(?:先)?(?:算|看|想|查|核对)一下")


def pcm_frame(pcm):
    """Return duration and whether the PCM frame contains audible samples."""
    samples = array("h", pcm)
    if byteorder == "big":
        samples.byteswap()
    return len(samples) / SAMPLE_RATE, any(abs(value) > 550 for value in samples[::10])


class FollowupTiming:
    """Track the final arithmetic follow-up shared by live and offline QA."""

    def __init__(self, started_at, limit=DEFAULT_LIMIT, quiet=PLAYBACK_QUIET):
        if not math.isfinite(limit) or limit <= 0:
            raise ValueError("The final turn needs a positive finite time limit")
        self.started_at = started_at
        self.limit = limit
        self.deadline = started_at + limit
        self.quiet = quiet
        self.input_sent_at = None
        self.last_input_fragment_at = None
        self.reasoning_id = None
        self.reasoning_status = None
        self.reasoning_started_at = None
        self.result_ready_at = None
        self.playout_cursor = started_at
        self._reset_answer()

    def _reset_answer(self):
        self.transcript = ""
        self.last_text_at = None
        self.first_audible_at = None
        self.last_audible_end = None

    def input_sent(self, at):
        self.input_sent_at = at

    def event(self, at, event):
        kind = event["type"]
        if kind == "session.input_transcript.delta" and event.get("delta", "").strip():
            self.last_input_fragment_at = at
        elif kind == "murmwick.live_reasoning":
            status, delegation = event.get("status"), event.get("delegationId")
            if status == "thinking" and delegation and delegation != self.reasoning_id:
                self.reasoning_id = delegation
                self.reasoning_status = status
                self.reasoning_started_at = at
                self.result_ready_at = None
                self._reset_answer()
            elif delegation and delegation == self.reasoning_id and self.reasoning_status == "thinking":
                if status in ("completed", "failed", "cancelled"):
                    self.reasoning_status = status
                    if status == "completed":
                        self.result_ready_at = at
        elif kind == "session.output_transcript.delta" and self.reasoning_status != "thinking":
            text = event.get("delta", "")
            self.transcript += text
            if text.strip():
                self.last_text_at = at

    def audio(self, at, duration, audible):
        # Silent packets still move the playback cursor. Only audible packets
        # extend the answer's playback window, so continuous silence can drain.
        self.playout_cursor = max(at, self.playout_cursor) + duration
        if audible and self.reasoning_status != "thinking":
            if self.first_audible_at is None:
                self.first_audible_at = at
            self.last_audible_end = self.playout_cursor

    def _has_answer(self):
        text = re.sub(r"\s+", "", self.transcript)
        if ANSWER.search(text):
            return True
        return self.result_ready_at is not None and len(ACKNOWLEDGMENT.sub("", text).strip("。！!?.,，")) >= 12

    def _phase(self, at):
        if self.input_sent_at is None:
            return "reasoning", "sending_question"
        if self.reasoning_status == "thinking":
            return "reasoning", "waiting_for_result"
        if self.result_ready_at is None and not self._has_answer():
            detail = self.reasoning_status or "waiting_for_delegation"
            return "reasoning", detail
        if self.last_audible_end is None:
            return "playback", "no_audible_audio"
        if not self._has_answer():
            return "playback", "no_answer_transcript"
        if self.last_audible_end > at:
            return "playback", "audio_still_queued"
        return "playback", "waiting_for_quiet"

    def poll(self, at):
        if (self.input_sent_at is not None and self.reasoning_status != "thinking" and
                self.last_audible_end is not None and self.last_text_at is not None and self._has_answer()):
            finished_at = max(self.last_audible_end, self.last_text_at, self.input_sent_at) + self.quiet
            if finished_at <= min(at, self.deadline):
                return self.report(finished_at, "completed")
        if at >= self.deadline:
            return self.report(self.deadline, "timeout")
        return None

    def report(self, at, status):
        phase, detail = self._phase(at)

        def relative(value):
            return None if value is None else round(value - self.started_at, 3)

        return {
            "status": status,
            "phase": phase,
            "detail": "audio_drained" if status == "completed" else detail,
            "elapsed_s": relative(at),
            "limit_s": self.limit,
            "question_audio_sent_s": relative(self.input_sent_at),
            "last_question_fragment_s": relative(self.last_input_fragment_at),
            "reasoning_status": self.reasoning_status,
            "reasoning_started_s": relative(self.reasoning_started_at),
            "result_ready_s": relative(self.result_ready_at),
            "first_reply_audio_s": relative(self.first_audible_at),
            "last_reply_playout_end_s": relative(self.last_audible_end),
            "answer_transcript": self.transcript.strip(),
            "expected_answer_matched": bool(EXPECTED_ANSWER.search(re.sub(r"\s+", "", self.transcript))),
        }


def read_trace(path):
    return json.loads(path.read_text(encoding="utf-8"))


def final_turn_start(trace):
    return next(turn["wall_ms"] / 1000 for turn in reversed(trace["injected"]) if turn["sample"] == "follow-zh")


def frames_from_wav(path, earliest=0):
    with wave.open(str(path), "rb") as recording:
        if (recording.getframerate(), recording.getsampwidth(), recording.getnchannels()) != (SAMPLE_RATE, 2, 1):
            raise ValueError(f"{path} must be 24 kHz mono 16-bit PCM")
        frame_size = SAMPLE_RATE // 10
        first_frame = min(recording.getnframes(), max(0, int(earliest * 10) * frame_size))
        recording.setpos(first_frame)
        while pcm := recording.readframes(frame_size):
            at = first_frame / SAMPLE_RATE
            duration, audible = pcm_frame(pcm)
            yield at, duration, audible
            first_frame += len(pcm) // 2


def timeline(trace, wav, start):
    timed_audio = any(e["type"] == "session.output_audio.delta" and "pcm_bytes" in e for e in trace["trace"])
    events = [(e["time_ms"] / 1000, e) for e in trace["trace"] if e["time_ms"] / 1000 >= start]
    if not timed_audio:
        # Early captures saved PCM in a separate WAV without packet timestamps.
        ready_at = next(e["time_ms"] / 1000 for e in trace["trace"] if e["type"] == "murmwick.ready")
        events.extend((ready_at + at, {"type": "pcm", "duration": duration, "audible": audible})
                      for at, duration, audible in frames_from_wav(wav, start - ready_at) if ready_at + at >= start)
    return sorted(events, key=lambda item: item[0])


def replay(events, start, sent_at, limit, end=None):
    timing = FollowupTiming(start, limit)
    for at, event in sorted([*events, (sent_at, {"type": "question_sent"})], key=lambda item: item[0]):
        if end is not None and at > end:
            break
        if state := timing.poll(at):
            return state
        if event["type"] == "pcm":
            timing.audio(at, event["duration"], event["audible"])
        elif event["type"] == "session.output_audio.delta" and "pcm_bytes" in event:
            timing.audio(at, event["pcm_bytes"] / (2 * SAMPLE_RATE), event["audible"])
        elif event["type"] == "question_sent":
            timing.input_sent(at)
        else:
            timing.event(at, event)
    stop_at = timing.deadline if end is None else end
    return timing.poll(stop_at) or timing.report(stop_at, "recording_ended")


def input_duration(path):
    with wave.open(str(path), "rb") as recording:
        seconds = recording.getnframes() / recording.getframerate()
    # The live harness sends 80 ms chunks and appends eight silent frames.
    return math.ceil(seconds / 0.08) * 0.08 + 8 * 0.08


def replay_cases(original_path, answer_path, question_audio, limit, mock_delay):
    if not math.isfinite(mock_delay) or mock_delay < 0:
        raise ValueError("The simulated delay must be nonnegative and finite")
    trace = read_trace(original_path)
    start = final_turn_start(trace)
    original = timeline(trace, original_path.with_suffix(".wav"), start)
    sent_offset = (trace.get("followup") or {}).get("question_audio_sent_s")
    sent_at = start + (sent_offset if sent_offset is not None else input_duration(question_audio))
    thinking_at, thinking = next((at, e) for at, e in original
                                 if e["type"] == "murmwick.live_reasoning" and e["status"] == "thinking")
    ready_at = thinking_at + mock_delay
    completed = {"type": "murmwick.live_reasoning", "status": "completed", "delegationId": thinking["delegationId"]}

    answer_trace = read_trace(answer_path)
    answer = timeline(answer_trace, answer_path.with_suffix(".wav"), final_turn_start(answer_trace))
    release_at = next(at for at, e in answer if e["type"] == "murmwick.live_reasoning" and e["status"] == "completed")
    reply = [(ready_at + at - release_at, e) for at, e in answer if at >= release_at and
             e["type"] in ("session.output_transcript.delta", "session.output_audio.delta", "pcm")]
    with_result = [*original, (ready_at, completed)]
    return {
        "original_recording": replay(original, start, sent_at, limit, trace["session_s"]),
        "slow_backend": replay([*with_result, *reply], start, sent_at, limit),
        "reasoning_timeout": replay(original, start, sent_at, limit),
        "playback_timeout": replay(with_result, start, sent_at, limit),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("original", type=Path, help="Pro trace JSON, next to its output WAV")
    parser.add_argument("answer", type=Path, help="completed trace JSON and WAV to use as the simulated answer")
    parser.add_argument("--question-audio", type=Path, help="the recorded follow-up input WAV (default: follow-zh.wav)")
    parser.add_argument("--limit", type=float, default=DEFAULT_LIMIT, help="final turn timeout in seconds")
    parser.add_argument("--mock-delay", type=float, default=30.0, help="seconds from delegation to the simulated result")
    parser.add_argument("--output", type=Path, help="optional path for the JSON report")
    args = parser.parse_args(argv)
    report = replay_cases(args.original, args.answer, args.question_audio or args.original.with_name("follow-zh.wav"),
                          args.limit, args.mock_delay)
    data = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        args.output.write_text(data + "\n", encoding="utf-8")
    print(data)


if __name__ == "__main__":
    main()
