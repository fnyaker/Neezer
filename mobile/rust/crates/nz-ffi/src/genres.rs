//! The genre studio, the genre tree and the client-side analysis. Owned by
//! **MB18** (`docs/agents/mobile.md`, "Module and file ownership").
//!
//! The note names what this block reaches: the `/genre/*` routes the SPA's
//! `routes/Genres.svelte` and its components call, the tree with its move/undo/
//! reset, the tag and bulk sheets, the extractor's state, and the TRAINER and the
//! local MEASURE running in Rust (`webapp/trainer` and `webapp/measure` linked
//! natively through `nz-analysis`, the same crates the desktop's D16 uses).
//!
//! # The shape of this boundary
//!
//! - **Each screen is a `cached_x()` / `x()` pair**: the device's copy paints at
//!   once, the network replaces it, and a failure keeps the copy
//!   ([`crate::core::Screens`]' rule, `screenFlow` in Kotlin).
//! - **No JSON crosses.** A card says what it wants (`genre_tag_edit(id, patch)`
//!   takes a JSON *string*, `genre_bulk_preview(scope)` a JSON *string*): a body
//!   the Kotlin side builds is data, and the keys are the server's own — a body
//!   is never a type this boundary has to keep in step.
//! - **Long work says so (rule 2)**: `genre_train_start` returns at once, the
//!   screen reads `genre_training()` (or subscribes a [`GenreListener`]), and a
//!   failure carries its French CAUSE. The same for the local measure pass
//!   ([`GenreMeasureListener`]).
//! - **The tree is a handle** (rule 4): its 1 000 rows never cross to be painted
//!   whole; [`Screens::genre_tree_list`] hands out a [`GenreTreeRows`] the design
//!   system's `PageWindow` pages through.
//!
//! UniFFI merges this `impl Screens` block into the ONE Kotlin `Screens` class, so
//! no shared file is touched (MB0's design, "The FFI boundary").

use std::sync::Arc;

use nz_core::genres as core_genres;

use crate::core::Screens;
use crate::errors::NzError;

// --- records -------------------------------------------------------------------

/// One tag of the vocabulary, as a chip draws it.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct GenreTagRow {
    pub id: i64,
    pub name: String,
    pub color: Option<String>,
    pub archetype: Option<String>,
    /// The engine's family for this label, when it is one.
    pub family: Option<String>,
    /// How many library tracks carry it.
    pub count: u32,
}

impl From<core_genres::TagView> for GenreTagRow {
    fn from(tag: core_genres::TagView) -> Self {
        GenreTagRow {
            id: tag.id,
            name: tag.name,
            color: tag.color,
            archetype: tag.archetype,
            family: tag.family,
            count: tag.count,
        }
    }
}

/// The frozen ONNX extractor, as its card reads it.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreExtractor {
    pub available: bool,
    pub dim: u32,
    pub model: Option<String>,
    /// Its size in bytes (0 without a model).
    pub model_size: u64,
    /// `"config"` (named by `embed_model`, never removed from here) or
    /// `"models"` (uploaded on this server).
    pub model_source: Option<String>,
    /// The server may store an uploaded model (« Importer le modèle .onnx »).
    pub uploadable: bool,
    /// Where the exact export the server reads is published.
    pub model_url: Option<String>,
    /// The ONNX runtime is installed (a boolean, never a version).
    pub runtime: bool,
    pub reason: Option<String>,
    pub session_state: Option<String>,
    pub session_error: Option<String>,
}

impl From<core_genres::ExtractorView> for GenreExtractor {
    fn from(info: core_genres::ExtractorView) -> Self {
        GenreExtractor {
            available: info.available,
            dim: info.dim,
            model: info.model,
            model_size: info.model_size,
            model_source: info.model_source,
            uploadable: info.uploadable,
            model_url: info.model_url,
            runtime: info.runtime,
            reason: info.reason,
            session_state: info.session_state,
            session_error: info.session_error,
        }
    }
}

/// The active head, as *Modèle*'s state card reads it.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreModelRow {
    /// The server can read it back; a head it cannot load is ignored.
    pub usable: bool,
    pub version: Option<i64>,
    pub created: Option<String>,
    pub labels: Vec<String>,
    pub kind: String,
    pub dim: u32,
    /// `metrics.health.level`: `good`, `watch` or `poor`.
    pub health: Option<String>,
    pub balanced: Option<f64>,
}

impl From<core_genres::ModelView> for GenreModelRow {
    fn from(model: core_genres::ModelView) -> Self {
        GenreModelRow {
            usable: model.usable,
            version: model.version,
            created: model.created,
            labels: model.labels,
            kind: model.kind,
            dim: model.dim,
            health: model.health,
            balanced: model.balanced,
        }
    }
}

/// The vocabulary and everything the studio knows before it shows anything.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreStudio {
    pub archetypes: Vec<String>,
    pub tags: Vec<GenreTagRow>,
    pub labelled: u32,
    pub model: Option<GenreModelRow>,
    pub extractor: GenreExtractor,
}

impl From<core_genres::StudioView> for GenreStudio {
    fn from(view: core_genres::StudioView) -> Self {
        GenreStudio {
            archetypes: view.archetypes,
            tags: view.tags.into_iter().map(GenreTagRow::from).collect(),
            labelled: view.labelled,
            model: view.model.map(GenreModelRow::from),
            extractor: view.extractor.into(),
        }
    }
}

/// One candidate of *Étiquetage*.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreCandidate {
    pub reference: String,
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_s: u32,
    pub play_count: u32,
    pub bpm: Option<f64>,
    pub predicted: Option<String>,
    pub confidence: Option<f64>,
    pub uncertainty: Option<f64>,
}

