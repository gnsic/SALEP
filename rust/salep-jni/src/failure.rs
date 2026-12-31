// SPDX-License-Identifier: GPL-3.0-or-later
//! Turns every error and panic into a Kotlin `SalepCoreException`.

use std::any::Any;

use jni::errors::ErrorPolicy;
use jni::objects::{JString, JThrowable};
use jni::{Env, EnvUnowned, jni_sig, jni_str};
use salep_core::Error;

/// Why a call failed.
#[derive(Debug)]
pub enum Failure {
    /// The core refused.
    Core(Error),
    /// The bridge refused.
    Bridge(&'static str, String),
    /// Java refused, for example because memory ran out.
    Jni(jni::errors::Error),
}

impl Failure {
    pub fn unknown_project(handle: i64) -> Self {
        Self::Bridge("unknownProject", format!("project {handle} is not open"))
    }

    fn from_panic(payload: &(dyn Any + Send)) -> Self {
        let text = payload
            .downcast_ref::<&str>()
            .copied()
            .or_else(|| payload.downcast_ref::<String>().map(String::as_str))
            .unwrap_or("no message");
        Self::Bridge("panic", format!("the core stopped: {text}"))
    }

    fn throw(&self, env: &mut Env<'_>) -> jni::errors::Result<()> {
        let (code, message) = match self {
            // Java already has an exception waiting. Leave it as it is.
            Self::Jni(jni::errors::Error::JavaException) => return Ok(()),
            Self::Jni(error) => ("jni", error.to_string()),
            Self::Core(error) => (error.code(), error.to_string()),
            Self::Bridge(code, message) => (*code, message.clone()),
        };
        let class = env.find_class(jni_str!("io/github/gnsic/salep/core/SalepCoreException"))?;
        let code = JString::from_str(env, code)?;
        let message = JString::from_str(env, message)?;
        let exception = env.new_object(
            class,
            jni_sig!("(Ljava/lang/String;Ljava/lang/String;)V"),
            &[(&code).into(), (&message).into()],
        )?;
        let exception = env.cast_local::<JThrowable>(exception)?;
        match env.throw(exception) {
            // This is how `throw` reports success.
            Err(jni::errors::Error::JavaException) => Ok(()),
            other => other,
        }
    }
}

impl From<Error> for Failure {
    fn from(error: Error) -> Self {
        Self::Core(error)
    }
}

impl From<jni::errors::Error> for Failure {
    fn from(error: jni::errors::Error) -> Self {
        Self::Jni(error)
    }
}

/// Runs the body of a native function. If it fails or panics, Kotlin gets an exception and
/// the returned value is ignored.
pub fn call<'local, T: Default>(
    env: &mut EnvUnowned<'local>,
    body: impl FnOnce(&mut Env<'local>) -> Result<T, Failure>,
) -> T {
    env.with_env(body).resolve::<Throw>()
}

struct Throw;

impl<T: Default> ErrorPolicy<T, Failure> for Throw {
    type Captures<'local: 'call, 'call> = ();

    fn on_error<'local: 'call, 'call>(
        env: &mut Env<'local>,
        _: &mut (),
        failure: Failure,
    ) -> jni::errors::Result<T> {
        failure.throw(env)?;
        Ok(T::default())
    }

    fn on_panic<'local: 'call, 'call>(
        env: &mut Env<'local>,
        _: &mut (),
        payload: Box<dyn Any + Send + 'static>,
    ) -> jni::errors::Result<T> {
        Failure::from_panic(payload.as_ref()).throw(env)?;
        Ok(T::default())
    }
}
