//! The beat tracker's onset function: `neezer/deezer/beats.py`'s
//! `detection_function`, one chunk of it (qm-dsp's complex spectral difference;
//! GPL-2.0-or-later code, credited there). A fix to one is a fix to both.

use std::sync::{Arc, OnceLock};

use pyo3::exceptions::PyValueError;
use pyo3::prelude::*;
use pyo3::types::PyBytes;
use realfft::num_complex::Complex64;
use realfft::{RealFftPlanner, RealToComplex};

const WINDOW: usize = 1024;
const STEP: usize = 512;
const BINS: usize = WINDOW / 2 + 1;
/// `beats.LOW_BINS` and `beats.BASS_BINS`.
const LOW: std::ops::Range<usize> = 1..4;
const BASS: std::ops::Range<usize> = 1..6;

struct Plan {
    fft: Arc<dyn RealToComplex<f64>>,
    window: Vec<f64>,
}

fn plan() -> &'static Plan {
    static PLAN: OnceLock<Plan> = OnceLock::new();
    PLAN.get_or_init(|| Plan {
        fft: RealFftPlanner::new().plan_fft_forward(WINDOW),
        window: (0..WINDOW)
            .map(|i| 0.5 - 0.5 * (std::f64::consts::TAU * i as f64 / WINDOW as f64).cos())
            .collect(),
    })
}

/// What a chunk leaves to the next one: the directions of the last two frames'
/// bins (the last first) and the last frame's magnitudes.
struct Past {
    last: Vec<Complex64>,
    before: Vec<Complex64>,
    mags: Vec<f64>,
}

#[derive(Default)]
struct Found {
    all: Vec<f64>,
    low: Vec<f64>,
    bass: Vec<f64>,
}

fn run(samples: &[f32], past: &mut Past) -> Found {
    let Plan { fft, window } = plan();
    let mut input = fft.make_input_vec();
    let mut bins = fft.make_output_vec();
    let mut scratch = fft.make_scratch_vec();
    let mut dist = vec![0.0f64; BINS];
    let mut found = Found::default();
    for frame in samples.windows(WINDOW).step_by(STEP) {
        for ((x, s), w) in input.iter_mut().zip(frame).zip(window) {
            *x = f64::from(*s) * w;
        }
        fft.process_with_scratch(&mut input, &mut bins, &mut scratch)
            .expect("the plan's own buffers");
        for k in 0..BINS {
            let bin = bins[k];
            let mag = bin.norm_sqr().sqrt();
            let predicted = past.last[k] * past.last[k] * past.before[k].conj() * past.mags[k];
            dist[k] = (bin - predicted).norm_sqr().sqrt();
            past.before[k] = past.last[k];
            past.last[k] = if mag == 0.0 {
                Complex64::new(1.0, 0.0)
            } else {
                bin / mag
            };
            past.mags[k] = mag;
        }
        found.all.push(dist.iter().sum());
        found.low.push(dist[LOW].iter().sum());
        found.bass.push(dist[BASS].iter().sum());
    }
    found
}

fn doubles(raw: &[u8], count: usize) -> PyResult<Vec<f64>> {
    if raw.len() != count * 8 {
        return Err(PyValueError::new_err("a state of another size"));
    }
    let (all, _) = raw.as_chunks::<8>();
    Ok(all.iter().map(|b| f64::from_le_bytes(*b)).collect())
}

fn packed<'py>(py: Python<'py>, values: impl Iterator<Item = f64>) -> Bound<'py, PyBytes> {
    PyBytes::new(py, &values.flat_map(f64::to_le_bytes).collect::<Vec<u8>>())
}

type Step<'py> = [Bound<'py, PyBytes>; 5];

/// `samples` (f32), `units` (2 x 513 complex: the last frame, the one before) and
/// `mags` (513 doubles), all little-endian -> the three functions, then the two
/// states for the next chunk. The GIL is released meanwhile.
#[pyfunction]
pub fn onsets<'py>(
    py: Python<'py>,
    samples: &[u8],
    units: &[u8],
    mags: &[u8],
) -> PyResult<Step<'py>> {
    let (samples, rest) = samples.as_chunks::<4>();
    if !rest.is_empty() {
        return Err(PyValueError::new_err("half a sample"));
    }
    let units: Vec<Complex64> = doubles(units, 4 * BINS)?
        .as_chunks::<2>()
        .0
        .iter()
        .map(|[re, im]| Complex64::new(*re, *im))
        .collect();
    let mut past = Past {
        last: units[..BINS].to_vec(),
        before: units[BINS..].to_vec(),
        mags: doubles(mags, BINS)?,
    };
    let found = py.detach(|| {
        let samples: Vec<f32> = samples.iter().map(|b| f32::from_le_bytes(*b)).collect();
        run(&samples, &mut past)
    });
    let units = past.last.iter().chain(&past.before);
    Ok([
        packed(py, found.all.into_iter()),
        packed(py, found.low.into_iter()),
        packed(py, found.bass.into_iter()),
        packed(py, units.flat_map(|c| [c.re, c.im])),
        packed(py, past.mags.into_iter()),
    ])
}