impl From<core_genres::CandidateView> for GenreCandidate {
    fn from(row: core_genres::CandidateView) -> Self {
        GenreCandidate {
            reference: row.reference,
            id: row.id,
            title: row.title,
            artist: row.artist,
            album: row.album,
            duration_s: row.duration_s,
            play_count: row.play_count,
            bpm: row.bpm,
            predicted: row.predicted,
            confidence: row.confidence,
            uncertainty: row.uncertainty,
        }
    }
}

/// One page of *Étiquetage*.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreCandidates {
    pub rows: Vec<GenreCandidate>,
    pub labelled: u32,
    pub sort: String,
    pub truncated: bool,
}

impl From<core_genres::CandidatesView> for GenreCandidates {
    fn from(view: core_genres::CandidatesView) -> Self {
        GenreCandidates {
            rows: view.rows.into_iter().map(GenreCandidate::from).collect(),
            labelled: view.labelled,
            sort: view.sort,
            truncated: view.truncated,
        }
    }
}

/// One genre of the ranked vocabulary, as a chip draws it.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreRankedTag {
    pub id: i64,
    pub name: String,
    pub color: Option<String>,
    pub count: u32,
    /// The blended score, `None` when neither opinion exists.
    pub score: Option<f64>,
    pub head: Option<f64>,
    pub proto: Option<f64>,
}

impl From<core_genres::RankedTagView> for GenreRankedTag {
    fn from(row: core_genres::RankedTagView) -> Self {
        GenreRankedTag {
            id: row.id,
            name: row.name,
            color: row.color,
            count: row.count,
            score: row.score,
            head: row.head,
            proto: row.proto,
        }
    }
}

/// The tag sheet of one track: what it wears, and the vocabulary ranked for it.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreTrackSheet {
    pub reference: String,
    pub tag: Option<GenreTagRow>,
    pub ranked: Vec<GenreRankedTag>,
}

/// The hierarchy's own state (its rows come as a `ListHandle`).
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreTree {
    pub version: String,
    pub default_tree: bool,
    pub can_undo: bool,
    pub nodes: u32,
    pub edges: u32,
    pub roots: Vec<String>,
}

impl From<core_genres::TreeView> for GenreTree {
    fn from(view: core_genres::TreeView) -> Self {
        GenreTree {
            version: view.version,
            default_tree: view.default_tree,
            can_undo: view.can_undo,
            nodes: view.nodes,
            edges: view.edges,
            roots: view.roots,
        }
    }
}

/// One row of the bulk preview.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreBulkRow {
    pub reference: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_s: u32,
    pub current: Option<String>,
    pub same: bool,
    /// `tag`, `model`, or empty.
    pub disagree: String,
    pub opinion: Option<String>,
    pub opinion_confidence: Option<f64>,
    pub opinion_level: String,
}

impl From<core_genres::BulkRowView> for GenreBulkRow {
    fn from(row: core_genres::BulkRowView) -> Self {
        GenreBulkRow {
            reference: row.reference,
            title: row.title,
            artist: row.artist,
            album: row.album,
            duration_s: row.duration_s,
            current: row.current,
            same: row.same,
            disagree: row.disagree,
            opinion: row.opinion,
            opinion_confidence: row.opinion_confidence,
            opinion_level: row.opinion_level,
        }
    }
}

/// The preview's counters.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreBulkCounts {
    pub tracks: u32,
    pub missing: u32,
    pub same: u32,
    pub other_tag: u32,
    pub model: u32,
    pub no_vector: u32,
    pub unjudged: u32,
}

/// `POST /genre/bulk/preview`, as the sheet draws it.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreBulkPreview {
    pub tag: Option<GenreTagRow>,
    pub rows: Vec<GenreBulkRow>,
    pub counts: GenreBulkCounts,
    pub head_active: bool,
    pub head_knows: bool,
}

impl From<core_genres::BulkPreviewView> for GenreBulkPreview {
    fn from(view: core_genres::BulkPreviewView) -> Self {
        GenreBulkPreview {
            tag: view.tag.map(GenreTagRow::from),
            rows: view.rows.into_iter().map(GenreBulkRow::from).collect(),
            counts: GenreBulkCounts {
                tracks: view.counts.tracks,
                missing: view.counts.missing,
                same: view.counts.same,
                other_tag: view.counts.other_tag,
                model: view.counts.model,
                no_vector: view.counts.no_vector,
                unjudged: view.counts.unjudged,
            },
            head_active: view.head_active,
            head_knows: view.head_knows,
        }
    }
}

/// `POST /genre/bulk`'s answer.
#[derive(uniffi::Record, Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct GenreBulkApplied {
    pub applied: u32,
    /// The ids the request named that the library does not hold (counted, never
    /// created — favouriting archives them).
    pub missing: u32,
}

impl From<core_genres::BulkAppliedView> for GenreBulkApplied {
    fn from(view: core_genres::BulkAppliedView) -> Self {
        GenreBulkApplied {
            applied: view.applied,
            missing: view.missing,
        }
    }
}

/// One cause of a failed unit, counted (`JobFailures.svelte`'s ranked list).
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreCause {
    pub reason: String,
    pub count: u32,
}

/// One failed row a job kept a sample of.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreFailure {
    pub title: String,
    pub reason: String,
}

/// `GET /genre/embed` — measuring every archived track that has no vector.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreEmbedJob {
    pub running: bool,
    pub scanned: u32,
    pub done: u32,
    pub failed: u32,
    pub total: u32,
    pub error: Option<String>,
    pub causes: Vec<GenreCause>,
    pub failures: Vec<GenreFailure>,
    pub force: bool,
}

