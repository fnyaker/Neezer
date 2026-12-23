//! The player's two counters are read through `chosen()` and `loaded()` only,
//! which let the watch guard go at once: one kept to the end of a longer
//! statement that also takes the machine freezes the player for good.

#[test]
fn a_counter_is_borrowed_in_one_place() {
    let source = include_str!("../src/player/mod.rs");
    for counter in ["choice", "load_gen"] {
        let taken = source.matches(&format!("self.{counter}.borrow()")).count();
        assert_eq!(taken, 1, "self.{counter}.borrow(): use chosen() / loaded()");
    }
}
