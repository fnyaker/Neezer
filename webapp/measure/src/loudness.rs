//! EBU R128 / ITU-R BS.1770 integrated loudness and loudness range, replacing
//! ffmpeg's `ebur128`. K-weighting by the two biquads of BS.1770 (re-derived for
//! any rate), 400 ms blocks every 100 ms, gates at -70 LUFS absolute and -10 LU
//! (integrated) / -20 LU (range) relative; the range is the 10th-95th percentile
//! spread of the 3 s short-term loudness. ffmpeg bins the range's histogram at
//! 0.1 LU; this uses exact percentiles, so a small difference there is expected.
//! Channels are weighted as `ebur128` weights them (`channel_weight`).

struct Biquad {
    b: [f64; 3],
    a: [f64; 2],
    z: [f64; 2],
}

impl Biquad {
    fn run(&mut self, x: f64) -> f64 {
        // transposed direct form II
        let y = self.b[0] * x + self.z[0];
        self.z[0] = self.b[1] * x - self.a[0] * y + self.z[1];
        self.z[1] = self.b[2] * x - self.a[1] * y;
        y
    }
}

fn k_weighting(rate: f64) -> (Biquad, Biquad) {
    let pi = core::f64::consts::PI;
    let (f0, g, q) = (1681.974450955533, 3.999843853973347, 0.7071752369554196);
    let k = (pi * f0 / rate).tan();
    let vh = 10f64.powf(g / 20.0);
    let vb = vh.powf(0.4996667741545416);
    let a0 = 1.0 + k / q + k * k;
    let shelf = Biquad {
        b: [
            (vh + vb * k / q + k * k) / a0,
            2.0 * (k * k - vh) / a0,
            (vh - vb * k / q + k * k) / a0,
        ],
        a: [2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0],
        z: [0.0; 2],
    };
    let (f1, q1) = (38.13547087602444, 0.5003270373238773);
    let k = (pi * f1 / rate).tan();
    let a0 = 1.0 + k / q1 + k * k;
    let hp = Biquad {
        b: [1.0, -2.0, 1.0],
        a: [2.0 * (k * k - 1.0) / a0, (1.0 - k / q1 + k * k) / a0],
        z: [0.0; 2],
    };
    (shelf, hp)
}

fn lufs(power: f64) -> f64 {
    -0.691 + 10.0 * power.log10()
}

/// BS.1770's weight for channel `i` of `count`, as ffmpeg's `ebur128` (the
/// server's meter, which this replaces) gives it: 0 for the LFE, 1.41 for a
/// surround (side or back) channel, 1 otherwise. The page hands the channels
/// over without a layout, in the order the browser decodes them, which for the
/// archive's FLAC is FLAC's own fixed order per channel count (Web Audio's
/// quad and 5.1 orders are the same):
///   1 mono · 2 FL FR · 3 FL FR FC · 4 FL FR BL BR · 5 FL FR FC BL BR ·
///   6 FL FR FC LFE BL BR · 7 FL FR FC LFE BC SL SR · 8 FL FR FC LFE BL BR SL SR
/// Mono and stereo weigh 1.0 on every channel, as they always did.
pub fn channel_weight(i: usize, count: usize) -> f64 {
    const S: f64 = 1.41;
    match (count, i) {
        (4, 2..=3) | (5, 3..=4) | (6, 4..=5) | (7, 4..=6) | (8, 4..=7) => S,
        (6..=8, 3) => 0.0,
        _ => 1.0,
    }
}

