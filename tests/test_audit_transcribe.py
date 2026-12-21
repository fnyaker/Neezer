# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The transcription queue, where the audit found it wrong.

* « Les 10 derniers » meant the ten newest episodes NOT YET transcribed: each
  pass of the runner queued ten older ones, until the whole show was done.
* A stop, a detected language or an error wrote the WHOLE row back, over what
  the other thread had just written (``done_ms``, ``cancel_requested``).
* An exception in the engine's poll loop left whisper running, ungated.
* A server with no engine of its own but an enrolled PC never refilled its
  backlog after the first hundred rows.
* A work directory that could not be created stranded the row in ``running``.
* One sidecar holding ``NaN`` ended the whole ``transcribe rebuild``.
"""

import subprocess
import sys
import unittest
from unittest import mock

from neezer.db import (
    Meta,
    PodcastTranscript,
    PodcastTranscriptSegment,
    TranscribeWorker,
)
from neezer.transcribe import engine, job, runner, sidecar

from .test_transcribe import _Base, count_statements


def _ready_all():
    PodcastTranscript.update(status="ready").execute()


class RecentBacklogTestCase(_Base):
    def _show(self, episodes, mode):
        self.config.TRANSCRIBE = dict(self.config.TRANSCRIBE, daily_minutes=0)
        channel = self.channel(auto_transcribe=True)
        rows = [
            self.episode(number=n, duration=60, channel=channel)
            for n in range(1, episodes + 1)
        ]
        Meta.create(key="tr.bl." + str(channel.id)[:24], value=mode)
        return channel, rows

    def test_the_ten_newest_stay_ten(self):
        channel, _rows = self._show(25, "recent")
        first = job.queue_backlog(channel=channel, backlog="recent", app=self.config)
        self.assertEqual(first["queued"], 10)
        _ready_all()
        # The runner's pass after each job, and every idle poll.
        self.assertEqual(job.resume_auto(self.config), 0)
        self.assertEqual(job.resume_auto(self.config), 0)
        self.assertEqual(PodcastTranscript.select().count(), 10)

    def test_the_ten_are_the_newest_episodes(self):
        channel, rows = self._show(25, "recent")
        job.queue_backlog(channel=channel, backlog="recent", app=self.config)
        queued = {str(t.episode_id) for t in PodcastTranscript.select()}
        self.assertEqual(queued, {str(e.id) for e in rows[-10:]})

    def test_a_new_episode_of_a_recent_show_is_still_picked_up(self):
        channel, _rows = self._show(12, "recent")
        job.queue_backlog(channel=channel, backlog="recent", app=self.config)
        _ready_all()
        newest = self.episode(number=20, duration=60, channel=channel)
        self.assertEqual(job.resume_auto(self.config), 1)
        self.assertEqual(
            PodcastTranscript.get(PodcastTranscript.episode == newest.id).status,
            "queued",
        )

    def test_everything_still_means_everything(self):
        channel, _rows = self._show(25, "all")
        first = job.queue_backlog(channel=channel, backlog="all", app=self.config, limit=10)
        # The summary names what was skipped and why: CI once saw 22 left instead
        # of 15 (run 50913191806) with nothing to say which half went wrong.
        self.assertEqual(first["queued"], 10, first)
        self.assertEqual(PodcastTranscript.select().count(), 10)
        _ready_all()
        self.assertEqual(job.resume_auto(self.config), 15)
        self.assertEqual(PodcastTranscript.select().count(), 25)


class TargetedWriteTestCase(_Base):
    """Each writer changes its own columns; the other thread's stay."""

    def _running(self):
        episode = self.episode(duration=1300)
        job.enqueue(episode.id, app=self.config)
        self.assertIsNotNone(job.claim_inline(self.config))
        return episode

    def _between(self, change):
        """Run ``change`` right after the writer read the row, before it writes."""
        read = job._transcript_of

        def reading(episode_id):
            row = read(episode_id)
            change()
            return row

        return mock.patch.object(job, "_transcript_of", side_effect=reading)

    def _chunk_lands(self, episode):
        def change():
            PodcastTranscript.update(done_ms=600_000, n_segments=2).where(
                PodcastTranscript.episode == episode.id
            ).execute()

        return change

    def test_a_stop_keeps_the_chunk_the_runner_just_wrote(self):
        episode = self._running()
        lands = self._chunk_lands(episode)
        with self._between(lands) as read:
            out = job.stop(episode.id, app=self.config)
        if not read.called:
            # The stop reads nothing first: the chunk lands right after it.
            lands()
        self.assertEqual(out["status"], "stopping")
        row = PodcastTranscript.get()
        self.assertTrue(row.cancel_requested)
        self.assertEqual((row.done_ms, row.n_segments), (600_000, 2))

    def test_a_detected_language_does_not_erase_a_stop(self):
        episode = self._running()

        def stop():
            PodcastTranscript.update(cancel_requested=True).where(
                PodcastTranscript.episode == episode.id
            ).execute()

        with self._between(stop):
            job.set_outcome(episode.id, language="en")
        row = PodcastTranscript.get()
        self.assertTrue(row.cancel_requested)
        self.assertEqual(row.language, "en")

    def test_an_error_keeps_the_chunk_the_runner_just_wrote(self):
        episode = self._running()
        with self._between(self._chunk_lands(episode)):
            job.mark_error(episode.id, "exit", "le moteur est tombé")
        row = PodcastTranscript.get()
        self.assertEqual(row.status, "error")
        self.assertEqual((row.done_ms, row.n_segments), (600_000, 2))

    def test_a_stopped_mark_keeps_the_chunk(self):
        episode = self._running()
        with self._between(self._chunk_lands(episode)):
            job.mark_stopped(episode.id)
        row = PodcastTranscript.get()
        self.assertEqual(row.status, "stopped")
        self.assertEqual((row.done_ms, row.n_segments), (600_000, 2))

    def test_a_stop_of_a_queued_row_is_still_immediate(self):
        episode = self.episode(duration=1300)
        job.enqueue(episode.id, app=self.config)
        self.assertEqual(job.stop(episode.id, app=self.config)["status"], "stopped")
        self.assertEqual(PodcastTranscript.get().status, "stopped")
        with self.assertRaises(job.QueueError):
            job.stop(episode.id, app=self.config)

    def test_a_worker_cannot_close_a_row_it_no_longer_leases(self):
        episode = self.episode(duration=1300)
        job.enqueue(episode.id, app=self.config)
        worker = TranscribeWorker.create(name="Bureau", kind="client", token="x")
        claim = job.claim_next(worker, app=self.config)
        # The row left `leased` behind the worker's back (a requeue, a stop).
        PodcastTranscript.update(status="stopped").execute()
        for close in (
            lambda: job.fail(episode.id, worker, claim["lease"], "exit", "x"),
            lambda: job.release(episode.id, worker, claim["lease"]),
        ):
            with self.assertRaises(job.LeaseError):
                close()
            self.assertEqual(PodcastTranscript.get().status, "stopped")


