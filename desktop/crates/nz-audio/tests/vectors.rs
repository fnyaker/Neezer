//! The native chain against the browser's own output (N1): the same input, the
//! same settings, sample for sample. `webapp/test/vectors/sound.json` is written
//! by `webapp/test/soundvectors/run.mjs` from a real Chromium; the same file is
//! the table of parameters both sides must hold.
//!
//! Measured against the browser (difference under the sound; level and peak): new
//! code −75 dB with everything on, −82 to −122 dB otherwise, 0.00 dB on both. The
//! engine before it (a centred quadratic knee, one-pole attack and release, no
//! look-ahead, a limiter at −0.5 dB): 6 dB raised +1.0 / +2.3 dB, half the bass
//! +1.2 / +1.5 dB, everything on −2.9 / +1.7 dB.

use nz_audio::dynamics::{self, Dynamics};
use nz_audio::tone::{BASS_FREQ, EQ_FREQS, EQ_MAX_DB, EQ_MIN_DB, EQ_Q};
use nz_audio::{Ask, Forecaster, Normalization, Settings, SoundChain, gain_db};

/// A very small reader for the one file this test reads (no JSON dependency in
/// the crate): the numbers after `"key":`, up to the end of their array.
fn numbers(json: &str, key: &str) -> Vec<f64> {
    let at = json
        .find(&format!("\"{key}\":"))
        .unwrap_or_else(|| panic!("{key} is in the table"));
    let rest = json[at + key.len() + 3..].trim_start();
    let end = if rest.starts_with('[') {
        rest.find(']').unwrap()
    } else {
        rest.find([',', '}']).unwrap()
    };
    rest[..end]
        .trim_start_matches('[')
        .split(',')
        .map(|v| v.trim().parse().unwrap())
        .collect()
}

fn table() -> String {
    std::fs::read_to_string(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../../webapp/test/vectors/sound.json"
    ))
    .unwrap()
}

fn close(a: f64, b: f64) -> bool {
    (a - b).abs() < 1e-6
}

/// One table of parameters: this fails when either side changes alone.
#[test]
fn the_parameters_are_the_webs() {
    let json = table();
    let same = |json: &str, p: dynamics::Params| {
        for (key, value) in [
            ("threshold", p.threshold),
            ("knee", p.knee),
            ("ratio", p.ratio),
            ("attack", p.attack),
            ("release", p.release),
        ] {
            assert!(
                close(numbers(json, key)[0], f64::from(value)),
                "{key}: {json:.80}"
            );
        }
    };
    same(
        &json[json.find("\"limiter\"").unwrap()..],
        dynamics::LIMITER,
    );
    let comps = &json[json.find("\"bassComp\"").unwrap()..json.find("\"eq\"").unwrap()];
    for one in comps.split('{').skip(1) {
        let one = format!("{{{one}");
        same(
            &one,
            dynamics::bass_params(numbers(&one, "amount")[0] as f32),
        );
    }
    assert_eq!(numbers(&json, "freqs"), EQ_FREQS);
    assert_eq!(numbers(&json, "q"), [EQ_Q]);
    assert_eq!(numbers(&json, "bassHz"), [BASS_FREQ]);
    let eq = &json[json.find("\"eq\"").unwrap()..];
    assert_eq!(
        (numbers(eq, "min")[0], numbers(eq, "max")[0]),
        (EQ_MIN_DB, EQ_MAX_DB)
    );
    let norm = &json[json.find("\"norm\"").unwrap()..];
    for level in ["low", "low-medium", "medium", "medium-high", "high"] {
        let offset = numbers(norm, level)[0];
        assert!(
            close(Normalization::parse(level).offset_db(), offset),
            "{level}"
        );
        assert!(close(
            gain_db(Some(-10.0), Normalization::parse(level)),
            -8.4 + offset
        ));
    }
}

