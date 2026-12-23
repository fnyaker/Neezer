//! What the state machine costs on the queue a real person loads: 4 000 rows.
//!
//! The lot's criterion is 1 ms per operation on a 4 000-entry queue, for the
//! three a click reaches — `toggleShuffle` (which reorders the whole queue),
//! `move` and `removeAt`. Each is measured in a loop of 1 000 with `Instant`, so
//! a single scheduler hiccup cannot pass for the cost, and the numbers printed
//! here are the ones in the PR.
//!
//! What is HELD is not a time but a number of passes over the queue: the same run
//! copies a 4 000-row queue, and an operation may cost so many of those. The
//! milliseconds it prints were 38.5 µs in release for the shuffle, 158 µs in
//! debug, 570 µs in debug with the workspace compiling on the same cores: a
//! limit in milliseconds had to be wide enough for the third.
//!
//! The rows are `Arc<Entry>`, which is what makes a 4 000-row shuffle a pointer
//! copy instead of 4 000 string copies (asserted at the bottom).

use std::sync::Arc;
use std::time::Instant;

use nz_player::{Command, Entry, PlayerState};

const ROWS: usize = 4_000;
const ROUNDS: usize = 1_000;

/// Passes over the queue a shuffle may cost (3.8 measured), and what an operation
/// on ONE row may (under 0.1): less than the reorder, whatever it touches.
const SHUFFLE_PASSES: f64 = 40.0;
const ROW_PASSES: f64 = 3.0;

fn queue() -> Vec<Entry> {
    (0..ROWS)
        .map(|n| Entry {
            id: format!("00000000-0000-5000-8000-{n:012}"),
            title: format!("Titre {n} d'une bibliothèque de quatre mille titres"),
            duration: 200 + (n % 60) as u32,
            ..Entry::default()
        })
        .collect()
}

/// Runs `op` `rounds` times and returns its per-call samples in ms.
fn measure(rounds: usize, mut op: impl FnMut(usize)) -> Vec<f64> {
    let mut samples = Vec::with_capacity(rounds);
    for round in 0..rounds {
        let started = Instant::now();
        op(round);
        samples.push(started.elapsed().as_secs_f64() * 1e3);
    }
    samples
}

/// The control: one pass over a queue of the same length that touches every row,
/// as a reorder must. It runs in turn with the operation, so whatever slows the
/// machine is in both.
fn one_pass() -> f64 {
    let rows: Vec<Arc<Entry>> = queue().into_iter().map(Arc::new).collect();
    let mut passes = measure(101, |_| {
        let copy: Vec<Arc<Entry>> = std::hint::black_box(&rows).iter().map(Arc::clone).collect();
        drop(std::hint::black_box(copy));
    });
    passes.sort_by(f64::total_cmp);
    passes[passes.len() / 2]
}

/// Prints mean, p95 and max, and asserts the third quartile against the control.
fn assert_budget(name: &str, mut samples: Vec<f64>, most: f64) {
    let pass = one_pass();
    samples.sort_by(f64::total_cmp);
    let at = |q: f64| samples[((samples.len() - 1) as f64 * q) as usize];
    let mean: f64 = samples.iter().sum::<f64>() / samples.len() as f64;
    println!(
        "{name} ({} calls): mean {mean:.3} ms, p95 {:.3}, max {:.3}",
        samples.len(),
        at(0.95),
        at(1.0)
    );
    // Not the median: `move` alternates two directions, and one of them slow is
    // half of the samples.
    let passes = at(0.75) / pass;
    println!("{name}: {passes:.1} passes over the queue ({pass:.4} ms each)");
    assert!(
        passes < most,
        "{name}: {passes:.1} passes over the queue, {most} allowed"
    );
}

#[test]
fn a_four_thousand_row_queue_answers_each_operation_in_a_few_passes() {
    let mut state = PlayerState::new();
    state.set_shuffle_seed(1);
    state.apply(Command::play_queue(queue(), 0, None), 0);
    assert_eq!(state.len(), ROWS);

    // One call of each first: the first touch of a 32 KB allocation asks the
    // kernel for pages, which is not what an operation costs once the app is up.
    state.apply(Command::toggle_shuffle(), 1_000);
    state.apply(Command::toggle_shuffle(), 1_000);
    state.apply(Command::move_to(0, 1), 1_000);

    // shuffle off -> on -> off, 1 000 times: 500 shuffles and 500 un-shuffles of
    // the whole queue.
    let samples = measure(ROUNDS, |_| {
        state.apply(Command::toggle_shuffle(), 1_000);
    });
    assert_budget("toggleShuffle/4 000 rows", samples, SHUFFLE_PASSES);

    // A move from the top to the middle and back.
    let samples = measure(ROUNDS, |round| {
        if round % 2 == 0 {
            state.apply(Command::move_to(0, ROWS / 2), 2_000);
        } else {
            state.apply(Command::move_to(ROWS / 2, 0), 2_000);
        }
    });
    assert_budget("move/4 000 rows", samples, ROW_PASSES);
    assert_eq!(state.len(), ROWS, "moves never lose a row");

    // Removing a row below the playhead (the index bookkeeping path), then
    // putting it back so the queue stays 4 000 rows for the next round.
    let samples = measure(ROUNDS, |round| {
        state.apply(Command::remove_at(ROWS - 1), 3_000);
        state.apply(
            Command::add_to_queue(vec![Entry {
                id: format!("restored-{ROWS}-{round}"),
                title: "Titre remis".into(),
                ..Entry::default()
            }]),
            3_000,
        );
    });
    assert_budget("removeAt/4 000 rows (remove + append)", samples, ROW_PASSES);
    assert_eq!(state.len(), ROWS);
}

#[test]
fn the_queue_itself_is_shared_not_copied() {
    // The reason a shuffle is cheap: a reordered queue holds the same rows. A
    // `Vec<Entry>` queue would copy 4 000 rows (and their strings) instead.
    let mut state = PlayerState::new();
    state.set_shuffle_seed(2);
    state.apply(Command::play_queue(queue(), 0, None), 0);
    let before: Vec<Arc<Entry>> = state.queue().to_vec();
    state.apply(Command::toggle_shuffle(), 1_000);
    let same = state
        .queue()
        .iter()
        .filter(|entry| before.iter().any(|old| Arc::ptr_eq(old, entry)))
        .count();
    assert_eq!(same, ROWS, "every row is the same allocation as before");
}