class EngineProcessTestCase(unittest.TestCase):
    """Whatever ends the poll loop, the child does not outlive it."""

    CMD = [sys.executable, "-c", "import time; time.sleep(120)"]

    def _gone(self, proc):
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()
            return False
        return True

    def test_a_cancel_check_that_fails_is_not_a_reason_to_leak_the_engine(self):
        seen = {}

        class Flaky:
            calls = 0

            def is_set(self):
                self.calls += 1
                if self.calls <= 2:
                    raise RuntimeError("database is locked")
                return True

        flaky = Flaky()
        with self.assertRaises(engine.Cancelled):
            engine.run_process(
                self.CMD, timeout=60, cancel=flaky,
                on_start=lambda proc: seen.setdefault("proc", proc),
            )
        self.assertEqual(flaky.calls, 3)
        self.assertTrue(self._gone(seen["proc"]))

    def test_an_unforeseen_failure_in_the_loop_ends_the_engine(self):
        seen = {}
        with mock.patch.object(engine.time, "sleep", side_effect=RuntimeError("boom")):
            with self.assertRaises(RuntimeError):
                engine.run_process(
                    self.CMD, timeout=60,
                    on_start=lambda proc: seen.setdefault("proc", proc),
                )
        self.assertTrue(self._gone(seen["proc"]))


class NoLocalEngineTestCase(_Base):
    """No whisper.cpp here, a PC enrolled: the queue is that PC's."""

    def setUp(self):
        super().setUp()
        self.config.TRANSCRIBE = dict(
            self.config.TRANSCRIBE, bin="/nope/whisper-cli", daily_minutes=0
        )
        engine.clear_probe_cache()
        TranscribeWorker.create(name="Bureau", kind="client", token="x")

    def test_the_backlog_is_refilled_for_the_enrolled_pc(self):
        channel = self.channel(auto_transcribe=True)
        for number in range(1, 131):
            self.episode(number=number, duration=60, channel=channel)
        first = job.queue_backlog(channel=channel, backlog="all", app=self.config)
        self.assertEqual(first["queued"], job.FILL_BATCH)
        _ready_all()  # the PC transcribed them
        inline = runner.InlineRunner(self.config)
        self.assertIsNone(inline.run_once())
        self.assertEqual(PodcastTranscript.select().count(), 130)
        self.assertEqual(
            PodcastTranscript.select()
            .where(PodcastTranscript.status == "queued")
            .count(),
            30,
        )

    def test_the_refill_is_one_pass_a_minute_not_one_a_poll(self):
        inline = runner.InlineRunner(self.config)
        with mock.patch.object(job, "resume_auto", wraps=job.resume_auto) as refill:
            for _ in range(5):
                inline.run_once()
        self.assertEqual(refill.call_count, 1)

    def test_nothing_is_refilled_when_nobody_can_run_it(self):
        TranscribeWorker.delete().execute()
        inline = runner.InlineRunner(self.config)
        with mock.patch.object(job, "resume_auto", wraps=job.resume_auto) as refill:
            inline.run_once()
        self.assertEqual(refill.call_count, 0)