impl From<core_genres::EmbedJobView> for GenreEmbedJob {
    fn from(job: core_genres::EmbedJobView) -> Self {
        GenreEmbedJob {
            running: job.running,
            scanned: job.scanned,
            done: job.done,
            failed: job.failed,
            total: job.total,
            error: job.error,
            causes: job
                .causes
                .into_iter()
                .map(|cause| GenreCause {
                    reason: cause.reason,
                    count: cause.count,
                })
                .collect(),
            failures: job
                .failures
                .into_iter()
                .map(|row| GenreFailure {
                    title: row.title,
                    reason: row.reason,
                })
                .collect(),
            force: job.force,
        }
    }
}

/// `GET /genre/relabel` — the stored verdicts re-decided under the active head.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreRelabelJob {
    pub running: bool,
    pub scanned: u32,
    pub total: u32,
    pub changed: u32,
    pub by_tag: u32,
    pub by_model: u32,
    pub by_heuristic: u32,
    pub by_family: u32,
    pub error: Option<String>,
}

impl From<core_genres::RelabelView> for GenreRelabelJob {
    fn from(job: core_genres::RelabelView) -> Self {
        GenreRelabelJob {
            running: job.running,
            scanned: job.scanned,
            total: job.total,
            changed: job.changed,
            by_tag: job.by_tag,
            by_model: job.by_model,
            by_heuristic: job.by_heuristic,
            by_family: job.by_family,
            error: job.error,
        }
    }
}

/// How much of the library has a construction summary (the player writes it).
#[derive(uniffi::Record, Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct GenreConstruction {
    pub labelled: u32,
    pub measured: u32,
    /// Hand-labelled tracks with no summary yet.
    pub missing: u32,
}

/// The *Modèle* tab's cards together.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreModelTab {
    pub model: Option<GenreModelRow>,
    pub relabel: Option<GenreRelabelJob>,
    pub construction: Option<GenreConstruction>,
}

impl From<core_genres::ModelTabView> for GenreModelTab {
    fn from(view: core_genres::ModelTabView) -> Self {
        GenreModelTab {
            model: view.model.map(GenreModelRow::from),
            relabel: view.relabel.map(GenreRelabelJob::from),
            construction: view.construction.map(|view| GenreConstruction {
                labelled: view.labelled,
                measured: view.measured,
                missing: view.missing,
            }),
        }
    }
}

/// One genre's line of the per-class table.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreClass {
    pub label: String,
    pub examples: u32,
    pub recall: f64,
    pub precision: f64,
}

/// Two labels the held-out head keeps swapping.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreConfusion {
    pub from: String,
    pub to: String,
    pub count: u32,
    pub share: f64,
}

/// A finished training run, as *Modèle* draws it.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreHead {
    pub kind: String,
    pub labels: Vec<String>,
    pub dim: u32,
    pub hidden: u32,
    pub hidden2: u32,
    pub examples: u32,
    pub classes: u32,
    pub folds: u32,
    pub accuracy: f64,
    pub balanced: f64,
    /// The same fits on their OWN training rows: the memorising gap.
    pub fit_balanced: f64,
    pub temperature: f64,
    /// Whole artists were held out.
    pub grouped: bool,
    pub projected: bool,
    pub bagged: u32,
    pub seed: u32,
    pub skipped: u32,
    /// What the clean-up did, in sentences.
    pub cleanup: Vec<String>,
    pub per_class: Vec<GenreClass>,
    pub confusions: Vec<GenreConfusion>,
    /// `good`, `watch` or `poor`.
    pub health_level: String,
    pub health_remarks: Vec<String>,
}

impl From<core_genres::HeadView> for GenreHead {
    fn from(head: core_genres::HeadView) -> Self {
        GenreHead {
            kind: head.kind,
            labels: head.labels,
            dim: head.dim,
            hidden: head.hidden,
            hidden2: head.hidden2,
            examples: head.examples,
            classes: head.classes,
            folds: head.folds,
            accuracy: head.accuracy,
            balanced: head.balanced,
            fit_balanced: head.fit_balanced,
            temperature: head.temperature,
            grouped: head.grouped,
            projected: head.projected,
            bagged: head.bagged,
            seed: head.seed,
            skipped: head.skipped,
            cleanup: head.cleanup,
            per_class: head
                .per_class
                .into_iter()
                .map(|row| GenreClass {
                    label: row.label,
                    examples: row.examples,
                    recall: row.recall,
                    precision: row.precision,
                })
                .collect(),
            confusions: head
                .confusions
                .into_iter()
                .map(|row| GenreConfusion {
                    from: row.from,
                    to: row.to,
                    count: row.count,
                    share: row.share,
                })
                .collect(),
            health_level: head.health.level,
            health_remarks: head.health.remarks,
        }
    }
}

/// The training run's own state — what a recomposed screen reads.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreTraining {
    pub running: bool,
    pub stage: String,
    /// The furthest the reported stages reached, 0..1.
    pub fraction: f64,
    pub cause: Option<String>,
    pub mode: String,
    pub self_train: bool,
    pub examples: u32,
    pub pool: u32,
    pub head: Option<GenreHead>,
}

impl From<core_genres::TrainingState> for GenreTraining {
    fn from(state: core_genres::TrainingState) -> Self {
        GenreTraining {
            running: state.running,
            stage: state.stage,
            fraction: state.fraction,
            cause: state.cause,
            mode: state.mode,
            self_train: state.self_train,
            examples: state.examples,
            pool: state.pool,
            head: state.head.map(GenreHead::from),
        }
    }
}

/// `GET /api/genre/extractor/test` — the extractor's built-in sanity check.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreExtractorTest {
    pub running: bool,
    /// `None` while it has not finished.
    pub ok: Option<bool>,
    pub error: Option<String>,
    /// The per-track lines the check printed.
    pub progress: Vec<String>,
}

