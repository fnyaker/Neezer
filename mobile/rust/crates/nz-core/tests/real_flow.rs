//! **The Flow that plays has its own aim, on a real server** (`flow.js`): a press
//! on the player's energy moves `flowSession`, never the notch the next Flow
//! starts from, which is the account's too.

mod common;

use common::Bench;
use nz_core::home::FlowFeedback;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_nudge_steers_this_flow_and_leaves_the_accounts_notch() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    core.save_energy(Some(0.3)).await.expect("the notch");
    core.start_flow(false).await.expect("a Flow");

    let mark = bench.wire_mark();
    assert_eq!(core.nudge_energy(1), Some(0.5));
    core.flow_feedback(FlowFeedback::Reaim)
        .await
        .expect("a new pick");
    let sent = bench.wire_since(mark, 1);
    let asked: Vec<&str> = sent.iter().map(|one| one.p.as_str()).collect();
    assert_eq!(asked, ["/api/flow/next"], "one request, no notch saved");

    // The home, on this device and as the account has it.
    assert_eq!(core.home_prefs().energy, Some(0.3), "the start notch stays");
    let home = core.home().await.expect("the home");
    assert_eq!(home.hero.energy, Some(0.3));
    assert_eq!(home.flow.session_energy, Some(0.5));
    // The next Flow starts from the home's notch again.
    core.start_flow(false).await.expect("another Flow");
    assert_eq!(core.flow_state().session_energy, Some(0.3));

    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
