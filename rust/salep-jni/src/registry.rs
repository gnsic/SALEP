// SPDX-License-Identifier: GPL-3.0-or-later
//! Open projects. Kotlin holds a number, never a pointer, so a closed or made-up handle
//! is an error and not a crash.

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};

use salep_core::{AudioSegment, Session, Thumbnail};

use crate::failure::Failure;

/// An open project, with lists that are reused so that playback and scrolling do not allocate.
pub struct Open {
    pub session: Session,
    pub segments: Vec<AudioSegment>,
    pub thumbnails: Vec<Thumbnail>,
}

struct Registry {
    last: i64,
    open: BTreeMap<i64, Arc<Mutex<Open>>>,
}

static REGISTRY: Mutex<Registry> = Mutex::new(Registry {
    last: 0,
    open: BTreeMap::new(),
});

fn with_registry<T>(body: impl FnOnce(&mut Registry) -> T) -> T {
    // Nothing that can panic runs in here, so the contents are always whole.
    body(&mut REGISTRY.lock().unwrap_or_else(PoisonError::into_inner))
}

/// Registers a project. Handles are never used twice.
pub fn add(session: Session) -> i64 {
    let open = Open {
        session,
        segments: Vec::new(),
        thumbnails: Vec::new(),
    };
    with_registry(|registry| {
        registry.last += 1;
        registry
            .open
            .insert(registry.last, Arc::new(Mutex::new(open)));
        registry.last
    })
}

/// Forgets a project. A call that is already using it can finish.
pub fn close(handle: i64) -> Result<(), Failure> {
    with_registry(|registry| registry.open.remove(&handle))
        .map(drop)
        .ok_or_else(|| Failure::unknown_project(handle))
}

/// Uses a project while no other thread does. Different projects do not wait for each other.
pub fn with<T>(
    handle: i64,
    body: impl FnOnce(&mut Open) -> Result<T, Failure>,
) -> Result<T, Failure> {
    let project = with_registry(|registry| registry.open.get(&handle).cloned())
        .ok_or_else(|| Failure::unknown_project(handle))?;
    // After a panic the project may be half changed, and saving it could damage the file.
    let mut open = project
        .lock()
        .map_err(|_| Failure::Bridge("panic", "an earlier call stopped halfway".to_owned()))?;
    body(&mut open)
}

#[cfg(test)]
mod tests {
    use std::panic::{AssertUnwindSafe, catch_unwind};

    use salep_core::{Canvas, Timebase};

    use super::*;

    fn session() -> Session {
        let canvas = Canvas {
            width: 1920,
            height: 1080,
        };
        Session::create("Test", Timebase::ALL[0], canvas).unwrap()
    }

    fn code<T>(result: Result<T, Failure>) -> &'static str {
        match result {
            Err(Failure::Bridge(code, _)) => code,
            _ => "",
        }
    }

    #[test]
    fn a_project_is_not_used_after_a_panic() {
        let (broken, other) = (add(session()), add(session()));
        let panic = catch_unwind(AssertUnwindSafe(|| {
            with(broken, |_| -> Result<(), Failure> { panic!("test") })
        }));
        assert!(panic.is_err());
        assert_eq!(code(with(broken, |_| Ok(()))), "panic");
        // Other projects still work, and the broken one can be closed.
        assert!(with(other, |_| Ok(())).is_ok());
        assert!(close(broken).is_ok() && close(other).is_ok());
        assert_eq!(code(close(broken)), "unknownProject");
    }
}