impl From<core_genres::ExtractorTestView> for GenreExtractorTest {
    fn from(view: core_genres::ExtractorTestView) -> Self {
        GenreExtractorTest {
            running: view.running,
            ok: view.ok,
            error: view.error,
            progress: view.progress,
        }
    }
}

/// `POST /api/genre/share/preview` — what a model file would do here.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreSharePreview {
    /// The picked file's name (`shareName`).
    pub name: String,
    pub tags_total: u32,
    pub tags_local: u32,
    pub tags_deezer: u32,
    pub tags_unknown: u32,
    pub tags_already: u32,
    pub tags_kept: u32,
    pub new_genres: Vec<String>,
    pub genres: u32,
    pub head: Option<GenreShareHead>,
}

/// The head a model file carries.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreShareHead {
    pub labels: u32,
    pub kind: String,
    pub dim: u32,
    pub examples: Option<u32>,
    pub balanced: Option<f64>,
    pub compatible: bool,
    /// Why this server cannot read it, in the server's words.
    pub reason: Option<String>,
}

impl From<core_genres::SharePreviewView> for GenreSharePreview {
    fn from(view: core_genres::SharePreviewView) -> Self {
        GenreSharePreview {
            name: view.name,
            tags_total: view.tags_total,
            tags_local: view.tags_local,
            tags_deezer: view.tags_deezer,
            tags_unknown: view.tags_unknown,
            tags_already: view.tags_already,
            tags_kept: view.tags_kept,
            new_genres: view.new_genres,
            genres: view.genres,
            head: view.head.map(|head| GenreShareHead {
                labels: head.labels,
                kind: head.kind,
                dim: head.dim,
                examples: head.examples,
                balanced: head.balanced,
                compatible: head.compatible,
                reason: head.reason,
            }),
        }
    }
}

/// `GET /api/genre/share/import` — the labels' import job.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreShareJob {
    pub running: bool,
    pub total: u32,
    pub done: u32,
    pub tagged: u32,
    pub already: u32,
    pub kept: u32,
    pub not_found: u32,
    /// Not fetched: Deezer did not answer (never a verdict about a track).
    pub failed: u32,
    pub stopped: bool,
}

impl From<core_genres::ShareJobView> for GenreShareJob {
    fn from(view: core_genres::ShareJobView) -> Self {
        GenreShareJob {
            running: view.running,
            total: view.total,
            done: view.done,
            tagged: view.tagged,
            already: view.already,
            kept: view.kept,
            not_found: view.not_found,
            failed: view.failed,
            stopped: view.stopped,
        }
    }
}

/// What `POST /api/genre/share/import` did.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreShareImported {
    /// The file's head is now the active model.
    pub head: bool,
    /// The labels' job, when labels were asked for.
    pub job: Option<GenreShareJob>,
}

impl From<core_genres::ShareImportView> for GenreShareImported {
    fn from(view: core_genres::ShareImportView) -> Self {
        GenreShareImported {
            head: view.head,
            job: view.job.map(GenreShareJob::from),
        }
    }
}

/// `GET`/`PUT /api/explorer` — « Exploration automatique ».
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq, Eq)]
pub struct GenreExplorer {
    pub enabled: bool,
    pub archive: bool,
    /// How many finds it keeps ready (sent back unchanged).
    pub pool: u32,
    pub pool_now: u32,
    pub running: bool,
    /// `listening`, `download` or `load` while it waits.
    pub paused: Option<String>,
    pub last_error: Option<String>,
}

impl From<core_genres::ExplorerView> for GenreExplorer {
    fn from(view: core_genres::ExplorerView) -> Self {
        GenreExplorer {
            enabled: view.enabled,
            archive: view.archive,
            pool: view.pool,
            pool_now: view.pool_now,
            running: view.running,
            paused: view.paused,
            last_error: view.last_error,
        }
    }
}

/// What `PUT /genre/model` did.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreSent {
    pub labels: u32,
    pub relabel: Option<GenreRelabelJob>,
}

/// The local measure pass's state.
#[derive(uniffi::Record, Debug, Clone, Default, PartialEq)]
pub struct GenreMeasure {
    pub running: bool,
    pub done: u32,
    pub failed: u32,
    pub total: u32,
    pub current: String,
    pub causes: Vec<GenreCause>,
    pub stopped: Option<String>,
    /// It waits between two tracks while music plays.
    pub paused: bool,
}

impl From<core_genres::MeasureState> for GenreMeasure {
    fn from(state: core_genres::MeasureState) -> Self {
        GenreMeasure {
            running: state.running,
            done: state.done,
            failed: state.failed,
            total: state.total,
            current: state.current,
            causes: state
                .causes
                .into_iter()
                .map(|(reason, count)| GenreCause { reason, count })
                .collect(),
            stopped: state.stopped,
            paused: state.paused,
        }
    }
}

// --- listeners -------------------------------------------------------------------

/// The training run's progress, delivered on the runtime's worker: Kotlin hands
/// it to a `Flow`/channel and returns at once (`docs/agents/mobile.md`,
/// *Pitfalls*).
#[uniffi::export(callback_interface)]
pub trait GenreListener: Send + Sync {
    fn progress(&self, stage: String, fraction: f64);
    /// The run ended; `cause` is its French sentence when it produced no head.
    fn finished(&self, ok: bool, cause: Option<String>);
}

/// The measure pass's progress: one message per track, with the CAUSE of each
/// failure counted.
#[uniffi::export(callback_interface)]
pub trait GenreMeasureListener: Send + Sync {
    fn changed(&self, state: GenreMeasure);
}

struct TrainingRelay(Box<dyn GenreListener>);