/// `(integrated LUFS, LRA in LU)`; `None` for audio too short for one block.
pub fn measure(channels: &[&[f32]], rate: f64) -> Option<(f64, f64)> {
    let n = channels.iter().map(|c| c.len()).min()?;
    let step = (rate * 0.1).round() as usize;
    let block = step * 4;
    if n < block || channels.is_empty() {
        return None;
    }
    // Per-100 ms sub-block sum of weighted squares over all channels.
    let subs = n / step;
    let mut energy = vec![0.0f64; subs];
    for (c, ch) in channels.iter().enumerate() {
        let w = channel_weight(c, channels.len());
        if w == 0.0 {
            continue;
        }
        let (mut shelf, mut hp) = k_weighting(rate);
        for (s, e) in energy.iter_mut().enumerate() {
            let mut acc = 0.0;
            for i in s * step..(s + 1) * step {
                let y = hp.run(shelf.run(ch[i] as f64));
                acc += y * y;
            }
            // `* 1.0` is exact: mono and stereo keep their bits.
            *e += acc / step as f64 * w;
        }
    }
    let window = |len: usize| -> Vec<f64> {
        (0..=subs.saturating_sub(len))
            .filter(|_| subs >= len)
            .map(|i| energy[i..i + len].iter().sum::<f64>() / len as f64)
            .collect()
    };
    // Integrated: 400 ms momentary blocks.
    let mom = window(4);
    let above: Vec<f64> = mom
        .iter()
        .copied()
        .filter(|&p| p > 0.0 && lufs(p) > -70.0)
        .collect();
    if above.is_empty() {
        return None;
    }
    let rel = lufs(above.iter().sum::<f64>() / above.len() as f64) - 10.0;
    let kept: Vec<f64> = above.iter().copied().filter(|&p| lufs(p) > rel).collect();
    let integrated = if kept.is_empty() {
        lufs(above.iter().sum::<f64>() / above.len() as f64)
    } else {
        lufs(kept.iter().sum::<f64>() / kept.len() as f64)
    };
    // Range: 3 s short-term blocks.
    let short: Vec<f64> = window(30)
        .into_iter()
        .filter(|&p| p > 0.0 && lufs(p) > -70.0)
        .collect();
    let lra = if short.is_empty() {
        0.0
    } else {
        let rel = lufs(short.iter().sum::<f64>() / short.len() as f64) - 20.0;
        let mut l: Vec<f64> = short
            .iter()
            .map(|&p| lufs(p))
            .filter(|&v| v > rel)
            .collect();
        l.sort_by(|a, b| a.partial_cmp(b).unwrap_or(core::cmp::Ordering::Equal));
        if l.len() < 2 {
            0.0
        } else {
            let at = |q: f64| l[((q * (l.len() - 1) as f64).round() as usize).min(l.len() - 1)];
            at(0.95) - at(0.10)
        }
    };
    Some((integrated, lra))
}

#[cfg(test)]
mod tests {
    use super::measure;

    fn noise(n: usize, seed: u32, amp: f32) -> Vec<f32> {
        let mut s = seed;
        (0..n)
            .map(|_| {
                s = s.wrapping_mul(1664525).wrapping_add(1013904223);
                ((s >> 8) as f32 / (1u32 << 24) as f32 - 0.5) * amp
            })
            .collect()
    }

    /// `channels` channels, silent but for `sig` in channel `at`.
    fn layout(channels: usize, at: usize, sig: &[f32]) -> Vec<Vec<f32>> {
        (0..channels)
            .map(|c| {
                if c == at {
                    sig.to_vec()
                } else {
                    vec![0.0; sig.len()]
                }
            })
            .collect()
    }

    fn lufs(chs: &[Vec<f32>]) -> Option<f64> {
        let refs: Vec<&[f32]> = chs.iter().map(|v| v.as_slice()).collect();
        measure(&refs, 48000.0).map(|m| m.0)
    }

    /// BS.1770's channel weights, as ffmpeg's `ebur128` (the server's meter)
    /// applies them on the FLAC channel orders: the LFE counts for nothing and
    /// the surrounds for 1.41. Every channel used to weigh 1.0.
    #[test]
    fn surround_channels_weigh_1_41_and_the_lfe_nothing() {
        let sig = noise(48000 * 10, 7, 0.5);
        let front = lufs(&layout(6, 0, &sig)).unwrap();
        let centre = lufs(&layout(6, 2, &sig)).unwrap();
        let surround = lufs(&layout(6, 4, &sig)).unwrap();
        assert!(
            (centre - front).abs() < 1e-9,
            "centre {centre} front {front}"
        );
        assert!(
            (surround - front - 10.0 * 1.41f64.log10()).abs() < 1e-6,
            "surround {surround} front {front}"
        );
        // A 5.1 file whose only sound is in the LFE is silent to the meter.
        assert_eq!(lufs(&layout(6, 3, &sig)), None);
        // 7.1 (FL FR FC LFE BL BR SL SR): the four last are surrounds.
        let back = lufs(&layout(8, 7, &sig)).unwrap();
        assert!(
            (back - front - 10.0 * 1.41f64.log10()).abs() < 1e-6,
            "7.1 side {back} front {front}"
        );
        // Quad (FL FR BL BR) and 5.0 (FL FR FC BL BR).
        assert!((lufs(&layout(4, 2, &sig)).unwrap() - front - 10.0 * 1.41f64.log10()).abs() < 1e-6);
        assert!((lufs(&layout(5, 2, &sig)).unwrap() - front).abs() < 1e-9);
        assert!((lufs(&layout(5, 4, &sig)).unwrap() - front - 10.0 * 1.41f64.log10()).abs() < 1e-6);
    }

    /// Mono and stereo are what they always were: weight 1 on every channel.
    #[test]
    fn mono_and_stereo_are_unweighted() {
        let sig = noise(48000 * 10, 3, 0.5);
        let mono = lufs(&[sig.clone()]).unwrap();
        let left = lufs(&layout(2, 0, &sig)).unwrap();
        let right = lufs(&layout(2, 1, &sig)).unwrap();
        assert_eq!(mono, left);
        assert_eq!(left, right);
    }
}