class WorkDirTestCase(_Base):
    def test_a_work_directory_that_cannot_be_made_is_an_error_with_its_cause(self):
        episodes = [self.episode(number=n, duration=60) for n in (1, 2)]
        for episode in episodes:
            job.enqueue(episode.id, app=self.config)
        inline = runner.InlineRunner(self.config)
        with mock.patch.object(
            runner.tempfile, "mkdtemp", side_effect=OSError(28, "No space left")
        ):
            inline.run_once()
        states = sorted(t.status for t in PodcastTranscript.select())
        self.assertEqual(states, ["error", "queued"])  # never `running`
        failed = PodcastTranscript.get(PodcastTranscript.status == "error")
        self.assertEqual(failed.error_code, "work_dir")
        self.assertTrue(failed.error_message)
        self.assertIsNone(inline.status()["active"])


class SidecarNumbersTestCase(_Base):
    def _payload(self, start):
        return {
            "format": sidecar.FORMAT_VERSION,
            "episode_id": "x",
            "duration_ms": 1000,
            "segments": [{"start_ms": start, "end_ms": 900, "text": "Bonjour"}],
        }

    def test_nan_and_infinity_are_a_bad_sidecar_not_a_crash(self):
        for value in (float("nan"), float("inf"), float("-inf")):
            with self.assertRaises(sidecar.SidecarError):
                sidecar.normalize(self._payload(value))

    def test_one_bad_sidecar_does_not_end_the_rebuild(self):
        episode = self.episode(duration=60)
        path = sidecar.json_path(episode.path)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(
                '{"format":1,"episode_id":"%s","duration_ms":1000,"segments":'
                '[{"start_ms":NaN,"end_ms":900,"text":"Bonjour"}]}' % episode.id
            )
        stats = job.rebuild(app=self.config)
        self.assertEqual((stats["scanned"], stats["failed"]), (1, 1))


class StatusCostTestCase(_Base):
    def _queue(self, rows):
        self.config.TRANSCRIBE = dict(self.config.TRANSCRIBE, daily_minutes=0)
        channel = self.channel(auto_transcribe=True)
        for number in range(1, rows + 1):
            self.episode(number=number, duration=60, channel=channel)
        job.queue_backlog(channel=channel, backlog="all", app=self.config)
        return channel

    def test_the_status_costs_the_same_for_one_row_and_for_fifty(self):
        self._queue(1)
        with count_statements() as counts:
            one = job.queue_status(self.config)
        single = sum(counts.values())
        PodcastTranscriptSegment.delete().execute()
        PodcastTranscript.delete().execute()
        channel = self.channel(auto_transcribe=True, title="Autre")
        for number in range(1, 51):
            self.episode(number=number, duration=60, channel=channel)
        job.queue_backlog(channel=channel, backlog="all", app=self.config)
        with count_statements() as counts:
            fifty = job.queue_status(self.config)
        full = sum(counts.values())
        self.assertEqual(len(one["active"]), 1)
        self.assertEqual(len(fifty["active"]), 50)
        self.assertEqual(
            sorted(row["title"] for row in fifty["active"]),
            sorted("Episode %d" % n for n in range(1, 51)),
        )
        # Measured on SQLite before: 8 for one row, 106 for fifty (2 a row).
        self.assertEqual(full, single)
        self.assertLess(full, 10, full)

    def test_a_refill_pass_does_not_read_every_transcript_id(self):
        channel = self._queue(60)
        _ready_all()
        with count_statements() as counts:
            summary = job.queue_backlog(channel=channel, backlog="all", app=self.config)
        self.assertEqual(summary["queued"], 0)
        # Measured on SQLite: 3 before (the `tr.*` read, every transcript id,
        # the candidates), 2 now.
        self.assertEqual(sum(counts.values()), 2, counts)


if __name__ == "__main__":
    unittest.main()