impl core_genres::TrainingSink for TrainingRelay {
    fn progress(&self, stage: &str, fraction: f64) {
        self.0.progress(stage.to_owned(), fraction);
    }

    fn finished(&self, ok: bool, cause: Option<&str>) {
        self.0.finished(ok, cause.map(str::to_owned));
    }
}

struct MeasureRelay(Box<dyn GenreMeasureListener>);

impl core_genres::MeasureSink for MeasureRelay {
    fn changed(&self, state: &core_genres::MeasureState) {
        self.0.changed(GenreMeasure::from(state.clone()));
    }
}

// --- the screens -------------------------------------------------------------------

impl Screens {
    /// The process's studio, bound to this core once (as MB15's offline service
    /// is). Idempotent: two calls are one studio and one set of job threads.
    fn studio(&self) -> Arc<core_genres::Studio> {
        core_genres::attach(self.core())
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl Screens {
    /// The device's copy of the vocabulary — the first frame, no request.
    pub fn genre_cached_studio(&self) -> Option<GenreStudio> {
        self.studio().cached_studio().map(GenreStudio::from)
    }

    /// `GET /api/genre/status` — the vocabulary, its counts, the active head and
    /// the extractor. ONE request.
    pub async fn genre_studio(&self) -> Result<GenreStudio, NzError> {
        Ok(GenreStudio::from(
            self.studio().studio().await.map_err(NzError::from)?,
        ))
    }

    /// The device's copy of one page of candidates, by sort order.
    pub fn genre_cached_candidates(&self, sort: String) -> Option<GenreCandidates> {
        self.studio()
            .cached_candidates(&sort)
            .map(GenreCandidates::from)
    }

    /// `GET /api/genre/candidates?limit=40&sort=&last=` — what to tag next. ONE
    /// request.
    pub async fn genre_candidates(
        &self,
        sort: String,
        last: Option<String>,
    ) -> Result<GenreCandidates, NzError> {
        Ok(GenreCandidates::from(
            self.studio()
                .candidates(&sort, last.as_deref())
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// The vocabulary ranked for one reference — the SPA's `rankTags`, from the
    /// caches. ZERO requests (the candidate's own ranking came with the page).
    pub fn genre_ranked(&self, reference: String, query: String) -> Vec<GenreRankedTag> {
        self.studio()
            .ranked(&reference, &query)
            .into_iter()
            .map(GenreRankedTag::from)
            .collect()
    }

    /// `GET /api/genre/track/<id>` — one track's tag and the vocabulary ranked
    /// for it (the tag sheet MB10's menu opens). One request.
    pub async fn genre_track_sheet(&self, reference: String) -> Result<GenreTrackSheet, NzError> {
        let studio = self.studio();
        let sheet = studio.track(&reference).await.map_err(NzError::from)?;
        Ok(GenreTrackSheet {
            reference: sheet.reference.clone(),
            tag: sheet.tag.map(GenreTagRow::from),
            ranked: studio
                .ranked(&reference, "")
                .into_iter()
                .map(GenreRankedTag::from)
                .collect(),
        })
    }

    /// `POST /api/genre/label` — one track, one tag (`None` removes it). ONE
    /// write; the screen has already moved its own state.
    pub async fn genre_label(&self, reference: String, tag: Option<i64>) -> Result<(), NzError> {
        self.studio()
            .label(&reference, tag)
            .await
            .map_err(NzError::from)
    }

    /// The tag sheet's chip (`GenreTagSheet.svelte#apply`): the label, then the
    /// verdict re-read for a row UUID (`refreshVerdict`), kept on the device so
    /// the player's genre line adopts it. The studio's own labelling keeps
    /// `genre_label` (one write, no re-read: `Genres.svelte#label`).
    pub async fn genre_sheet_label(
        &self,
        reference: String,
        tag: Option<i64>,
    ) -> Result<(), NzError> {
        self.studio()
            .label_from_sheet(&reference, tag)
            .await
            .map_err(NzError::from)
    }

    /// `POST /api/genre/tags` — one new tag, then the vocabulary as the server
    /// has it now.
    pub async fn genre_tag_create(
        &self,
        name: String,
        color: Option<String>,
        archetype: Option<String>,
    ) -> Result<GenreStudio, NzError> {
        Ok(GenreStudio::from(
            self.studio()
                .tag_create(&name, color.as_deref(), archetype.as_deref())
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `PATCH /api/genre/tags/<id>` — only what the sheet changed: a name, a
    /// colour, an archetype (`None` leaves the field alone).
    pub async fn genre_tag_edit(
        &self,
        id: i64,
        name: Option<String>,
        color: Option<String>,
        archetype: Option<String>,
    ) -> Result<GenreStudio, NzError> {
        Ok(GenreStudio::from(
            self.studio()
                .tag_edit_fields(id, name.as_deref(), color.as_deref(), archetype.as_deref())
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `DELETE /api/genre/tags/<id>`.
    pub async fn genre_tag_delete(&self, id: i64) -> Result<GenreStudio, NzError> {
        Ok(GenreStudio::from(
            self.studio().tag_delete(id).await.map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/tags/defaults` — (re)add the engine's genres; only adds
    /// what is missing.
    pub async fn genre_tags_defaults(&self) -> Result<GenreStudio, NzError> {
        Ok(GenreStudio::from(
            self.studio().tags_defaults().await.map_err(NzError::from)?,
        ))
    }

    /// The device's copy of the hierarchy's state.
    pub fn genre_cached_tree(&self) -> Option<GenreTree> {
        self.studio().cached_tree().map(GenreTree::from)
    }

    /// `GET /api/genre/tree` — the hierarchy's state. ONE request.
    pub async fn genre_tree(&self) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio().tree().await.map_err(NzError::from)?,
        ))
    }

    /// The tree's rows, windowed (rule 4): `expanded` is the person's open row
    /// paths (`A/B`), `query` the SPA's search. ZERO requests — the flattening
    /// is local, and the 1 000-node acceptance scrolls this handle.
    pub fn genre_tree_list(&self, expanded: Vec<String>, query: String) -> Arc<GenreTreeRows> {
        Arc::new(GenreTreeRows {
            rows: self.studio().tree_rows(expanded, &query),
        })
    }

    /// `POST /api/genre/tree/edge` — put `child` under `parent`. ONE write; the
    /// answer is the WHOLE tree.
    pub async fn genre_tree_add(
        &self,
        child: String,
        parent: String,
        weight: f64,
    ) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_add(&child, &parent, weight)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `DELETE /api/genre/tree/edge` — cut one link (the genre stays).
    pub async fn genre_tree_cut(
        &self,
        child: String,
        parent: String,
    ) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_cut(&child, &parent)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `PATCH /api/genre/tree/edge` — how strong the link is, 0.1 to 1.
    pub async fn genre_tree_weight(
        &self,
        child: String,
        parent: String,
        weight: f64,
    ) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_weight(&child, &parent, weight)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/tree/move` — out of `from`, under `parent`; no
    /// `parent` makes the genre a root.
    pub async fn genre_tree_move(
        &self,
        child: String,
        parent: Option<String>,
        from: Option<String>,
    ) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_move(&child, parent.as_deref(), from.as_deref())
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// « Nouveau genre » of the tree: the genre, its link when a parent was
    /// picked, then the tree (3 requests at most).
    pub async fn genre_tree_create(
        &self,
        name: String,
        parent: Option<String>,
    ) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_create(&name, parent.as_deref())
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// « Renommer » of a tree row: the genre, then the tree.
    pub async fn genre_tree_rename(
        &self,
        genre: String,
        name: String,
    ) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_rename(&genre, &name)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// « Supprimer » of a tree row: the genre, then the tree.
    pub async fn genre_tree_remove(&self, genre: String) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio()
                .tree_remove(&genre)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// The genres `child` may be put under (never itself nor its own
    /// sub-genres), 40 at most. Local, zero requests.
    pub fn genre_tree_parents(&self, child: Option<String>, query: String) -> Vec<String> {
        self.studio().tree_parents(child.as_deref(), &query)
    }

    /// `POST /api/genre/tree/undo` — the last edit, undone.
    pub async fn genre_tree_undo(&self) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio().tree_undo().await.map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/tree/reset` — back to the engine's own tree.
    pub async fn genre_tree_reset(&self) -> Result<GenreTree, NzError> {
        Ok(GenreTree::from(
            self.studio().tree_reset().await.map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/bulk/preview` — the scope is the page's track ids (an
    /// album, a playlist) or an artist (`GenreBulkSheet.svelte`'s three doors),
    /// the two keys the server reads. Both, or neither, is refused before it
    /// travels.
    pub async fn genre_bulk_preview(
        &self,
        tracks: Vec<String>,
        artist: Option<String>,
        tag: String,
    ) -> Result<GenreBulkPreview, NzError> {
        Ok(GenreBulkPreview::from(
            self.studio()
                .bulk_preview_scope(&tracks, artist.as_deref(), &tag)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/bulk` — tag the tracks the person kept after the review.
    pub async fn genre_bulk_apply(
        &self,
        tracks: Vec<String>,
        tag: String,
    ) -> Result<GenreBulkApplied, NzError> {
        Ok(GenreBulkApplied::from(
            self.studio()
                .bulk_apply(&tracks, &tag)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// The device's copy of the *Modèle* tab's cards.
    pub fn genre_cached_model_tab(&self) -> GenreModelTab {
        GenreModelTab::from(self.studio().cached_model_tab())
    }

    /// The *Modèle* tab's two reads (relabel, construction), sent together.
    pub async fn genre_model_tab(&self) -> Result<GenreModelTab, NzError> {
        Ok(GenreModelTab::from(
            self.studio().model_tab().await.map_err(NzError::from)?,
        ))
    }

    /// `GET /api/genre/relabel` — the reclassification's progress.
    pub async fn genre_relabel(&self) -> Result<GenreRelabelJob, NzError> {
        Ok(GenreRelabelJob::from(
            self.studio().relabel().await.map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/relabel` — re-decide every stored verdict under the active
    /// head, then the poll.
    pub async fn genre_relabel_start(&self) -> Result<GenreRelabelJob, NzError> {
        Ok(GenreRelabelJob::from(
            self.studio().relabel_start().await.map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/embed[?force=1]` — measure every archived track with no
    /// vector (a server job), then read it.
    pub async fn genre_embed_start(&self, force: bool) -> Result<GenreEmbedJob, NzError> {
        Ok(GenreEmbedJob::from(
            self.studio()
                .embed_start(force)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `GET /api/genre/embed` — the embed job's progress and causes.
    pub async fn genre_embed(&self) -> Result<GenreEmbedJob, NzError> {
        Ok(GenreEmbedJob::from(
            self.studio().embed().await.map_err(NzError::from)?,
        ))
    }

    /// `GET /api/genre/extractor/test` — the extractor's own check.
    pub async fn genre_extractor_test(&self) -> Result<GenreExtractorTest, NzError> {
        Ok(GenreExtractorTest::from(
            self.studio()
                .extractor_test()
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/extractor/test` — start it, then read it.
    pub async fn genre_extractor_test_start(&self) -> Result<GenreExtractorTest, NzError> {
        Ok(GenreExtractorTest::from(
            self.studio()
                .extractor_test_start()
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/extractor` — one `.onnx` file on this device (`path`,
    /// staged by the screen; `name` is the picked file's). ONE multipart
    /// request on the Bulk lane; the extractor's new state.
    pub async fn genre_extractor_upload(
        &self,
        path: String,
        name: String,
    ) -> Result<GenreExtractor, NzError> {
        Ok(GenreExtractor::from(
            self.studio()
                .extractor_upload(&path, &name)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `DELETE /api/genre/extractor` — remove the uploaded extractor.
    pub async fn genre_extractor_delete(&self) -> Result<(), NzError> {
        self.studio()
            .extractor_delete()
            .await
            .map_err(NzError::from)
    }

    /// `GET /api/genre/share/export` — the model file, written at `path`. ONE
    /// request; its byte count.
    pub async fn genre_share_export(&self, path: String) -> Result<u64, NzError> {
        self.studio()
            .share_export(&path)
            .await
            .map_err(NzError::from)
    }

    /// `POST /api/genre/share/preview` — the picked file (staged at `path`)
    /// parsed and previewed. ONE request; none for a file the page refuses.
    pub async fn genre_share_preview(
        &self,
        path: String,
        name: String,
    ) -> Result<GenreSharePreview, NzError> {
        Ok(GenreSharePreview::from(
            self.studio()
                .share_preview(&path, &name)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `POST /api/genre/share/import` with `{file, head, tags}`. ONE request.
    pub async fn genre_share_import(
        &self,
        path: String,
        head: bool,
        tags: bool,
    ) -> Result<GenreShareImported, NzError> {
        Ok(GenreShareImported::from(
            self.studio()
                .share_import(&path, head, tags)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// `GET /api/genre/share/import` — the labels' import job.
    pub async fn genre_share_status(&self) -> Result<GenreShareJob, NzError> {
        Ok(GenreShareJob::from(
            self.studio().share_status().await.map_err(NzError::from)?,
        ))
    }

    /// `GET /api/explorer` — « Exploration automatique ».
    pub async fn genre_explorer(&self) -> Result<GenreExplorer, NzError> {
        Ok(GenreExplorer::from(
            self.studio().explorer().await.map_err(NzError::from)?,
        ))
    }

    /// `PUT /api/explorer` with `{enabled, archive, pool}`.
    pub async fn genre_explorer_save(
        &self,
        enabled: bool,
        archive: bool,
        pool: u32,
    ) -> Result<GenreExplorer, NzError> {
        Ok(GenreExplorer::from(
            self.studio()
                .explorer_save(enabled, archive, pool)
                .await
                .map_err(NzError::from)?,
        ))
    }

    /// The training run's own state (`None`-free: the default is "never ran").
    pub fn genre_training(&self) -> GenreTraining {
        GenreTraining::from(self.studio().training())
    }

    /// Starts a training run: the matrix is built on the job's own thread (on the
    /// `Bulk` lane) and `nz-analysis`'s driver trains the head. Returns at once.
    ///
    /// `mode` is `auto`, `linear`, `deep` or `deep2`; an unknown word is `auto`.
    /// The run is REPRODUCIBLE: the driver pins its seed, so the same rows give the
    /// same head.
    pub async fn genre_train_start(&self, mode: String, self_train: bool) -> Result<(), NzError> {
        self.studio()
            .start_training(core_genres::mode_of(&mode), self_train)
            .map_err(NzError::from)
    }

    /// Stops the run at its next epoch boundary.
    pub fn genre_train_stop(&self) {
        self.studio().stop_training();
    }

    /// Subscribes a listener to the run's progress (one per screen). The answer
    /// is the token [`Screens::genre_unsubscribe_training`] takes when that
    /// screen closes: the studio lives as long as the process, and a listener
    /// left behind keeps its dead screen alive and is still called.
    pub fn genre_subscribe_training(&self, listener: Box<dyn GenreListener>) -> u64 {
        self.studio()
            .subscribe_training(Arc::new(TrainingRelay(listener)))
    }

    /// Takes a training listener away (an unknown token is a no-op).
    pub fn genre_unsubscribe_training(&self, token: u64) {
        self.studio().unsubscribe_training(token);
    }

    /// `PUT /api/genre/model` — store the head the trainer built, with each
    /// label's engine family.
    pub async fn genre_send_head(&self) -> Result<GenreSent, NzError> {
        let sent = self.studio().send_head().await.map_err(NzError::from)?;
        Ok(GenreSent {
            labels: sent.labels,
            relabel: sent.relabel.map(GenreRelabelJob::from),
        })
    }

    /// `DELETE /api/genre/model` — back to the server's rules and the person's
    /// tags.
    pub async fn genre_disable_head(&self) -> Result<(), NzError> {
        self.studio().disable_head().await.map_err(NzError::from)
    }

    /// The local measure pass's state.
    pub fn genre_measure(&self) -> GenreMeasure {
        GenreMeasure::from(self.studio().measure())
    }

    /// Starts the local measure pass (`/analysis/todo`, page by page, with
    /// `webapp/measure`'s arithmetic). Resumes from the server's own cursor.
    pub async fn genre_measure_start(&self) -> Result<(), NzError> {
        self.studio().start_measure().map_err(NzError::from)
    }

    /// Stops the measure pass at the next track boundary.
    pub fn genre_measure_stop(&self) {
        self.studio().stop_measure();
    }

    /// Subscribes a listener to the measure pass (one per screen); the token is
    /// for [`Screens::genre_unsubscribe_measure`] when that screen closes.
    pub fn genre_subscribe_measure(&self, listener: Box<dyn GenreMeasureListener>) -> u64 {
        self.studio()
            .subscribe_measure(Arc::new(MeasureRelay(listener)))
    }

    /// Takes a measure listener away (an unknown token is a no-op).
    pub fn genre_unsubscribe_measure(&self, token: u64) {
        self.studio().unsubscribe_measure(token);
    }

    /// Rule 1: while a person waits for sound, both jobs park. The screen raises
    /// this while a track is starting (the desktop's `current_time() < 8 s`).
    pub fn genre_set_yielding(&self, yielding: bool) {
        self.studio().set_yielding(yielding);
    }

    /// Music plays: the measure pass waits between two tracks.
    pub fn genre_set_listening(&self, listening: bool) {
        self.studio().set_listening(listening);
    }

    /// Stops both job threads and joins them (worker rule 5).
    ///
    /// `NzCore::shutdown` is MB2's file and does not call it yet; Android kills the
    /// process without a shutdown anyway, so nothing correct depends on it — the
    /// studio's state is the SERVER's (and the device's copy, written atomically),
    /// never a half-finished write. A test and the bridge call it before the core
    /// goes away.
    pub fn genre_shutdown(&self) {
        core_genres::shutdown();
    }
}

/// One line of the tree, as the screen draws it.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct GenreTreeRow {
    /// `A/B` — the row's path: a genre under two parents is drawn twice.
    pub key: String,
    pub name: String,
    /// `None` for a root.
    pub parent: Option<String>,
    /// The weight of its link to `parent`, in percent.
    pub weight: u32,
    pub depth: u32,
    pub children: u32,
    pub open: bool,
}

impl From<&core_genres::TreeRowView> for GenreTreeRow {
    fn from(row: &core_genres::TreeRowView) -> Self {
        GenreTreeRow {
            key: row.key.clone(),
            name: row.name.clone(),
            parent: row.parent.clone(),
            weight: (row.weight * 100.0).round() as u32,
            depth: row.depth,
            children: row.children,
            open: row.open,
        }
    }
}

/// The tree as it is opened now; an edit or a branch hands out another one.
#[derive(uniffi::Object)]
pub struct GenreTreeRows {
    rows: Vec<core_genres::TreeRowView>,
}

#[allow(clippy::len_without_is_empty)] // the screen's row count, as `ListHandle::len`
#[uniffi::export]
impl GenreTreeRows {
    pub fn len(&self) -> u32 {
        self.rows.len() as u32
    }

    /// The rows from `start`, `count` at most.
    pub fn window(&self, start: u32, count: u32) -> Vec<GenreTreeRow> {
        self.rows
            .iter()
            .skip(start as usize)
            .take(count as usize)
            .map(GenreTreeRow::from)
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::{CoreConfig, NzCore};

    /// Holds a probe: while the studio keeps this listener, the probe's count
    /// stays above one.
    struct Probe(#[allow(dead_code)] Arc<()>);

    impl GenreListener for Probe {
        fn progress(&self, _stage: String, _fraction: f64) {}
        fn finished(&self, _ok: bool, _cause: Option<String>) {}
    }

    impl GenreMeasureListener for Probe {
        fn changed(&self, _state: GenreMeasure) {}
    }

    /// MOBILERS08-03: each visit to Genres subscribes two listeners to a studio
    /// that lives as long as the process. Ten visits must leave none behind once
    /// each screen has closed: the probe is released, so nothing keeps a dead
    /// screen alive or calls it again.
    #[test]
    fn a_closed_screen_leaves_no_listener_behind() {
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../target/nz-ffi-genres-tests")
            .join(format!("listeners-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("a directory");
        let core = NzCore::new(CoreConfig {
            data_dir: dir.join("data").display().to_string(),
            cache_dir: dir.join("cache").display().to_string(),
            app_version: "0.0.0-test".to_owned(),
            version_code: 1,
            sdk_int: 35,
            device_name: "test".to_owned(),
        })
        .expect("a core");
        let screens = core.screens();
        let probe = Arc::new(());
        let mut tokens = Vec::new();
        for _ in 0..10 {
            let training = screens.genre_subscribe_training(Box::new(Probe(Arc::clone(&probe))));
            let measure = screens.genre_subscribe_measure(Box::new(Probe(Arc::clone(&probe))));
            tokens.push(training);
            tokens.push(measure);
            assert_eq!(
                Arc::strong_count(&probe),
                3,
                "this visit's two listeners only"
            );
            screens.genre_unsubscribe_training(training);
            screens.genre_unsubscribe_measure(measure);
            assert_eq!(
                Arc::strong_count(&probe),
                1,
                "the closed screen is released"
            );
        }
        tokens.sort_unstable();
        tokens.dedup();
        assert_eq!(tokens.len(), 20, "every subscription has its own token");
        // An unknown or repeated token is a no-op.
        screens.genre_unsubscribe_training(u64::MAX);
        screens.genre_unsubscribe_measure(tokens[0]);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// A tree row crosses with its parent and its link's weight, and the whole
    /// tree can be asked for: « Tout ouvrir » walks every row, and the track
    /// lists' ceiling of 128 left the genres after it closed.
    #[test]
    fn a_tree_row_keeps_its_link_and_no_row_is_out_of_reach() {
        let row = |index: u32| core_genres::TreeRowView {
            name: format!("Genre {index}"),
            parent: (index > 0).then(|| "Genre 0".to_owned()),
            weight: 0.4,
            ..Default::default()
        };
        let tree = GenreTreeRows {
            rows: (0..300).map(row).collect(),
        };
        let all = tree.window(0, tree.len());
        assert_eq!(all.len(), 300);
        assert_eq!(all[0].parent, None);
        assert_eq!(
            (all[299].parent.as_deref(), all[299].weight),
            (Some("Genre 0"), 40)
        );
        assert_eq!(tree.window(298, 64).len(), 2);
        assert!(tree.window(300, 64).is_empty());
    }
}