/// The saturation forecast is the page's (`test/forecast.test.mjs` holds the same
/// file on its side).
#[test]
fn the_forecast_is_the_webs() {
    let json = std::fs::read_to_string(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../../webapp/test/vectors/forecast.json"
    ))
    .unwrap();
    let f = Forecaster::new();
    let cases: Vec<&str> = json.split("\"ask\":").skip(1).collect();
    assert!(cases.len() >= 9);
    for case in cases {
        let one = |key: &str| {
            case.contains(&format!("\"{key}\":"))
                .then(|| numbers(case, key)[0])
        };
        let mut bands = [0.0; 10];
        bands.copy_from_slice(&numbers(case, "bands"));
        let got = f.forecast(&Ask {
            bands,
            bass_db: one("bass").unwrap_or(0.0) * 12.0,
            gain_db: one("gainDb").unwrap_or(0.0),
            loudness: one("loudness"),
            pan_db: one("panDb").unwrap_or(0.0),
            sample_rate: one("sampleRate").unwrap_or(48_000.0),
        });
        for (name, have) in [
            ("top", got.top),
            ("energy", got.energy),
            ("lift", got.lift),
            ("high", got.high),
            ("low", got.low),
            ("gain", got.gain),
        ] {
            let want = numbers(case, name)[0];
            assert!((have - want).abs() < 0.01, "{name}: {have} for {want}");
        }
        assert!(case.contains(&format!("\"risk\": \"{}\"", got.risk.as_str())));
    }
}

fn input(n: usize, rate: f64) -> Vec<f32> {
    let tau = core::f64::consts::TAU;
    (0..n)
        .flat_map(|i| {
            let t = i as f64 / rate;
            let kick = (tau * 55.0 * t).sin() * (-(t % 0.25) * 18.0).exp() * 0.62;
            let hat = (tau * 9_100.0 * t).sin() * (-((t + 0.125) % 0.25) * 60.0).exp() * 0.11;
            [0.0, 3.0].map(|d| {
                let pad = (tau * (220.0 + d) * t).sin() * 0.17 + (tau * 1_310.0 * t).sin() * 0.09;
                (kick + pad + hat) as f32
            })
        })
        .collect()
}

/// The five settings of the table through the engine's own chain, in blocks of
/// a phone's size, against what Chromium rendered.
#[test]
fn the_chain_is_the_browsers() {
    let json = table();
    let rate = numbers(&json, "sampleRate")[0];
    let n = (numbers(&json, "seconds")[0] * rate).round() as usize;
    let (from, stride) = (
        numbers(&json, "from")[0] as usize,
        numbers(&json, "stride")[0] as usize,
    );
    let cases = &json[json.find("\"cases\"").unwrap()..];
    let mut seen = 0;
    for case in cases.split("{\"name\":").skip(1) {
        let name = case.split('"').nth(1).unwrap();
        let settings = Settings::new();
        for (band, db) in numbers(case, "eq").into_iter().enumerate() {
            settings.set_eq(band, db as f32);
        }
        settings.set_bass((numbers(case, "bass")[0] * 12.0) as f32);
        let mut chain = SoundChain::new(rate as u32);
        let level = 10f64.powf(numbers(case, "level")[0] / 20.0) as f32;
        let mut buf: Vec<f32> = input(n, rate).iter().map(|v| v * level).collect();
        for block in buf.chunks_mut(2 * 480) {
            chain.process(&settings, true, block);
        }
        let (left, right) = (numbers(case, "left"), numbers(case, "right"));
        let (mut worst, mut err, mut sum) = (0f64, 0f64, 0f64);
        let (mut peak, mut peak_web) = (0f64, 0f64);
        for (k, (l, r)) in left.iter().zip(&right).enumerate() {
            let i = (from + k * stride) * 2;
            for (ours, web) in [(f64::from(buf[i]), *l), (f64::from(buf[i + 1]), *r)] {
                worst = worst.max((ours - web).abs());
                err += (ours - web).powi(2);
                sum += web * web;
                peak = peak.max(ours.abs());
                peak_web = peak_web.max(web.abs());
            }
        }
        let db = 10.0 * (err / sum).log10();
        println!(
            "MEASURE {name}: difference {db:.1} dB under the sound, worst sample {worst:.2e}, peaks {:.3} dB apart",
            20.0 * (peak / peak_web).log10()
        );
        assert!(db < -50.0, "{name}: {db:.1} dB");
        seen += 1;
    }
    assert_eq!(seen, 5);
}

/// The limiter is the identity up to full scale, sample for sample after its
/// look-ahead: what no effect raised comes out untouched.
#[test]
fn the_limiter_leaves_a_full_scale_master_alone() {
    let mut limiter = Dynamics::new(48_000, dynamics::LIMITER);
    limiter.enable(true);
    limiter.snap();
    let source: Vec<f32> = (0..48_000)
        .map(|i| {
            if i % 97 < 3 {
                1.0
            } else {
                ((i * 7_919) % 2_001) as f32 / 1_000.0 - 1.0
            }
        })
        .collect();
    let mut buf = source.clone();
    limiter.process(&mut buf, 24_000);
    assert_eq!(buf[288 * 2..], source[..source.len() - 288 * 2]);
    assert_eq!(limiter.take_lowest(), 1.0);
}
