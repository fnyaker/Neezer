//! The optional compiled half of the server: `neezer/native.py` loads it, and
//! runs the Python code when it is absent. Same bytes out, less CPU
//! (docs/agents/native.md).

mod json;
mod onsets;
mod tracks;

use std::io::Write;

use flate2::{write::GzEncoder, Compression};
use pyo3::exceptions::PyValueError;
use pyo3::prelude::*;
use pyo3::types::PyBytes;

/// `neezer/native.py` refuses a module of another number.
const ABI: u32 = 2;

/// `data` as one gzip member. The GIL is released meanwhile.
#[pyfunction]
fn gzip<'py>(py: Python<'py>, data: &[u8], level: u32) -> PyResult<Bound<'py, PyBytes>> {
    if level > 9 {
        return Err(PyValueError::new_err("level"));
    }
    let packed = py.detach(|| {
        let mut out = GzEncoder::new(
            Vec::with_capacity(data.len() / 4 + 64),
            Compression::new(level),
        );
        out.write_all(data)?;
        out.finish()
    })?;
    Ok(PyBytes::new(py, &packed))
}

#[pymodule]
fn neezer_native(m: &Bound<'_, PyModule>) -> PyResult<()> {
    m.add("ABI", ABI)?;
    m.add("ROW_FIELDS", tracks::ROW_FIELDS)?;
    m.add("CREDIT_FIELDS", tracks::CREDIT_FIELDS)?;
    m.add(
        "PanicException",
        m.py().get_type::<pyo3::panic::PanicException>(),
    )?;
    m.add_function(wrap_pyfunction!(gzip, m)?)?;
    m.add_function(wrap_pyfunction!(tracks::tracks_json, m)?)?;
    m.add_function(wrap_pyfunction!(onsets::onsets, m)?)?;
    Ok(())
}
