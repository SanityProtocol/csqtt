//! What a run is told beside its arguments: passwords and switches. The program gets them in its environment; the library
//! (face.rs) is handed them with its start, for the environment of a process with other threads must not be written.

#[cfg(feature = "ios")]
pub(crate) static GIVEN: std::sync::OnceLock<std::collections::HashMap<String, String>> = std::sync::OnceLock::new();

pub(crate) fn var(name: &str) -> Option<String> {
    #[cfg(feature = "ios")]
    if let Some(given) = GIVEN.get() {
        return given.get(name).cloned();
    }
    std::env::var(name).ok()
}
